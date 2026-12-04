package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CanidTamingDifficultyTest {
    @Test void limitsAreSpeciesSpecificAndAllOtherSettingsRemainUnchanged() {
        var base = new CatalogLoader().loadBundled(getClass().getClassLoader()).defaults().taming();
        var fox = CanidTamingDifficulty.policy(base, ContentId.parse("genesis:fox"));
        var wolf = CanidTamingDifficulty.policy(base, ContentId.parse("genesis:wolf"));
        assertEquals(8, fox.maxContactRounds());
        assertEquals(6, wolf.maxContactRounds());
        assertEquals(base.initialTrust(), fox.initialTrust());
        assertEquals(base.failureFearThreshold(), fox.failureFearThreshold());
        assertEquals(base.retainedTrustOnInterrupt(), wolf.retainedTrustOnInterrupt());
        assertEquals(base.minigameEnabled(), wolf.minigameEnabled());
        assertThrows(IllegalArgumentException.class, () -> CanidTamingDifficulty.policy(base, ContentId.parse("genesis:unknown")));
    }
}
