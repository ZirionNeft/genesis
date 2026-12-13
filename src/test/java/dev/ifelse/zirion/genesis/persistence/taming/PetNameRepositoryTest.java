package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;

import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class PetNameRepositoryTest {
    @TempDir Path directory;

    @Test void renamePersistsAcrossRestartAndIsFencedByOwnership() throws Exception {
        var path = directory.resolve("pet-name.db");
        var firstOperation = UUID.randomUUID();
        TamingRepository.StoredPetName first;
        var ledger = await(SqliteLedger.create(path, STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        try {
            var repo = new TamingRepository(ledger, Runnable::run);
            adopt(repo);
            assertTrue(await(repo.loadPetName(NPC)).isEmpty());
            var pet = await(repo.loadNpcControlState(NPC)).orElseThrow();
            var candidate = await(repo.findCandidate(NPC)).orElseThrow();
            assertThrows(IllegalArgumentException.class,
                    () -> repo.renamePet(UUID.randomUUID(), UUID.randomUUID(), pet, candidate, "Пломбир", CLOCK));
            var result = await(repo.renamePet(firstOperation, ACTOR, pet, candidate, "  Пломбир ", CLOCK));
            assertTrue(result.changed());
            first = result.name().orElseThrow();
            assertEquals("Пломбир", first.name());
            assertFalse(first.offended());
        } finally {
            await(ledger.closeAsync());
        }

        var reopened = await(SqliteLedger.open(path, STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        try {
            var repo = new TamingRepository(reopened, Runnable::run);
            assertEquals(first, await(repo.loadPetName(NPC)).orElseThrow());
            var pet = await(repo.loadNpcControlState(NPC)).orElseThrow();
            var candidate = await(repo.findCandidate(NPC)).orElseThrow();
            var replay = await(repo.renamePet(firstOperation, ACTOR, pet, candidate, "Пломбир", CLOCK.plusSeconds(5)));
            assertEquals(Optional.of(first), replay.name());
            assertFalse(replay.changed());
            assertFalse(await(repo.renamePet(UUID.randomUUID(), ACTOR, pet, candidate, "Пломбир", CLOCK.plusSeconds(10))).changed());

            var recent = await(repo.renamePet(UUID.randomUUID(), ACTOR, pet, candidate, "Шишка", CLOCK.plusSeconds(30))).name().orElseThrow();
            assertTrue(recent.offended());
            assertEquals("Шишка", recent.name());
            var reset = await(repo.renamePet(UUID.randomUUID(), ACTOR, pet, candidate, "",
                    recent.changedAt().plus(TamingRepository.PET_RENAME_SENSITIVITY))).name().orElseThrow();
            assertFalse(reset.offended());
            assertEquals("", reset.name());
            assertEquals(pet, await(repo.loadNpcControlState(NPC)).orElseThrow());

            await(repo.releaseNpc(UUID.randomUUID(), ACTOR, NPC, pet.version()));
            var rejected = assertThrows(ExecutionException.class,
                    () -> await(repo.renamePet(UUID.randomUUID(), ACTOR, pet, candidate, "Новый", CLOCK.plusSeconds(700))));
            assertInstanceOf(LedgerConflict.class, rejected.getCause());
            assertEquals(reset, await(repo.loadPetName(CANDIDATE)).orElseThrow());
        } finally {
            await(reopened.closeAsync());
        }
    }

    @Test void namesAreUnicodeTextWithoutLineOrFormattingControls() {
        assertEquals("Ёж", TamingRepository.normalizePetName("  Е\u0308ж "));
        assertThrows(IllegalArgumentException.class, () -> TamingRepository.normalizePetName("А\nБ"));
        assertThrows(IllegalArgumentException.class, () -> TamingRepository.normalizePetName("A\u202EB"));
        assertThrows(IllegalArgumentException.class, () -> TamingRepository.normalizePetName("Я".repeat(25)));
    }

    private static void adopt(TamingRepository repo) throws Exception {
        var candidate = candidate();
        await(repo.observe(UUID.randomUUID(), ACTOR, NPC, WOLF, () -> candidate));
        var attempt = await(repo.begin(UUID.randomUUID(), session(candidate)));
        int step = 0;
        for (var action : List.of(ActionId.OFFER_FOOD, ActionId.PLAY_INVITE, ActionId.SOFT_VOICE, ActionId.GENTLE_TOUCH)) {
            attempt = await(repo.save(UUID.randomUUID(), ACTOR, attempt.version(), turn(attempt.snapshot(), action, ++step)));
        }
        await(repo.commitAdoption(UUID.randomUUID(), ACTOR, NPC, SESSION, attempt.version(), Optional.of(WOLF_BINDING)));
        await(repo.confirmRoleInstalled(await(repo.loadNpcControlState(NPC)).orElseThrow()));
    }
}
