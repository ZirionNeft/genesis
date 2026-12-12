package dev.ifelse.zirion.genesis.core.progression;

import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** Calculation of XP, bond and veteran status from results already verified by the server. */
public final class TrainingProgress {
    private static final BigDecimal MAX_XP = BigDecimal.valueOf(Long.MAX_VALUE);
    private final TrainingRules rules;
    private final ServerConfig.Experience experience;
    private final ServerConfig.Progression progression;
    private final Duration repeatWindow;

    public record Award(long xp, int bond) {}
    public record Repeat(Award award, List<Instant> history) {
        public Repeat { history = List.copyOf(history); }
    }

    public TrainingProgress(TrainingRules rules, ServerConfig.Experience experience, ServerConfig.Progression progression) {
        this.rules = Objects.requireNonNull(rules);
        this.experience = Objects.requireNonNull(experience);
        this.progression = Objects.requireNonNull(progression);
        repeatWindow = Duration.ofMinutes(experience.repetitiveActionWindowMinutes());
    }

    public Award mission(Stage age, ContentId mission, Collection<BigDecimal> mentorBonuses) {
        requireTraining(age);
        var base = rules.missions().get(mission);
        if (base == null) throw new IllegalArgumentException("Unknown training mission");
        return new Award(xp(age, base, BigDecimal.ONE, mentorBonuses), rules.missionBond());
    }

    /** History is scoped to the same action and verified source, ordered from oldest to newest. */
    public Repeat repeat(Stage age, TrainingRules.Action action, List<Instant> history, Instant now,
                         Collection<BigDecimal> mentorBonuses) {
        requireTraining(age);
        var recent = new ArrayList<Instant>();
        Instant previous = Instant.MIN;
        for (var entry : history) {
            if (entry.isBefore(previous) || entry.isAfter(now)) throw new IllegalArgumentException("Unordered training time");
            if (Duration.between(entry, now).compareTo(repeatWindow) < 0) recent.add(entry);
            previous = entry;
        }
        int maxPrior = experience.noveltyMultipliers().size() - 1;
        var factor = experience.noveltyMultipliers().get(Math.min(recent.size(), maxPrior));
        long earned = xp(age, rules.actions().get(Objects.requireNonNull(action)), factor, mentorBonuses);
        recent.add(now);
        int start = Math.max(0, recent.size() - maxPrior);
        return new Repeat(new Award(earned, 0), recent.subList(start, recent.size()));
    }

    public Award adventure(Stage age) {
        requireTraining(age);
        return new Award(0, rules.adventureBond());
    }

    public int level(long xp) {
        return ExperienceCurve.levelFor(xp, experience.maxLevel());
    }

    public boolean veteran(Stage age, long xp, int bond, Set<ContentId> distinctAchievements) {
        GrowthRules.checkPoints(bond);
        return progression.veteranEnabled() && age == Stage.ADULT && level(xp) >= progression.veteranMinLevel()
                && bond >= progression.veteranMinBond() && distinctAchievements.size() >= rules.veteranAchievements();
    }

    private long xp(Stage age, int base, BigDecimal novelty, Collection<BigDecimal> mentorBonuses) {
        BigDecimal bonus = BigDecimal.ZERO;
        for (var mentor : mentorBonuses) {
            if (mentor.signum() < 0) throw new IllegalArgumentException("Negative mentor bonus");
            bonus = bonus.max(mentor);
        }
        if (age != Stage.JUVENILE) bonus = BigDecimal.ZERO;
        bonus = bonus.min(progression.mentorXpBonusMax());
        return BigDecimal.valueOf(base).multiply(experience.xpMultiplier()).multiply(novelty)
                .multiply(BigDecimal.ONE.add(bonus)).min(MAX_XP).setScale(0, RoundingMode.FLOOR).longValueExact();
    }

    private void requireTraining(Stage age) {
        Objects.requireNonNull(age);
        if (!experience.enabled() || age == Stage.INFANT) throw new IllegalStateException("Training unavailable");
    }
}
