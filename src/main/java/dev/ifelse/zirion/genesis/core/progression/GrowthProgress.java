package dev.ifelse.zirion.genesis.core.progression;

import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.progression.GrowthRules.Action;
import dev.ifelse.zirion.genesis.core.progression.GrowthRules.Needs;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static dev.ifelse.zirion.genesis.core.progression.GrowthRules.DECAY_INTERVAL;

/** Pure age and care transitions. The caller supplies authoritative elapsed time and commits the result. */
public final class GrowthProgress {
    public enum Stage { INFANT, JUVENILE, ADULT }

    /**
     * Growth work is measured in three times rate-adjusted nanoseconds, giving an exact decimal
     * representation even when the average of the three need scores has a repeating fraction.
     * Active time towards the next need decay is separate from age and survives stage changes.
     */
    public record State(Stage stage, BigDecimal work, Duration activeSinceDecay, Needs needs, int bond,
                        Set<Action> milestones, Map<Action, Instant> availableAt) {
        public State {
            Objects.requireNonNull(stage);
            Objects.requireNonNull(needs);
            if (work.signum() < 0 || (stage == Stage.ADULT && work.signum() != 0)) {
                throw new IllegalArgumentException("Invalid growth work");
            }
            if (activeSinceDecay.isNegative() || activeSinceDecay.compareTo(DECAY_INTERVAL) >= 0) {
                throw new IllegalArgumentException("Active time must be within one decay interval");
            }
            GrowthRules.checkPoints(bond);
            work = work.stripTrailingZeros();
            milestones = Set.copyOf(milestones);
            availableAt = Map.copyOf(availableAt);
        }

        private State withNeeds(Needs needs, Duration activeSinceDecay) {
            return new State(stage, work, activeSinceDecay, needs, bond, milestones, availableAt);
        }

        private State withWork(BigDecimal work) {
            return new State(stage, work, activeSinceDecay, needs, bond, milestones, availableAt);
        }

        private State nextStage() {
            var next = stage == Stage.INFANT ? Stage.JUVENILE : Stage.ADULT;
            return new State(next, BigDecimal.ZERO, activeSinceDecay, needs, bond, Set.of(), availableAt);
        }
    }

    public sealed interface CareResult permits Applied, CoolingDown {}
    public record Applied(State state, boolean firstOfStage) implements CareResult {}
    public record CoolingDown(Duration remaining) implements CareResult {}

    private static final BigDecimal THREE = BigDecimal.valueOf(3);
    private static final BigDecimal MILESTONE_BONUS = new BigDecimal("0.05");
    private final GrowthRules rules;
    private final ServerConfig.Growth policy;
    private final boolean milestonesAffectGrowth;
    private final BigDecimal infantWork;
    private final BigDecimal juvenileWork;
    private final Duration offlineLimit;

    public GrowthProgress(GrowthRules rules, ServerConfig.Growth policy, ServerConfig.Nursery nursery) {
        this.rules = Objects.requireNonNull(rules);
        this.policy = Objects.requireNonNull(policy);
        milestonesAffectGrowth = nursery.uniqueCareMilestones();
        infantWork = nanos(Duration.ofMinutes(policy.infantDurationMinutes())).multiply(THREE);
        juvenileWork = nanos(Duration.ofMinutes(policy.juvenileDurationMinutes())).multiply(THREE);
        offlineLimit = Duration.ofMinutes(policy.maxOfflineProgressMinutes());
    }

    public State start(Stage stage) {
        return new State(stage, BigDecimal.ZERO, Duration.ZERO, rules.initialNeeds(), 0, Set.of(), Map.of());
    }

    /** Fraction of the current stage for display. Adult is always 1; this rounding is never fed back into growth. */
    public BigDecimal fraction(State state) {
        if (state.stage() == Stage.ADULT) return BigDecimal.ONE;
        return state.work().divide(requiredWork(state.stage()), MathContext.DECIMAL128).min(BigDecimal.ONE);
    }

