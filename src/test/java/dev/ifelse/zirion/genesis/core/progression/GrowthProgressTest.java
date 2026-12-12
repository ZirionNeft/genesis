package dev.ifelse.zirion.genesis.core.progression;

import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.core.config.GameplayRules;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Applied;
import dev.ifelse.zirion.genesis.core.progression.GrowthProgress.CoolingDown;
import dev.ifelse.zirion.genesis.core.progression.GrowthRules.Action;
import dev.ifelse.zirion.genesis.core.progression.GrowthRules.Needs;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;

import static dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage.ADULT;
import static dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage.INFANT;
import static dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage.JUVENILE;
import static dev.ifelse.zirion.genesis.core.progression.GrowthRules.Action.CLEAN_AND_COMFORT;
import static dev.ifelse.zirion.genesis.core.progression.GrowthRules.Action.FEED;
import static dev.ifelse.zirion.genesis.core.progression.GrowthRules.Action.GENTLE_PLAY;
import static dev.ifelse.zirion.genesis.core.progression.GrowthRules.Action.OBSERVE_REACTION;
import static dev.ifelse.zirion.genesis.core.progression.GrowthRules.Action.SETTLE_TO_REST;
import static org.junit.jupiter.api.Assertions.*;

class GrowthProgressTest {
    private static final Instant NOW = Instant.parse("2026-12-12T10:00:00Z");
    private static final Duration TEN_MINUTES = Duration.ofMinutes(10);
    private static final long INFANT_AT_70_NANOS = 927_835_051_547L;
    private static final CatalogBundle BUNDLE = new CatalogLoader().loadBundled(GrowthProgressTest.class.getClassLoader());

    private final GrowthRules rules = BUNDLE.gameplayRules().growth();
    private final ServerConfig defaults = BUNDLE.defaults();
    private final GrowthProgress growth = new GrowthProgress(rules, defaults.growth(), defaults.nursery());

    @Test void typedRulesMatchThePublishedCareAndDecayTable() {
        assertEquals(new Needs(70, 70, 70), rules.initialNeeds());
        assertEquals(new Needs(8, 6, 5), rules.decay());
        assertEquals(Map.of(FEED, new GrowthRules.Care(25, 2), CLEAN_AND_COMFORT, new GrowthRules.Care(22, 2),
                SETTLE_TO_REST, new GrowthRules.Care(25, 2), GENTLE_PLAY, new GrowthRules.Care(10, 3),
                OBSERVE_REACTION, new GrowthRules.Care(0, 1)), rules.care());
        assertEquals(new GameplayRules.GentlePlay(70, 10, 3, Duration.ofMinutes(3)), BUNDLE.gameplayRules().gentlePlay());
    }

    @Test void needDecayIsDiscreteAndGrowthUsesTheNeedsBeforeTheBoundary() {
        var start = growth.start(JUVENILE);
        var before = growth.advanceActive(start, TEN_MINUTES.minusNanos(1));
        assertEquals(rules.initialNeeds(), before.needs());
        var boundary = growth.advanceActive(before, Duration.ofNanos(1));
        assertEquals(new Needs(62, 64, 65), boundary.needs());
        assertEquals(Duration.ZERO, boundary.activeSinceDecay());
        assertDecimal("1746000000000", boundary.work());

        var elapsed = Duration.ofMinutes(20).plusNanos(123);
        var combined = growth.advanceActive(start, elapsed);
        assertEquals(combined, growth.advanceActive(boundary, TEN_MINUTES.plusNanos(123)));
        assertEquals(new Needs(54, 58, 60), combined.needs());
        assertEquals(Duration.ofNanos(123), combined.activeSinceDecay());
        assertDecimal("3480600000353.256", combined.work());
    }

