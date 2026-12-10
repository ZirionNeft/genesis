package dev.ifelse.zirion.genesis.core.control;

import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import org.junit.jupiter.api.Test;
import java.util.*;
import java.util.concurrent.*;
import static dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import static dev.ifelse.zirion.genesis.core.control.NpcAuthority.*;
import static org.junit.jupiter.api.Assertions.*;

class NpcAuthorityTest {
    static final ContentId SOURCE = ContentId.parse("test:authority"), OTHER = ContentId.parse("test:other");
    static final NpcIdentity NPC = new NpcIdentity(ContentId.parse("test:provider"), UUID.randomUUID(), UUID.randomUUID());
    static Observation free(Origin origin) { return new Observation(Optional.of(origin), Optional.of(new Ownership(OwnerState.UNOWNED, Optional.empty())),
            Optional.of(new Controller(ClaimState.UNCLAIMED, Optional.empty()))); }
    static Observation owned(Origin origin, UUID owner, ContentId controller) { return new Observation(Optional.of(origin),
            Optional.of(new Ownership(OwnerState.OWNED, Optional.of(owner))), Optional.of(new Controller(ClaimState.CLAIMED, Optional.of(controller)))); }
    static final class Scene {
        final NpcAuthority authority = new NpcAuthority(Map.of(SOURCE, Set.of(Domain.values())));
        final NpcAuthority.Publisher source = authority.enroll(SOURCE);
        Scene() { authority.freeze(); }
        void write(Observation value) { source.publish(NPC, authority.read(NPC).version(), value); }
    }
    @Test void absentSourcesAndRecordsNeverMeanWildUnownedOrUnclaimed() {
        var authority = new NpcAuthority(Map.of(SOURCE, Set.of(Domain.values()))); authority.freeze(); var value = authority.read(NPC);
        assertEquals(Origin.UNKNOWN, value.provenance()); assertEquals(OwnerState.UNKNOWN, value.ownership().state());
        assertEquals(Gate.UNKNOWN, value.controllerCoverage()); assertEquals(ClaimState.UNKNOWN, value.controllers().getFirst().state());
        var empty = new NpcAuthority(Map.of()); empty.freeze();
        assertEquals(OwnerState.UNKNOWN, empty.read(NPC).ownership().state()); assertEquals(Gate.UNKNOWN, empty.read(NPC).controllerCoverage());
    }
    @Test void onlyEnrolledCapabilitiesCanPublishAndRegistrationFreezes() {
        var authority = new NpcAuthority(Map.of(SOURCE, Set.of(Domain.values()))); var source = authority.enroll(SOURCE);
        assertThrows(IllegalStateException.class, () -> source.publish(NPC, authority.read(NPC).version(), free(Origin.VANILLA_WILD)));
        assertThrows(IllegalStateException.class, () -> authority.enroll(SOURCE)); assertThrows(IllegalStateException.class, () -> authority.enroll(OTHER));
        authority.freeze(); assertThrows(IllegalStateException.class, () -> authority.enroll(OTHER));
        source.publish(NPC, authority.read(NPC).version(), free(Origin.VANILLA_WILD)); assertEquals(Origin.VANILLA_WILD, authority.read(NPC).provenance());
        assertEquals(0, Snapshot.class.getConstructors().length);
    }
    @Test void completePositiveObservationsAreImmutableAndReadsDoNotAdvanceRevision() {
        var scene = new Scene(); scene.write(free(Origin.VANILLA_WILD)); var before = scene.authority.read(NPC);
        for (int i = 0; i < 100; i++) assertEquals(before.version(), scene.authority.read(NPC).version());
        scene.write(free(Origin.VANILLA_WILD)); assertEquals(before.version(), scene.authority.read(NPC).version());
        assertEquals(OwnerState.UNOWNED, before.ownership().state()); assertEquals(Gate.PASS, before.controllerCoverage());
        assertThrows(UnsupportedOperationException.class, () -> before.observations().clear());
        assertThrows(UnsupportedOperationException.class, () -> before.controllers().clear());
        scene.write(owned(Origin.VANILLA_WILD, UUID.randomUUID(), OTHER));
        assertEquals(OwnerState.UNOWNED, before.ownership().state()); assertFalse(scene.authority.isCurrent(before));
    }
    @Test void provenanceIsHistoricalAndCannotBePromotedFromAdminEvenAfterWithdrawal() {
        var scene = new Scene(); scene.write(free(Origin.ADMIN_FIXTURE)); var version = scene.authority.read(NPC).version();
        assertThrows(IllegalArgumentException.class, () -> scene.write(free(Origin.VANILLA_WILD))); assertEquals(version, scene.authority.read(NPC).version());
        scene.source.withdraw(NPC, version); assertEquals(Origin.UNKNOWN, scene.authority.read(NPC).provenance());
        assertThrows(IllegalArgumentException.class, () -> scene.write(free(Origin.VANILLA_WILD)));
        scene.write(free(Origin.ADMIN_FIXTURE)); assertEquals(Origin.ADMIN_FIXTURE, scene.authority.read(NPC).provenance());
    }
    @Test void sourceUncertaintyWithdrawsApprovalWithoutErasingKnownHistory() {
        var scene = new Scene(); scene.write(free(Origin.ADMIN_FIXTURE)); var before = scene.authority.read(NPC);
        scene.write(new Observation(Optional.of(Origin.UNKNOWN), Optional.empty(), Optional.empty()));
        assertEquals(Origin.UNKNOWN, scene.authority.read(NPC).provenance()); assertFalse(scene.authority.isCurrent(before));
        scene.write(new Observation(Optional.of(Origin.CONFLICT), Optional.empty(), Optional.empty()));
        assertEquals(Origin.CONFLICT, scene.authority.read(NPC).provenance());
        assertThrows(IllegalArgumentException.class, () -> scene.write(free(Origin.VANILLA_WILD)));
        scene.write(free(Origin.ADMIN_FIXTURE)); assertEquals(Origin.ADMIN_FIXTURE, scene.authority.read(NPC).provenance());
    }
    @Test void controlAndOwnershipAreIndependentOfProvenanceAndAbaInvalidatesSnapshot() {
        var scene = new Scene(); scene.write(free(Origin.VANILLA_WILD)); var before = scene.authority.read(NPC);
        scene.write(owned(Origin.VANILLA_WILD, UUID.randomUUID(), OTHER)); scene.write(free(Origin.VANILLA_WILD)); var after = scene.authority.read(NPC);
        assertEquals(before.provenance(), after.provenance()); assertEquals(before.ownership(), after.ownership()); assertEquals(before.controllers(), after.controllers());
        assertTrue(after.version().revision() > before.version().revision()); assertFalse(scene.authority.isCurrent(before));
        assertThrows(IllegalStateException.class, () -> scene.source.publish(NPC, before.version(), free(Origin.VANILLA_WILD)));
    }
    @Test void missingExternalCoverageKeepsDenialEvenForKnownGenesisFacts() {
        var authority = new NpcAuthority(Map.of(SOURCE, Set.of(Domain.values()), OTHER, Set.of(Domain.OWNERSHIP, Domain.CONTROL)));
        var source = authority.enroll(SOURCE); authority.freeze(); source.publish(NPC, authority.read(NPC).version(), free(Origin.VANILLA_WILD));
        var result = authority.read(NPC); assertEquals(Origin.VANILLA_WILD, result.provenance());
        assertEquals(OwnerState.UNKNOWN, result.ownership().state()); assertEquals(Gate.UNKNOWN, result.controllerCoverage());
    }
    @Test void contradictorySourcesAreRetainedAsConflictRatherThanChoosingAWinner() {
        var authority = new NpcAuthority(Map.of(SOURCE, Set.of(Domain.values()), OTHER, Set.of(Domain.values())));
        var a = authority.enroll(SOURCE); var b = authority.enroll(OTHER); authority.freeze();
        a.publish(NPC, authority.read(NPC).version(), owned(Origin.VANILLA_WILD, UUID.randomUUID(), SOURCE));
        b.publish(NPC, authority.read(NPC).version(), owned(Origin.EXTERNAL, UUID.randomUUID(), OTHER));
        var result = authority.read(NPC); assertEquals(Origin.CONFLICT, result.provenance()); assertEquals(OwnerState.CONFLICT, result.ownership().state());
        assertEquals(2, result.controllers().size());
    }
    @Test void domainCapabilityCannotForgeAnotherDomain() {
        var authority = new NpcAuthority(Map.of(SOURCE, Set.of(Domain.CONTROL))); var source = authority.enroll(SOURCE); authority.freeze();
        assertThrows(IllegalArgumentException.class, () -> source.publish(NPC, authority.read(NPC).version(), free(Origin.VANILLA_WILD)));
        assertEquals(0, authority.read(NPC).version().revision());
    }
    @Test void revokedAndWithdrawnSourcesLoseAuthorityWithoutUnclaimingTheNpc() {
        var scene = new Scene(); scene.write(free(Origin.VANILLA_WILD)); var before = scene.authority.read(NPC); scene.source.revoke();
        var missing = scene.authority.read(NPC); assertEquals(Origin.UNKNOWN, missing.provenance()); assertEquals(OwnerState.UNKNOWN, missing.ownership().state());
        assertFalse(scene.authority.isCurrent(before)); assertThrows(IllegalStateException.class, () -> scene.write(free(Origin.VANILLA_WILD)));
    }
    @Test void epochsIssuersAndIdentityNamespacesPreventSnapshotRelabelling() {
        var first = new Scene(); first.write(free(Origin.VANILLA_WILD)); var snapshot = first.authority.read(NPC); var second = new Scene();
        assertFalse(second.authority.isCurrent(snapshot)); assertNotEquals(snapshot.version().epoch(), second.authority.read(NPC).version().epoch());
        var otherWorld = new NpcIdentity(NPC.provider(), UUID.randomUUID(), NPC.entityId()); assertEquals(Origin.UNKNOWN, first.authority.read(otherWorld).provenance());
        first.authority.close(); assertFalse(first.authority.isCurrent(snapshot)); assertEquals(Origin.UNKNOWN, first.authority.read(NPC).provenance());
    }
    @Test void concurrentCasCannotInstallTwoOwnersFromTheSameRevision() throws Exception {
        var scene = new Scene(); scene.write(free(Origin.VANILLA_WILD)); var expected = scene.authority.read(NPC).version(); var start = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var tasks = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 2; i++) {
                tasks.add(threads.submit(() -> {
                    start.await(); try { scene.source.publish(NPC, expected, owned(Origin.VANILLA_WILD, UUID.randomUUID(), OTHER)); return true; }
                    catch (IllegalStateException stale) { return false; }
                }));
            }
            start.countDown(); int wins = 0; for (var task : tasks) {
                if (task.get(5, TimeUnit.SECONDS)) wins++;
            }
            assertEquals(1, wins); assertEquals(expected.revision() + 1, scene.authority.read(NPC).version().revision());
        }
    }
}
