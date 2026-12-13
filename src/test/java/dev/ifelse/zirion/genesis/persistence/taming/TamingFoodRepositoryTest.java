package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;

import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class TamingFoodRepositoryTest {
    @TempDir Path directory;
    private static final String FOOD = "Food_Wildmeat_Raw";

    @Test void debitReservationAndTurnCommitAreFencedAndReplayable() throws Exception {
        var path = directory.resolve("food.db");
        var options = BUNDLE.defaults().storage().sqlite();
        var ledger = await(SqliteLedger.create(path, STORE, options, TIMEOUT));
        TamingRepository.FoodDebit acceptedDebit;
        TamingSessionSnapshot next;
        TamingRepository.StoredSession accepted;
        TamingRepository.StoredSession secondAccepted;
        try {
            var repo = new TamingRepository(ledger, ForkJoinPool.commonPool());
            var candidate = candidate();
            await(repo.observe(UUID.randomUUID(), ACTOR, NPC, WOLF, () -> candidate));
            var start = await(repo.begin(UUID.randomUUID(), session(candidate)));
            var first = await(repo.reserveFood(UUID.randomUUID(), start, (short) 0, FOOD, 2)).orElseThrow();
            assertTrue(await(repo.reserveFood(UUID.randomUUID(), start, (short) 0, FOOD, 2)).isEmpty());

            var otherAction = turn(start.snapshot(), ActionId.SOFT_VOICE, 1);
            assertThrows(ExecutionException.class, () -> await(repo.savePaidFood(first, otherAction)));
            assertTrue(await(repo.paidFoodReceipt(first, otherAction)).isEmpty());
            assertEquals(start, await(repo.loadSession(SESSION)).orElseThrow());
            await(repo.cancelFood(first));
            assertTrue(await(repo.knownTamingFoods(ACTOR, candidate.candidate().candidateId())).isEmpty());

            acceptedDebit = await(repo.reserveFood(UUID.randomUUID(), start, (short) 0, FOOD, 2)).orElseThrow();
            next = turn(start.snapshot(), ActionId.OFFER_FOOD, 1);
            var paid = repo.savePaidFood(acceptedDebit, next);
            var repeated = repo.savePaidFood(acceptedDebit, next);
            accepted = await(paid);
            assertEquals(accepted, await(repeated));
            assertEquals(1, accepted.snapshot().state().turns());
            assertEquals(1, accepted.snapshot().state().uses().get(ActionId.OFFER_FOOD));
            assertEquals(List.of(FOOD), await(repo.knownTamingFoods(ACTOR, accepted.snapshot().candidateId())));
            assertTrue(await(repo.knownTamingFoods(UUID.randomUUID(), accepted.snapshot().candidateId())).isEmpty());
            assertTrue(await(repo.knownTamingFoods(ACTOR, UUID.randomUUID())).isEmpty());

            String beef = "Food_Beef_Raw";
            var secondDebit = await(repo.reserveFood(UUID.randomUUID(), accepted, (short) 1, beef, 2)).orElseThrow();
            var secondTurn = turn(accepted.snapshot(), ActionId.OFFER_FOOD, 2);
            secondAccepted = await(repo.savePaidFood(secondDebit, secondTurn));
            assertEquals(List.of(beef, FOOD), await(repo.knownTamingFoods(ACTOR, accepted.snapshot().candidateId())));

            // Simulate a stopped process at the boundary where the debit outcome is unknown.
            assertTrue(await(repo.reserveFood(UUID.randomUUID(), secondAccepted, (short) 0, FOOD, 1)).isPresent());
        } finally {
            await(ledger.closeAsync());
        }

        var reopened = await(SqliteLedger.open(path, STORE, options, TIMEOUT));
        try {
            var repo = new TamingRepository(reopened, ForkJoinPool.commonPool());
            assertEquals(accepted, await(repo.paidFoodReceipt(acceptedDebit, next)).orElseThrow());
            assertEquals(accepted, await(repo.savePaidFood(acceptedDebit, next)));
            assertEquals(List.of("Food_Beef_Raw", FOOD), await(repo.knownTamingFoods(ACTOR, accepted.snapshot().candidateId())));
            assertTrue(await(repo.reserveFood(UUID.randomUUID(), accepted, (short) 0, FOOD, 1)).isEmpty());
            assertEquals(secondAccepted, await(repo.loadSession(SESSION)).orElseThrow());
        } finally {
            await(reopened.closeAsync());
        }
    }

    @Test void preparedTurnUsesNativeProofAcrossReopenAndCommitsOnlyOnce() throws Exception {
        var path = directory.resolve("prepared-food.db");
        var options = BUNDLE.defaults().storage().sqlite();
        var ledger = await(SqliteLedger.create(path, STORE, options, TIMEOUT));
        var previous = Optional.of(UUID.randomUUID());
        TamingRepository.PreparedFood prepared;
        TamingRepository.StoredSession start;
        try {
            var repo = new TamingRepository(ledger, ForkJoinPool.commonPool());
            var candidate = candidate();
            await(repo.observe(UUID.randomUUID(), ACTOR, NPC, WOLF, () -> candidate));
            start = await(repo.begin(UUID.randomUUID(), session(candidate)));
            var next = turn(start.snapshot(), ActionId.OFFER_FOOD, 1);
            prepared = await(repo.prepareFood(UUID.randomUUID(), start, (short) 0, FOOD, 2, previous, next)).orElseThrow();
            assertTrue(await(repo.prepareFood(UUID.randomUUID(), start, (short) 0, FOOD, 2, previous, next)).isEmpty());
        } finally {
            await(ledger.closeAsync());
        }

        var reopened = await(SqliteLedger.open(path, STORE, options, TIMEOUT));
        try {
            var repo = new TamingRepository(reopened, ForkJoinPool.commonPool());
            var pending = await(repo.pendingFood(ACTOR)).orElseThrow();
            assertEquals(prepared, pending);
            assertEquals(start, await(repo.loadSession(SESSION)).orElseThrow());
            assertEquals(TamingRepository.PreparedFood.Recovery.CANCEL, pending.recoveryFor(previous));
            assertEquals(TamingRepository.PreparedFood.Recovery.REVIEW, pending.recoveryFor(Optional.empty()));
            assertEquals(TamingRepository.PreparedFood.Recovery.REVIEW, pending.recoveryFor(Optional.of(UUID.randomUUID())));
            assertEquals(TamingRepository.PreparedFood.Recovery.COMMIT, pending.recoveryFor(Optional.of(prepared.debit().operation())));

            await(repo.closeDeadWildCandidate(NPC));
            assertTrue(await(repo.findCandidate(NPC)).isEmpty());
            var accepted = repo.recoverPaidFood(pending);
            var repeated = repo.recoverPaidFood(pending);
            assertEquals(prepared.next(), await(accepted).snapshot());
            assertEquals(await(accepted), await(repeated));
            assertEquals(List.of(FOOD), await(repo.knownTamingFoods(ACTOR, start.snapshot().candidateId())));
            assertEquals(await(accepted), await(repo.loadSession(SESSION)).orElseThrow());
            assertTrue(await(repo.pendingFood(ACTOR)).isEmpty());
        } finally {
            await(reopened.closeAsync());
        }
    }
}
