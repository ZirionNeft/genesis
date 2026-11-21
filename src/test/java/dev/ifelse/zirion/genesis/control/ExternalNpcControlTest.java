package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.builtin.deployables.component.DeployableComponent;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.NpcAuthority.Controller;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import org.junit.jupiter.api.Test;

import java.util.*;

import static dev.ifelse.zirion.genesis.control.ExternalNpcControl.Failure.*;
import static org.junit.jupiter.api.Assertions.*;

class ExternalNpcControlTest {
    private static final ContentId FIRST = ContentId.parse("test:first"), SECOND = ContentId.parse("test:second");
    private static final NpcIdentity NPC = new NpcIdentity(NpcControlRuntime.PROVIDER, UUID.randomUUID(), UUID.randomUUID());
    private static final Ownership UNOWNED = new Ownership(OwnerState.UNOWNED, Optional.empty());
    private static final Controller UNCLAIMED = new Controller(ClaimState.UNCLAIMED, Optional.empty());

    private static class Source implements ExternalNpcControl.Source {
        ExternalNpcControl.Reading value = new ExternalNpcControl.Reading(
                NPC, Optional.of(new StateVersion(UUID.randomUUID(), 1)), UNOWNED, UNCLAIMED);

        void update(Ownership owner, Controller controller) {
            var version = value.version().orElseThrow();
            value = new ExternalNpcControl.Reading(NPC, Optional.of(new StateVersion(version.epoch(), version.revision() + 1)), owner, controller);
        }

        @Override public ExternalNpcControl.Reading read(NpcIdentity npc) { return value; }
        @Override public boolean isCurrent(ExternalNpcControl.Reading reading) { return value == reading; }
    }

    @Test void missingAndRevokedCoverageCannotAssertFreeNpc() {
        assertThrows(IllegalArgumentException.class, () -> new ExternalNpcControl(Set.of()));
        try (var registry = new ExternalNpcControl(Set.of(FIRST, SECOND))) {
            var first = registry.register(FIRST, new Source());
            assertDenied(registry.collect(NPC), NOT_FROZEN);
            registry.register(SECOND, new Source());
            registry.freeze();
            var clear = registry.collect(NPC);
            assertEquals(UNOWNED, clear.ownership());
            assertEquals(UNCLAIMED, clear.controller());
            assertTrue(clear.version().isPresent());
            assertEquals(clear, registry.collect(NPC));

            assertThrows(IllegalStateException.class, () -> registry.register(FIRST, new Source()));
            first.close();
            assertDenied(registry.collect(NPC), MISSING_SOURCE);
        }
    }

    @Test void wrongNpcUnknownVersionsAndUnknownControllerAreRejected() {
        try (var registry = new ExternalNpcControl(Set.of(FIRST))) {
            var source = new Source();
            registry.register(FIRST, source);
            registry.freeze();
            var otherWorld = new NpcIdentity(NPC.provider(), UUID.randomUUID(), NPC.entityId());
            assertDenied(registry.collect(otherWorld), WRONG_SUBJECT);
            source.value = new ExternalNpcControl.Reading(NPC, Optional.empty(), UNOWNED, Controller.unknown());
            var review = registry.collect(NPC);
            assertDenied(review, UNKNOWN_VERSION);
            assertTrue(review.failures().contains(UNKNOWN_CONTROLLER));
        }
    }

    @Test void contradictoryOwnersAndControllersDenyWithoutChoosingAWinner() {
        try (var registry = new ExternalNpcControl(Set.of(FIRST, SECOND))) {
            var first = new Source();
            var second = new Source();
            first.update(owned(UUID.randomUUID()), claimed(FIRST));
            second.update(owned(UUID.randomUUID()), claimed(SECOND));
            registry.register(FIRST, first);
            registry.register(SECOND, second);
            registry.freeze();

            var review = registry.collect(NPC);
            assertEquals(OwnerState.CONFLICT, review.ownership().state());
            assertEquals(ClaimState.UNKNOWN, review.controller().state());
            assertEquals(Set.of(OWNER_CONFLICT, CONTROLLER_CONFLICT), review.failures());
            assertTrue(review.version().isEmpty());
        }
    }

