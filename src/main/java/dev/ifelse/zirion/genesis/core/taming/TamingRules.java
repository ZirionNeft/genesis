package dev.ifelse.zirion.genesis.core.taming;

import dev.ifelse.zirion.genesis.core.genetics.ContentId;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;

/** Immutable executable subset of Gameplay Rules; balance values are decoded from the pinned source. */
public record TamingRules(Map<ActionId, Action> actions, Map<ContentId, List<Cue>> decks,
                          List<BigDecimal> repetitionFactors, BigDecimal observationRange,
                          BigDecimal contactRange, BigDecimal touchRange, int waryFear, int calmTrust,
                          int touchTrust, int touchFear, int minDifferentActions, int retryCooldownSeconds) {
    public enum Cue { HUNGRY, CURIOUS, PLAYFUL, CALM, WARY, FRIGHTENED }
    public enum ActionId {
        OFFER_FOOD, PLAY_INVITE, SOFT_VOICE, GENTLE_APPROACH, GIVE_SPACE, GENTLE_TOUCH;
        public String id() { return name().toLowerCase(java.util.Locale.ROOT); }
    }
    public enum Band { SUCCESS, SAFE, MISMATCH }
    public record Delta(int trust, int fear) {
        public Delta {
            if (Math.abs((long) trust) > 100 || Math.abs((long) fear) > 100) throw new IllegalArgumentException("Invalid taming delta");
        }
    }
    public record Action(Set<Cue> successCues, Set<Cue> safeCues, Delta success, Delta safe, Delta mismatch) {
        public Action {
            successCues = Set.copyOf(successCues); safeCues = Set.copyOf(safeCues);
            if (!java.util.Collections.disjoint(successCues, safeCues)) throw new IllegalArgumentException("Overlapping cue bands");
            Objects.requireNonNull(success); Objects.requireNonNull(safe); Objects.requireNonNull(mismatch);
        }
        public Delta delta(Band band) { return switch (band) { case SUCCESS -> success; case SAFE -> safe; case MISMATCH -> mismatch; }; }
    }
    public TamingRules {
        actions = Map.copyOf(actions);
        if (!actions.keySet().equals(Set.of(ActionId.values()))) throw new IllegalArgumentException("Incomplete taming actions");
        var copied = new TreeMap<ContentId, List<Cue>>();
        decks.forEach((family, deck) -> {
            if (deck.isEmpty()) throw new IllegalArgumentException("Empty cue deck");
            copied.put(family, List.copyOf(deck));
        });
        decks = Map.copyOf(copied); repetitionFactors = List.copyOf(repetitionFactors);
        if (repetitionFactors.isEmpty() || repetitionFactors.stream().anyMatch(n -> n.signum() < 0 || n.compareTo(BigDecimal.ONE) > 0)) {
            throw new IllegalArgumentException("Invalid repetition factors");
        }
        if (observationRange.signum() <= 0 || contactRange.signum() <= 0 || touchRange.signum() <= 0
                || contactRange.compareTo(observationRange) > 0 || touchRange.compareTo(contactRange) > 0
                || waryFear < 0 || waryFear > 100 || calmTrust < 0 || calmTrust > 100
                || touchTrust < 0 || touchTrust > 100 || touchFear < 0 || touchFear > 100
                || minDifferentActions < 1 || minDifferentActions > actions.size() || retryCooldownSeconds < 0) {
            throw new IllegalArgumentException("Invalid taming thresholds");
        }
    }
}
