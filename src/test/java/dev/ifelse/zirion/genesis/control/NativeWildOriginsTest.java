package dev.ifelse.zirion.genesis.control;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import java.util.UUID;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.taming.WildOriginRecord;
import static org.junit.jupiter.api.Assertions.*;

class NativeWildOriginsTest {
    @Test void targetArtifactMatchesAndAnOrdinaryJavaCallCannotAssertNativeWorldCreation() {
        assertTrue(NativeWildOrigins.verifyArtifact());assertFalse(NativeWildOrigins.nativeBirthCall());
    }
    @Test void reloadAcceptsOnlyAnAuditedSourceAndTheSameBirth() {
        var npc = new NpcIdentity(NpcControlRuntime.PROVIDER, UUID.randomUUID(), UUID.randomUUID());
        var instant = Instant.parse("2026-12-01T00:00:00Z");
        var observed = new WildOriginRecord(npc, "Fox", "FoxSpawn", instant, NativeWildOrigins.SOURCE);
        String oldSource = "f148014b7c8941d817c1e457b364860b0100739cd9560f0ed5d94d7b5f58ec64";
        assertTrue(NativeWildOrigins.matchesReload(observed, observed));
        assertTrue(NativeWildOrigins.matchesReload(new WildOriginRecord(npc, "Fox", "FoxSpawn", instant, oldSource), observed));
        assertFalse(NativeWildOrigins.matchesReload(new WildOriginRecord(npc, "Fox", "FoxSpawn", instant, "0".repeat(64)), observed));
        assertFalse(NativeWildOrigins.matchesReload(new WildOriginRecord(npc, "Fox", "FoxSpawn", instant.plusSeconds(1), oldSource), observed));
        assertFalse(NativeWildOrigins.matchesReload(new WildOriginRecord(npc, "Wolf_Black", "FoxSpawn", instant, oldSource), observed));
        assertFalse(NativeWildOrigins.matchesReload(new WildOriginRecord(npc, "Fox", "AnotherSpawn", instant, oldSource), observed));
    }
    @Test void trustedBirthPublishesOnlyProvenanceAndUnloadInvalidatesTheSnapshot() {
        var npc=new NpcIdentity(NpcControlRuntime.PROVIDER,UUID.randomUUID(),UUID.randomUUID());
        try(var runtime=NpcControlRuntime.install(()->null)) {
            runtime.nativeWild(npc);var first=NpcControlRuntime.inspect(npc).orElseThrow();
            assertEquals(Origin.VANILLA_WILD,first.provenance());assertEquals(OwnerState.UNKNOWN,first.ownership().state());assertEquals(Gate.UNKNOWN,first.controllerCoverage());
            runtime.withdrawNativeWild(npc);var unavailable=NpcControlRuntime.inspect(npc).orElseThrow();assertEquals(Origin.UNKNOWN,unavailable.provenance());
            runtime.nativeWild(npc);var loaded=NpcControlRuntime.inspect(npc).orElseThrow();assertEquals(Origin.VANILLA_WILD,loaded.provenance());
            assertNotEquals(first.version(),loaded.version());assertTrue(loaded.version().revision()>first.version().revision());
        }
    }
    @Test void diagnosticBirthCannotBePromotedAndClosedBackendCannotPublish() {
        var npc=new NpcIdentity(NpcControlRuntime.PROVIDER,UUID.randomUUID(),UUID.randomUUID());var runtime=NpcControlRuntime.install(()->null);
        runtime.diagnosticObserver().created(npc);assertThrows(IllegalStateException.class,()->runtime.nativeWild(npc));
        assertEquals(Origin.ADMIN_FIXTURE,NpcControlRuntime.inspect(npc).orElseThrow().provenance());runtime.close();
        assertThrows(IllegalStateException.class,()->runtime.nativeWild(npc));
    }
}