    @Test void detectsSourceChangingDuringOtherReadAndSourceFailure() {
        try (var registry = new ExternalNpcControl(Set.of(FIRST, SECOND))) {
            var first = new Source();
            registry.register(FIRST, first);
            registry.register(SECOND, new Source() {
                @Override public ExternalNpcControl.Reading read(NpcIdentity npc) {
                    first.update(UNOWNED, UNCLAIMED);
                    return super.read(npc);
                }
            });
            registry.freeze();
            assertDenied(registry.collect(NPC), STALE_SOURCE);
        }
        try (var registry = new ExternalNpcControl(Set.of(FIRST))) {
            registry.register(FIRST, new Source() {
                @Override public ExternalNpcControl.Reading read(NpcIdentity npc) { throw new IllegalStateException("offline"); }
            });
            registry.freeze();
            assertDenied(registry.collect(NPC), SOURCE_ERROR);
        }
    }

    @Test void runtimePublishesForeignClaimsAndInvalidatesIdenticalFactsAtANewerSourceVersion() {
        var registry = new ExternalNpcControl(Set.of(FIRST));
        var source = new Source();
        var handle = registry.register(FIRST, source);
        try (var runtime = NpcControlRuntime.install(() -> null, registry)) {
            var initial = runtime.refreshExternal(NPC, null);
            source.update(owned(UUID.randomUUID()), claimed(FIRST));
            var used = runtime.refreshExternal(NPC, null);
            assertEquals(OwnerState.OWNED, used.ownership().state());
            assertTrue(used.controllers().stream().anyMatch(claim -> claim.primaryControllerId().equals(Optional.of(FIRST))));

            source.update(UNOWNED, UNCLAIMED);
            var cleared = runtime.refreshExternal(NPC, null);
            assertEquals(initial.ownership(), cleared.ownership());
            assertEquals(initial.controllers(), cleared.controllers());
            assertNotEquals(initial.version(), cleared.version());
            assertEquals(cleared.version(), runtime.refreshExternal(NPC, null).version());

            // No intermediate collect. A -> B -> A still invalidates the authority baseline.
            source.update(owned(UUID.randomUUID()), claimed(FIRST));
            source.update(UNOWNED, UNCLAIMED);
            assertNotEquals(cleared.version(), runtime.refreshExternal(NPC, null).version());
            handle.close();
            assertEquals(Gate.UNKNOWN, runtime.refreshExternal(NPC, null).controllerCoverage());
        }
        assertDenied(registry.collect(NPC), CLOSED);
    }

    @Test void nativeDeployableOwnerCanVetoWithNoExternalCoverage() {
        try (var runtime = NpcControlRuntime.install(() -> null)) {
            assertEquals(OwnerState.UNKNOWN, runtime.refreshExternal(NPC, null).ownership().state());
            var owner = UUID.randomUUID();
            var deployable = new DeployableComponent() {
                @Override public UUID getOwnerUUID() { return owner; }
            };
            var found = runtime.refreshExternal(NPC, deployable);
            assertEquals(owned(owner), found.ownership());
            assertEquals(Gate.UNKNOWN, found.controllerCoverage());
            assertTrue(found.controllers().stream().anyMatch(claim ->
                    claim.primaryControllerId().equals(Optional.of(ContentId.parse("hytale:deployable_controller")))));
            var controllerOnly = runtime.refreshExternal(NPC, new DeployableComponent());
            assertEquals(OwnerState.UNKNOWN, controllerOnly.ownership().state());
            assertTrue(controllerOnly.controllers().stream().anyMatch(claim -> claim.state() == ClaimState.CLAIMED));
            assertEquals(OwnerState.UNKNOWN, runtime.refreshExternal(NPC, null).ownership().state());
        }
    }

    private static Ownership owned(UUID owner) { return new Ownership(OwnerState.OWNED, Optional.of(owner)); }
    private static Controller claimed(ContentId controller) { return new Controller(ClaimState.CLAIMED, Optional.of(controller)); }
    private static void assertDenied(ExternalNpcControl.Review review, ExternalNpcControl.Failure reason) {
        assertTrue(review.failures().contains(reason));
        assertEquals(OwnerState.UNKNOWN, review.ownership().state());
        assertEquals(ClaimState.UNKNOWN, review.controller().state());
        assertTrue(review.version().isEmpty());
    }
}
