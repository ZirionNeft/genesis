package dev.ifelse.zirion.genesis.core.progression;

import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage.ADULT;
import static dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage.INFANT;
import static dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage.JUVENILE;
import static dev.ifelse.zirion.genesis.core.progression.TrainingRules.Action.AUTHORIZED_DELIVERY;
import static org.junit.jupiter.api.Assertions.*;

class TrainingProgressTest {
    private static final CatalogBundle BUNDLE = new CatalogLoader().loadBundled(TrainingProgressTest.class.getClassLoader());
    private static final Instant START = Instant.parse("2026-12-12T10:00:00Z");
    private final TrainingRules rules = BUNDLE.gameplayRules().training();
    private final TrainingProgress training = new TrainingProgress(rules, BUNDLE.defaults().experience(), BUNDLE.defaults().progression());

    @Test void catalogMissionsGroundAdultCatchUpAndMentorsAreCappedAndNeverStacked() {
        assertEquals(8, rules.missions().size());
        assertEquals(535, rules.missions().keySet().stream().mapToLong(mission -> training.mission(ADULT, mission, List.of()).xp()).sum());
        var mission = ContentId.parse("genesis:field_recon");
        var mentors = List.of(new BigDecimal("0.07"), new BigDecimal("0.09"));
        assertEquals(new TrainingProgress.Award(92, 3), training.mission(JUVENILE, mission, mentors));
        assertEquals(93, training.mission(JUVENILE, mission, List.of(new BigDecimal("0.4"))).xp());
        assertEquals(85, training.mission(ADULT, mission, mentors).xp());
        assertThrows(IllegalStateException.class, () -> training.mission(INFANT, mission, mentors));
        assertThrows(IllegalArgumentException.class, () -> training.mission(ADULT, ContentId.parse("test:unknown"), List.of()));
    }

    @Test void noveltyFallsToZeroAndAnEventAtTheExactWindowBoundaryNoLongerCounts() {
        List<Instant> history = List.of();
        for (long expected : List.of(25L, 10L, 2L, 0L, 0L)) {
            var result = training.repeat(JUVENILE, AUTHORIZED_DELIVERY, history, START, List.of());
            assertEquals(expected, result.award().xp());
            history = result.history();
        }
        var threshold = START.plus(Duration.ofMinutes(20));
        assertEquals(0, training.repeat(JUVENILE, AUTHORIZED_DELIVERY, history, threshold.minusNanos(1), List.of()).award().xp());
        assertEquals(25, training.repeat(JUVENILE, AUTHORIZED_DELIVERY, history, threshold, List.of()).award().xp());
        assertThrows(IllegalArgumentException.class, () ->
                training.repeat(JUVENILE, AUTHORIZED_DELIVERY, List.of(START), START.minusNanos(1), List.of()));
    }

    @Test void veteranNeedsAllThreeThresholdsAndAdultAge() {
        long xp = ExperienceCurve.totalForLevel(25).longValueExact();
        var achievements = Set.of(ContentId.parse("test:route"), ContentId.parse("test:rescue"), ContentId.parse("test:delivery"));
        assertTrue(training.veteran(ADULT, xp, 75, achievements));
        assertFalse(training.veteran(JUVENILE, xp, 75, achievements));
        assertFalse(training.veteran(ADULT, xp - 1, 75, achievements));
        assertFalse(training.veteran(ADULT, xp, 74, achievements));
        assertFalse(training.veteran(ADULT, xp, 75, Set.of(ContentId.parse("test:route"))));
        assertEquals(new TrainingProgress.Award(0, 2), training.adventure(ADULT));
    }
}
