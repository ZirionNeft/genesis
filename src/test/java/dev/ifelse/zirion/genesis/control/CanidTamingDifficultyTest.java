package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CanidTamingDifficultyTest {
    @Test void limitsAreSpeciesSpecificAndAllOtherSettingsRemainUnchanged() {
        var base = new CatalogLoader().loadBundled(getClass().getClassLoader()).defaults().taming();
        var catalog = NpcTamingCatalog.bundled();
        var foxBinding = catalog.forSource("Fox");
        var fox = base.withContactRounds(foxBinding.wildRounds());
        var wolf = base.withContactRounds(catalog.forSource("Wolf_Black").wildRounds());
        assertEquals(8, fox.maxContactRounds());
        assertEquals(6, wolf.maxContactRounds());
        assertEquals(6, catalog.forSource("Wolf_White").wildRounds());
        assertEquals(6, foxBinding.releasedRounds());
        assertEquals(base.initialTrust(), fox.initialTrust());
        assertEquals(base.failureFearThreshold(), fox.failureFearThreshold());
        assertEquals(base.retainedTrustOnInterrupt(), wolf.retainedTrustOnInterrupt());
        assertEquals(base.minigameEnabled(), wolf.minigameEnabled());
        assertThrows(IllegalArgumentException.class, () -> base.withContactRounds(0));
    }
}