    @Test void careChangesOnlyFutureGrowthAndEachKindHasAnIndependentCooldown() {
        var aged = growth.advanceActive(growth.start(INFANT), Duration.ofMinutes(1));
        var fed = apply(growth, aged, FEED, NOW);
        assertTrue(fed.firstOfStage());
        assertEquals(aged.work(), fed.state().work());
        assertEquals(new Needs(95, 70, 70), fed.state().needs());
        assertEquals(2, fed.state().bond());
        var next = growth.advanceActive(fed.state(), Duration.ofNanos(1));
        assertDecimal("3.08175", next.work().subtract(fed.state().work()));

        var cleaned = apply(growth, fed.state(), CLEAN_AND_COMFORT, NOW);
        var checked = apply(growth, cleaned.state(), OBSERVE_REACTION, NOW);
        assertEquals(new Needs(95, 92, 70), checked.state().needs());
        assertEquals(5, checked.state().bond());
        assertEquals(Set.of(FEED, CLEAN_AND_COMFORT, OBSERVE_REACTION), checked.state().milestones());

        var readyAt = NOW.plus(rules.cooldown());
        assertEquals(new CoolingDown(Duration.ofNanos(1)), growth.care(checked.state(), FEED, readyAt.minusNanos(1)));
        var repeat = apply(growth, checked.state(), FEED, readyAt);
        assertFalse(repeat.firstOfStage());
        assertEquals(5, repeat.state().bond());
        assertEquals(100, repeat.state().needs().satiety());
        assertEquals(checked.state().milestones(), repeat.state().milestones());
    }

    @Test void stageTransitionsKeepBondNeedsAndCooldownButAllowNewMilestones() {
        var juvenile = growth.advanceOffline(growth.start(INFANT), Duration.ofNanos(INFANT_AT_70_NANOS));
        var infant = growth.advanceOffline(growth.start(INFANT), Duration.ofNanos(INFANT_AT_70_NANOS - 1));
        assertEquals(INFANT, infant.stage());
        assertEquals(juvenile, growth.advanceOffline(infant, Duration.ofNanos(1)));
        assertEquals(JUVENILE, juvenile.stage());
        assertEquals(BigDecimal.ZERO, juvenile.work());

        var nearBoundary = new GrowthProgress.State(INFANT, infant.work(), Duration.ofMinutes(2),
                infant.needs(), 99, Set.of(), Map.of());
        var observed = apply(growth, nearBoundary, OBSERVE_REACTION, NOW).state();
        var adult = growth.advanceOffline(observed, Duration.ofHours(2));
        assertEquals(ADULT, adult.stage());
        assertEquals(BigDecimal.ONE, growth.fraction(adult));
        assertEquals(100, adult.bond());
        assertEquals(nearBoundary.needs(), adult.needs());
        assertEquals(nearBoundary.activeSinceDecay(), adult.activeSinceDecay());
        assertTrue(adult.milestones().isEmpty());
        assertEquals(new CoolingDown(rules.cooldown()), growth.care(adult, OBSERVE_REACTION, NOW));
        var firstAsAdult = apply(growth, adult, OBSERVE_REACTION, NOW.plus(rules.cooldown()));
        assertTrue(firstAsAdult.firstOfStage());
        assertEquals(100, firstAsAdult.state().bond());
    }

    @Test void aSimultaneousStageAndDecayBoundaryOrdersBothChangesBeforeTheNextNanosecond() {
        var seed = new GrowthProgress.State(INFANT, new BigDecimal("2699999999997.09"), TEN_MINUTES.minusNanos(1),
                rules.initialNeeds(), 0, Set.of(), Map.of());
        var boundary = growth.advanceActive(seed, Duration.ofNanos(1));
        assertEquals(JUVENILE, boundary.stage());
        assertEquals(BigDecimal.ZERO, boundary.work());
        assertEquals(Duration.ZERO, boundary.activeSinceDecay());
        assertEquals(new Needs(62, 64, 65), boundary.needs());
        var after = growth.advanceActive(seed, Duration.ofNanos(2));
        assertEquals(after, growth.advanceActive(boundary, Duration.ofNanos(1)));
        assertDecimal("2.891", after.work());
    }