    /** At an exact boundary, growth at the previous needs is applied before the needs decay. */
    public State advanceActive(State state, Duration elapsed) {
        requireElapsed(elapsed);
        var untilDecay = DECAY_INTERVAL.minus(state.activeSinceDecay());
        while (elapsed.compareTo(untilDecay) >= 0) {
            var decayed = state.needs().afterDecay(rules.decay());
            if (decayed.equals(state.needs())) break;
            state = grow(state, untilDecay).withNeeds(decayed, Duration.ZERO);
            elapsed = elapsed.minus(untilDecay);
            untilDecay = DECAY_INTERVAL;
        }
        // Once the needs cannot decay any further, skip entire intervals but preserve the partial one.
        var phase = Duration.ofSeconds(elapsed.getSeconds() % DECAY_INTERVAL.toSeconds(), elapsed.getNano())
                .plus(state.activeSinceDecay());
        if (phase.compareTo(DECAY_INTERVAL) >= 0) phase = phase.minus(DECAY_INTERVAL);
        return grow(state, elapsed).withNeeds(state.needs(), phase);
    }

    /** Apply once when an absence closes. The cap is shared by all stages crossed during that absence. */
    public State advanceOffline(State state, Duration absence) {
        requireElapsed(absence);
        if (!policy.allowOfflineGrowth()) return state;
        return grow(state, absence.compareTo(offlineLimit) > 0 ? offlineLimit : absence);
    }

    /** Settle elapsed growth before applying care so restored needs and milestones only affect future time. */
    public CareResult care(State state, Action action, Instant now) {
        var care = rules.care().get(Objects.requireNonNull(action));
        Objects.requireNonNull(now);
        var deadline = state.availableAt().get(action);
        if (deadline != null && now.isBefore(deadline)) return new CoolingDown(Duration.between(now, deadline));

        var milestones = EnumSet.noneOf(Action.class);
        milestones.addAll(state.milestones());
        boolean first = milestones.add(action);
        var cooldowns = new EnumMap<Action, Instant>(Action.class);
        cooldowns.putAll(state.availableAt());
        cooldowns.put(action, now.plus(rules.cooldown()));
        int bond = first ? Math.min(100, state.bond() + care.bond()) : state.bond();
        return new Applied(new State(state.stage(), state.work(), state.activeSinceDecay(),
                state.needs().restore(action, care.restoration()), bond, milestones, cooldowns), first);
    }

    private State grow(State state, Duration elapsed) {
        if (!policy.enabled() || state.stage() == Stage.ADULT || elapsed.isZero()) return state;
        var time = nanos(elapsed);
        while (state.stage() != Stage.ADULT && time.signum() > 0) {
            var needed = requiredWork(state.stage()).subtract(state.work()).max(BigDecimal.ZERO);
            var rate = rate(state);
            var earned = rate.multiply(time);
            if (earned.compareTo(needed) < 0) return state.withWork(state.work().add(earned));
            // Stages change on the first whole nanosecond that earns the required work.
            time = time.subtract(needed.divide(rate, 0, RoundingMode.CEILING));
            state = state.nextStage();
        }
        return state;
    }

    private BigDecimal rate(State state) {
        int milestones = milestonesAffectGrowth ? state.milestones().size() : 0;
        var careBonus = MILESTONE_BONUS.multiply(BigDecimal.valueOf(milestones)).min(policy.maxGrowthSpeedBonus());
        var welfareTimesThree = policy.welfareSpeedFloor().multiply(THREE)
                .add(BigDecimal.valueOf(state.needs().total(), 3));
        return welfareTimesThree.multiply(BigDecimal.ONE.add(careBonus));
    }

    private BigDecimal requiredWork(Stage stage) {
        return stage == Stage.INFANT ? infantWork : juvenileWork;
    }

    private static BigDecimal nanos(Duration duration) {
        return BigDecimal.valueOf(duration.getSeconds()).movePointRight(9).add(BigDecimal.valueOf(duration.getNano()));
    }

    private static void requireElapsed(Duration elapsed) {
        if (elapsed.isNegative()) throw new IllegalArgumentException("Negative elapsed time");
    }
}
