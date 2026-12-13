package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.core.control.WildAdoptionPolicy;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Key;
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

class NpcAdoptReleaseTest {
    @TempDir Path directory;
    @Test void successfulSessionClaimsOneNpcAndReleaseReplaysAcrossRestarts() throws Exception {
        var path = directory.resolve("control.db");
        var ledger = await(SqliteLedger.create(path, STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        var repo = new TamingRepository(ledger, ForkJoinPool.commonPool());
        var seed = candidate();
        await(repo.observe(UUID.randomUUID(), ACTOR, NPC, WOLF, () -> seed));
        var session = await(repo.begin(UUID.randomUUID(), session(seed)));
        var adopt = UUID.randomUUID();
        var release = UUID.randomUUID();

        var active = session;
        assertThrows(ExecutionException.class, () -> await(repo.commitAdoption(adopt, ACTOR, NPC, SESSION, active.version())));
        int step = 0;
        for (var action : List.of(ActionId.OFFER_FOOD, ActionId.PLAY_INVITE, ActionId.SOFT_VOICE, ActionId.GENTLE_TOUCH)) {
            session = await(repo.save(UUID.randomUUID(), ACTOR, session.version(), turn(session.snapshot(), action, ++step)));
        }
        var terminal = session.version();
        assertTrue(await(repo.loadNpcControl(NPC)).isEmpty());
        var fox = NpcTamingCatalog.bundled().forSource("Fox");
        var mismatched = assertThrows(ExecutionException.class,
                () -> await(repo.commitAdoption(adopt, ACTOR, NPC, SESSION, terminal, Optional.of(fox))));
        assertInstanceOf(IllegalArgumentException.class, mismatched.getCause());
        assertTrue(await(repo.loadNpcControl(NPC)).isEmpty());

        var first = repo.commitAdoption(adopt, ACTOR, NPC, SESSION, terminal, Optional.of(WOLF_BINDING));
        var duplicate = repo.commitAdoption(adopt, ACTOR, NPC, SESSION, terminal, Optional.of(WOLF_BINDING));
        var owned = await(first);
        assertEquals(owned, await(duplicate));
        var identity = SnapshotBinary.encode(0x4e434944, out -> out.npc(NPC));
        var bindingKey = new Key(ContentId.parse("genesis:npc_control_role"), UUID.nameUUIDFromBytes(identity.copy()));
        var legacyBinding = SnapshotBinary.encode(0x4e524f4c, out -> { out.npc(NPC); out.text("WOLF_BLACK"); });
        assertEquals(legacyBinding, await(ledger.read(bindingKey)).orElseThrow().payload());
        await(repo.closeDeadWildCandidate(NPC));
        assertTrue(await(repo.findCandidate(NPC)).isPresent());
        assertEquals(1, await(ledger.pending(20)).size());
        await(ledger.closeAsync());

        var reopened = await(SqliteLedger.open(path, STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        var live = new TamingRepository(reopened, ForkJoinPool.commonPool());
        var claim = await(live.loadNpcControl(NPC)).orElseThrow();
        assertEquals(Optional.of(ACTOR), claim.claim().owner());
        assertEquals(WildAdoptionPolicy.GENESIS_CONTROLLER, claim.claim().controller());
        assertEquals(owned, await(live.commitAdoption(adopt, ACTOR, NPC, SESSION, terminal)));
        assertThrows(ExecutionException.class, () -> await(live.releaseNpc(release, UUID.randomUUID(), NPC, owned.version())));
        assertThrows(ExecutionException.class, () -> await(live.releaseNpc(release, ACTOR, NPC, owned.version())));
        assertTrue(await(live.confirmRoleInstalled(await(live.loadNpcControlState(NPC)).orElseThrow())));
        var released = await(live.releaseNpc(release, ACTOR, NPC, owned.version()));
        assertEquals(NPC, released.npc());
        assertTrue(released.owner().isEmpty());
        assertTrue(await(live.loadNpcControl(NPC)).isEmpty());
        assertEquals(2, await(reopened.pending(20)).size());
        await(reopened.closeAsync());

        var last = await(SqliteLedger.open(path, STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT));
        try {
            var restored = new TamingRepository(last, ForkJoinPool.commonPool());
            assertEquals(released, await(restored.releaseNpc(release, ACTOR, NPC, owned.version())));
            assertEquals(owned, await(restored.commitAdoption(adopt, ACTOR, NPC, SESSION, terminal)));
            assertThrows(ExecutionException.class, () -> await(restored.commitAdoption(UUID.randomUUID(), ACTOR, NPC, SESSION, terminal)));
            assertTrue(await(restored.loadNpcControl(NPC)).isEmpty());
            var tombstone = await(restored.loadNpcControlState(NPC)).orElseThrow();
            assertEquals(NPC, tombstone.npc());
            assertEquals(released.version(), tombstone.version());
            assertTrue(tombstone.claim().isEmpty());
            await(restored.closeDeadWildCandidate(NPC));
            assertTrue(await(restored.findCandidate(NPC)).isPresent());
            assertTrue(tombstone.roleInstalled());
            assertEquals(Optional.of(WOLF_BINDING), tombstone.roleBinding());
            var events = await(restored.pendingControl(0, 1));
            var adopted = TamingRepository.controlDelivery(events.getFirst());
            var releasedEvent = TamingRepository.controlDelivery(await(restored.pendingControl(adopted.sequence(), 1)).getFirst());
            assertEquals(adopt, adopted.event());
            assertEquals(release, releasedEvent.event());
            assertEquals(NPC, releasedEvent.npc());
            assertTrue(await(restored.acknowledgeControl(adopted)));
            assertEquals(List.of(releasedEvent), await(restored.pendingControl(0, 20)).stream()
                    .map(TamingRepository::controlDelivery).toList());
            assertEquals(TamingSnapshots.candidate(seed), TamingSnapshots.candidate(await(restored.findCandidate(NPC)).orElseThrow().snapshot()));
            var owner = UUID.randomUUID();
            var next = UUID.randomUUID();
            var operation = UUID.randomUUID();
            var attempt = await(restored.beginRetaming(operation, owner, NPC, next, tombstone.version(), CLOCK.plusSeconds(15)));
            assertEquals(CANDIDATE, attempt.snapshot().candidateId());
            assertEquals(next, await(restored.beginRetaming(operation, owner, NPC, next, tombstone.version(), CLOCK.plusSeconds(15))).snapshot().sessionId());
            assertThrows(ExecutionException.class, () -> await(restored.beginRetaming(UUID.randomUUID(), ACTOR, NPC,
                    UUID.randomUUID(), tombstone.version(), CLOCK.plusSeconds(15))));
            var activeRelease = await(restored.loadNpcControlState(NPC)).orElseThrow();
            assertTrue(await(restored.isRetamingAttempt(next, NPC, activeRelease.version())));
            assertFalse(await(restored.isRetamingAttempt(next, NPC, tombstone.version())));
            assertFalse(await(restored.isRetamingAttempt(SESSION, NPC, activeRelease.version())));
            for (var action : List.of(ActionId.SOFT_VOICE, ActionId.PLAY_INVITE, ActionId.PLAY_INVITE,
                    ActionId.GENTLE_APPROACH, ActionId.GENTLE_TOUCH)) {
                attempt = await(restored.save(UUID.randomUUID(), owner, attempt.version(), turn(attempt.snapshot(), action, ++step + 15)));
            }
            var adoptedAgain = await(restored.commitAdoption(UUID.randomUUID(), owner, NPC, next, attempt.version()));
            assertEquals(Optional.of(owner), adoptedAgain.owner());
            assertEquals(NPC, adoptedAgain.npc());
            assertTrue(await(restored.loadNpcControlState(NPC)).orElseThrow().roleInstalled());
            assertEquals(TamingSnapshots.candidate(seed), TamingSnapshots.candidate(await(restored.findCandidate(NPC)).orElseThrow().snapshot()));
        } finally {
            await(last.closeAsync());
        }
    }
}
