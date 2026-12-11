package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.NpcAuthority;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NpcControlRuntimeTest {
    private static NpcIdentity npc() { return new NpcIdentity(NpcControlRuntime.PROVIDER, UUID.randomUUID(), UUID.randomUUID()); }

    @Test void inspectionNeverCreatesWildOrUnownedFacts() {
        try (var runtime = NpcControlRuntime.install(() -> null)) {
            var npc = npc(); var first = NpcControlRuntime.inspect(npc).orElseThrow();
            assertEquals(Origin.UNKNOWN, first.provenance());
            assertEquals(OwnerState.UNKNOWN, first.ownership().state());
            assertEquals(Gate.UNKNOWN, first.controllerCoverage());
            assertTrue(first.controllers().stream().allMatch(c -> c.state() == ClaimState.UNKNOWN));
            assertTrue(first.observations().isEmpty());
            assertEquals(first.version(), NpcControlRuntime.inspect(npc).orElseThrow().version());
        }
    }

    @Test void diagnosticCreationIsTrustedOnlyAsAdminAndCannotAssertExternalFreedom() {
        try (var runtime = NpcControlRuntime.install(() -> null)) {
            var npc = npc(); var observer = runtime.diagnosticObserver(); observer.created(npc);
            var created = NpcControlRuntime.inspect(npc).orElseThrow();
            assertEquals(Origin.ADMIN_FIXTURE, created.provenance());
            assertEquals(OwnerState.UNKNOWN, created.ownership().state());
            assertEquals(Gate.UNKNOWN, created.controllerCoverage());
            var control = created.controllers().stream().filter(c -> c.state() == ClaimState.CLAIMED).findFirst().orElseThrow();
            assertEquals("genesis:diagnostic_fixture_controller", control.primaryControllerId().orElseThrow().toString());
            assertTrue(created.controllers().stream().anyMatch(c -> c.state() == ClaimState.UNKNOWN));
            observer.contactRoleApplied(npc, true);
            var contact = NpcControlRuntime.inspect(npc).orElseThrow();
            assertTrue(contact.version().revision() > created.version().revision());
            assertTrue(contact.controllers().stream().anyMatch(c -> c.primaryControllerId().map(id -> id.toString().equals("genesis:diagnostic_contact_controller")).orElse(false)));
            observer.contactRoleApplied(npc, false);
            var reset = NpcControlRuntime.inspect(npc).orElseThrow();
            assertEquals(created.controllers(), reset.controllers());
            assertNotEquals(created.version(), reset.version());
            assertEquals(Origin.ADMIN_FIXTURE, reset.provenance());
            assertThrows(IllegalStateException.class, () -> observer.created(npc));
            assertThrows(IllegalStateException.class, () -> observer.contactRoleApplied(npc(), true));
        }
    }

    @Test void lifecycleInvalidatesOldHandlesAndRestartDoesNotPromotePersistedFixtures() {
        var npc = npc(); var old = NpcControlRuntime.install(() -> null); var observer = old.diagnosticObserver();
        observer.created(npc); var version = NpcControlRuntime.inspect(npc).orElseThrow().version();
        assertThrows(IllegalStateException.class, () -> NpcControlRuntime.install(() -> null));
        assertEquals(Origin.ADMIN_FIXTURE, NpcControlRuntime.inspect(npc).orElseThrow().provenance());
        old.close(); assertTrue(NpcControlRuntime.inspect(npc).isEmpty());
        assertThrows(IllegalStateException.class, () -> observer.contactRoleApplied(npc, true));
        try (var restarted = NpcControlRuntime.install(() -> null)) {
            old.close(); // Stale lifecycle cannot detach the new instance.
            var reloaded = NpcControlRuntime.inspect(npc).orElseThrow();
            assertEquals(Origin.UNKNOWN, reloaded.provenance());
            assertEquals(OwnerState.UNKNOWN, reloaded.ownership().state());
            assertNotEquals(version.epoch(), reloaded.version().epoch());
        }
    }

    @Test void duplicateInstallationDoesNotCloseSourcesOfActiveRuntime() {
        var npc = npc();
        var sourceId = ExternalNpcControl.UNCONFIGURED;
        var sources = new ExternalNpcControl(Set.of(sourceId));
        var reading = new ExternalNpcControl.Reading(npc, Optional.of(new StateVersion(UUID.randomUUID(), 1)),
                new Ownership(OwnerState.UNOWNED, Optional.empty()),
                new NpcAuthority.Controller(ClaimState.UNCLAIMED, Optional.empty()));
        sources.register(sourceId, new ExternalNpcControl.Source() {
            @Override public ExternalNpcControl.Reading read(NpcIdentity ignored) { return reading; }
            @Override public boolean isCurrent(ExternalNpcControl.Reading current) { return reading.equals(current); }
        });

        try (var runtime = NpcControlRuntime.install(() -> null, sources)) {
            var coverage = runtime.roleCoverage(npc);
            assertTrue(coverage.isPresent());
            assertThrows(IllegalStateException.class, () -> NpcControlRuntime.install(() -> null, sources));
            assertEquals(coverage, runtime.roleCoverage(npc));
        }
    }
}
