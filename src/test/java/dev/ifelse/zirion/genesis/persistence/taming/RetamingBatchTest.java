package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.taming.TamingResolver;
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

class RetamingBatchTest {
    @TempDir Path directory;

    @Test
    void autoUsesRetainedGenomeAndPaidTurnsAndInterruptedRetryRetainsTrust() throws Exception {
        var ledger = await(SqliteLedger.create(directory.resolve("retaming.db"), STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        try {
            var repo = new TamingRepository(ledger, ForkJoinPool.commonPool());
            var candidate = candidate();
            await(repo.observe(UUID.randomUUID(), ACTOR, NPC, WOLF, () -> candidate));
            var first = await(repo.begin(UUID.randomUUID(), session(candidate)));
            int seconds = 0;
            for (var move : List.of(ActionId.OFFER_FOOD, ActionId.PLAY_INVITE, ActionId.SOFT_VOICE, ActionId.GENTLE_TOUCH)) {
                first = await(repo.save(UUID.randomUUID(), ACTOR, first.version(), turn(first.snapshot(), move, ++seconds)));
            }
            var taken = await(repo.commitAdoption(UUID.randomUUID(), ACTOR, NPC, SESSION, first.version(), Optional.of(ControlRoleBinding.WOLF_BLACK)));
            await(repo.confirmRoleInstalled(await(repo.loadNpcControlState(NPC)).orElseThrow()));
            var released = await(repo.releaseNpc(UUID.randomUUID(), ACTOR, NPC, taken.version()));

            var defaults = first.snapshot().state().context().policy();
            var auto = new ServerConfig.Taming(defaults.enabled(), false, defaults.initialTrust(), defaults.initialFear(),
                    defaults.trustThreshold(), defaults.criticalFearThreshold(), defaults.failureFearThreshold(),
                    defaults.maxContactRounds(), defaults.retainedTrustOnInterrupt(), defaults.quickTamingEnabled(),
                    defaults.quickTamingUnlocksAfterSpeciesTamings(), defaults.reactionTimerEnabled());
            var rules = new TamingRepository.RetamingRules(1, auto, SESSION, await(repo.loadSession(SESSION)).orElseThrow().version());
            var own = UUID.randomUUID();
            var next = await(repo.beginRetaming(UUID.randomUUID(), own, NPC, UUID.randomUUID(), released.version(), CLOCK.plusSeconds(5), rules));
            var baseline = next.snapshot();
            assertFalse(baseline.state().context().policy().minigameEnabled());
            var resolver = new TamingResolver(baseline.state().context());
            var move = assertInstanceOf(TamingResolver.Turn.class, resolver.automaticStep(baseline.state(), FACTS));
            assertEquals(ActionId.OFFER_FOOD, move.action());
            var debit = await(repo.reserveFood(UUID.randomUUID(), next, (short) 0, "Food_Wildmeat_Raw", 2)).orElseThrow();
            next = await(repo.savePaidFood(debit, baseline.after(move, CLOCK.plusSeconds(6))));
            var saved = next.snapshot().after(resolver.interrupt(next.snapshot().state()), CLOCK.plusSeconds(7));
            var stopped = await(repo.save(UUID.randomUUID(), own, next.version(), saved));
            var control = await(repo.loadNpcControlState(NPC)).orElseThrow();
            var retry = UUID.randomUUID();
            var current = new TamingRepository.RetamingRules(2, defaults, saved.sessionId(), stopped.version());
            var deadline = saved.retryAt().orElseThrow();
            assertThrows(ExecutionException.class, () -> await(repo.beginRetaming(UUID.randomUUID(), own, NPC, retry,
                    control.version(), deadline.minusNanos(1), current)));
            var restarted = await(repo.beginRetaming(UUID.randomUUID(), own, NPC, retry, control.version(), deadline, current));
            assertEquals(saved.retainedTrust(), restarted.snapshot().state().trust());
            assertEquals(defaults.initialFear(), restarted.snapshot().state().fear());
            assertEquals(0, restarted.snapshot().state().turns());
            assertEquals(baseline.state().context(), restarted.snapshot().state().context());
            assertEquals(TamingSnapshots.candidate(candidate),
                    TamingSnapshots.candidate(await(repo.findCandidate(NPC)).orElseThrow().snapshot()));
            assertEquals(0, TamingRepository.nextRetamingSession(saved, UUID.randomUUID(), UUID.randomUUID(), deadline, current).state().turns());
            assertEquals(defaults.initialTrust(), TamingRepository.nextRetamingSession(saved, UUID.randomUUID(),
                    UUID.randomUUID(), deadline, current).state().trust());

            var rebound = await(repo.loadNpcControlState(NPC)).orElseThrow();
            var managed = await(TamingRepository.openRuntime(ledger, ForkJoinPool.commonPool()));
            assertEquals(restarted, await(managed.attachRetaming(restarted, NPC, rebound.version(), own)));
            assertThrows(ExecutionException.class, () -> await(managed.attachRetaming(restarted, NPC, rebound.version(), ACTOR)));
            assertThrows(ExecutionException.class, () -> await(managed.attachRetaming(restarted, NPC, control.version(), own)));

            var unsuccessful = restarted;
            for (int index = 1; unsuccessful.snapshot().state().outcome() == TamingResolver.Outcome.ACTIVE; index++) {
                var failedTurn = resolver.turn(unsuccessful.snapshot().state(),
                        new TamingResolver.Request(index - 1, resolver.cue(unsuccessful.snapshot().state()), ActionId.GENTLE_TOUCH), FACTS);
                var updated = unsuccessful.snapshot().after(failedTurn, deadline.plusSeconds(index));
                unsuccessful = await(managed.save(UUID.randomUUID(), own, unsuccessful.version(), updated));
            }
            assertNotEquals(TamingResolver.Outcome.SUCCEEDED, unsuccessful.snapshot().state().outcome());
            var failed = unsuccessful;
            var afterLoss = new TamingRepository.RetamingRules(3, defaults, retry, failed.version());
            var ready = failed.snapshot().retryAt().orElseThrow();
            assertThrows(ExecutionException.class, () -> await(managed.beginRetaming(UUID.randomUUID(), own, NPC, UUID.randomUUID(),
                    rebound.version(), ready.minusNanos(1), afterLoss)));
            var newAttempt = await(managed.beginRetaming(UUID.randomUUID(), own, NPC, UUID.randomUUID(), rebound.version(), ready, afterLoss));
            assertEquals(defaults.initialTrust(), newAttempt.snapshot().state().trust());
            assertEquals(defaults.initialFear(), newAttempt.snapshot().state().fear());

            var winning = newAttempt;
            int elapsed = 0;
            for (var action : List.of(ActionId.SOFT_VOICE, ActionId.PLAY_INVITE, ActionId.PLAY_INVITE,
                    ActionId.GENTLE_APPROACH, ActionId.GENTLE_TOUCH)) {
                var snapshot = winning.snapshot();
                var rule = new TamingResolver(snapshot.state().context());
                var turn = rule.turn(snapshot.state(),
                        new TamingResolver.Request(elapsed, rule.cue(snapshot.state()), action), FACTS);
                var advanced = snapshot.after(turn, ready.plusSeconds(++elapsed));
                winning = await(managed.save(UUID.randomUUID(), own, winning.version(), advanced));
            }
            assertEquals(TamingResolver.Outcome.SUCCEEDED, winning.snapshot().state().outcome());
            var completed = winning;
            var success = completed.snapshot();
            var hit = success.after(new TamingResolver(success.state().context()).attacked(success.state()), ready.plusSeconds(6));
            assertEquals(0, hit.retainedTrust());
            assertEquals(100, hit.state().fear());
            assertEquals(success.state().turns(), hit.state().turns());
            assertEquals(success.state().uses(), hit.state().uses());
            var operation = UUID.randomUUID();
            assertThrows(ExecutionException.class, () -> await(managed.save(operation, own, completed.version(), hit)));
            var appliedHit = await(managed.saveContactHit(operation, own, completed.version(), hit, NPC));
            assertEquals(appliedHit, await(managed.saveContactHit(operation, own, completed.version(), hit, NPC)));
            assertThrows(ExecutionException.class, () -> await(managed.commitAdoption(UUID.randomUUID(), own, NPC,
                    success.sessionId(), completed.version())));
            assertTrue(await(managed.loadNpcControl(NPC)).isEmpty());
            assertEquals(TamingSnapshots.candidate(candidate),
                    TamingSnapshots.candidate(await(managed.findCandidate(NPC)).orElseThrow().snapshot()));
        } finally { await(ledger.closeAsync()); }
    }
}
