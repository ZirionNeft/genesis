package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static dev.ifelse.zirion.genesis.control.DiagnosticControlGate.Coverage.*;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosticControlGateTest {
    @Test void fixtureRequiresExplicitClearCoverageInEachControllerPhase() {
        var npc = new NpcIdentity(NpcControlRuntime.PROVIDER, UUID.randomUUID(), UUID.randomUUID());
        try (var runtime = NpcControlRuntime.install(() -> null)) {
            var observer = runtime.diagnosticObserver();
            var gate = new DiagnosticControlGate();
            gate.setCoverage(npc, CLEAR);
            assertTrue(gate.read(npc, false, false).isEmpty());
            observer.created(npc);
            for (var blocked : new DiagnosticControlGate.Coverage[]{UNKNOWN, EXTERNAL_OWNER, EXTERNAL_CONTROLLER}) {
                gate.setCoverage(npc, blocked);
                assertTrue(gate.read(npc, false, false).isEmpty(), blocked.name());
            }
            gate.setCoverage(npc, CLEAR);
            var first = gate.read(npc, false, false).orElseThrow();
            assertTrue(gate.read(npc, false, true).isEmpty());
            assertTrue(gate.read(npc, true, false).isEmpty());
            gate.setCoverage(npc, EXTERNAL_CONTROLLER);
            gate.setCoverage(npc, CLEAR);
            assertNotEquals(first, gate.read(npc, false, false).orElseThrow());
            observer.contactRoleApplied(npc, true);
            assertTrue(gate.read(npc, false, false).isEmpty());
            var contact = gate.read(npc, true, false).orElseThrow();
            observer.contactRoleApplied(npc, false);
            assertNotEquals(contact.authority(), gate.read(npc, false, false).orElseThrow().authority());

            var gameplay = NpcControlRuntime.inspect(npc).orElseThrow();
            assertEquals(Origin.ADMIN_FIXTURE, gameplay.provenance());
            assertEquals(OwnerState.UNKNOWN, gameplay.ownership().state());
            assertEquals(Gate.UNKNOWN, gameplay.controllerCoverage());
        }
    }
}
