package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ForkJoinPool;

import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class NpcControlStorageTest {
    @TempDir Path directory;

    @Test void reopensPositiveClaimWithoutOccupyingCandidateBindingOrReassigningOwner() throws Exception {
        var file = directory.resolve("control.db");
        var ledger = await(SqliteLedger.create(file, STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        var repo = new TamingRepository(ledger, ForkJoinPool.commonPool());
        var controller = ContentId.parse("genesis:primary_controller");
        var claim = new NpcControlRecord(NPC, Optional.of(ACTOR), controller);
        assertTrue(await(repo.loadNpcControl(NPC)).isEmpty());
        var saved = await(repo.recordNpcControl(claim));
        assertEquals(saved, await(repo.recordNpcControl(claim)));
        assertTrue(await(ledger.findNpc(NPC)).isEmpty());
        var candidate = await(repo.observe(UUID.randomUUID(), ACTOR, NPC, WOLF, TamingStoreFixtures::candidate));
        await(ledger.closeAsync());

        var reopened = await(SqliteLedger.open(file, STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        try {
            var live = new TamingRepository(reopened, ForkJoinPool.commonPool());
            assertEquals(saved, await(live.loadNpcControl(NPC)).orElseThrow());
            assertEquals(TamingSnapshots.candidate(candidate.snapshot()),
                    TamingSnapshots.candidate(await(live.findCandidate(NPC)).orElseThrow().snapshot()));
            var elsewhere = new NpcIdentity(NPC.provider(), UUID.randomUUID(), NPC.entityId());
            assertTrue(await(live.loadNpcControl(elsewhere)).isEmpty());
            assertThrows(ExecutionException.class, () -> await(live.recordNpcControl(
                    new NpcControlRecord(NPC, Optional.empty(), ContentId.parse("other:controller")))));
            assertEquals(saved, await(live.loadNpcControl(NPC)).orElseThrow());
        } finally {
            await(reopened.closeAsync());
        }
    }
}