    @Test void offlineBudgetIsSharedByTheStagesAndLeavesTheActiveClockAlone() {
        var capped = engine(true, true, 20, "0.25", "0.90", true);
        var start = capped.advanceActive(capped.start(INFANT), Duration.ofSeconds(1));
        var after = capped.advanceOffline(start, Duration.ofDays(30));
        assertEquals(capped.advanceOffline(start, Duration.ofMinutes(20)), after);
        assertEquals(JUVENILE, after.stage());
        assertDecimal("794909999998.23", after.work());
        assertEquals(start.activeSinceDecay(), after.activeSinceDecay());
        assertEquals(start.needs(), after.needs());
        var onlineOnly = engine(true, false, 240, "0.25", "0.90", true);
        assertEquals(start, onlineOnly.advanceOffline(start, Duration.ofDays(30)));
        var noGrowth = engine(false, true, 240, "0.25", "0.90", true);
        assertEquals(start, noGrowth.advanceOffline(start, Duration.ofDays(30)));
        var active = noGrowth.advanceActive(start, TEN_MINUTES);
        assertEquals(start.work(), active.work());
        assertEquals(new Needs(62, 64, 65), active.needs());
    }

    @Test void needDecayCanCatchUpWithoutLoopingOverAnUnlimitedDuration() {
        var start = growth.start(INFANT);
        var duration = Duration.ofSeconds(Long.MAX_VALUE, 999_999_999);
        var end = growth.advanceActive(start, duration);
        assertEquals(ADULT, end.stage());
        assertEquals(new Needs(0, 0, 0), end.needs());
        assertEquals(Duration.ofSeconds(Long.MAX_VALUE % TEN_MINUTES.toSeconds(), 999_999_999), end.activeSinceDecay());
        assertThrows(IllegalArgumentException.class, () -> growth.advanceActive(start, Duration.ofNanos(-1)));
        assertThrows(IllegalArgumentException.class, () -> growth.advanceOffline(start, Duration.ofNanos(-1)));
    }

    @Test void operatorWelfareFloorAndCareBonusCapAffectRatesWithoutRemovingCareRewards() {
        var capped = engine(true, true, 240, "0.12", "0.82", true);
        var unboosted = engine(true, true, 240, "0.12", "0.82", false);
        var state = capped.start(INFANT);
        for (var action : Action.values()) state = apply(capped, state, action, NOW).state();
        assertEquals(10, state.bond());
        assertEquals(5, state.milestones().size());
        assertEquals(new Needs(95, 100, 95), state.needs());
        assertDecimal("3.08", capped.advanceOffline(state, Duration.ofNanos(1)).work());
        assertDecimal("2.75", unboosted.advanceOffline(state, Duration.ofNanos(1)).work());
    }

    private GrowthProgress engine(boolean enabled, boolean offline, int cap, String maxBonus, String floor, boolean milestones) {
        var policy = defaults.growth();
        return new GrowthProgress(rules, new ServerConfig.Growth(enabled, policy.infantDurationMinutes(),
                policy.juvenileDurationMinutes(), new BigDecimal(maxBonus), new BigDecimal(floor), offline, cap,
                policy.offlineStages(), policy.allowNeglectDeath()),
                new ServerConfig.Nursery(defaults.nursery().careMinigameEnabled(), milestones, defaults.nursery().allowAutomaticCare()));
    }

    private static Applied apply(GrowthProgress growth, GrowthProgress.State state, Action action, Instant now) {
        return assertInstanceOf(Applied.class, growth.care(state, action, now));
    }

    private static void assertDecimal(String expected, BigDecimal actual) {
        assertEquals(0, new BigDecimal(expected).compareTo(actual), () -> "Expected " + expected + ", got " + actual.toPlainString());
    }
}
