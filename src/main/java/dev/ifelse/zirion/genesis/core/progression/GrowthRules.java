package dev.ifelse.zirion.genesis.core.progression;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;

/** Typed needs and care definitions from Gameplay Rules §19. */
public record GrowthRules(Needs initialNeeds, Needs decay, Map<Action, Care> care, Duration cooldown) {
    public static final Duration DECAY_INTERVAL = Duration.ofMinutes(10);

    public enum Need { SATIETY, COMFORT, REST }

    public enum Action {
        FEED("feed", Need.SATIETY),
        CLEAN_AND_COMFORT("clean_and_comfort", Need.COMFORT),
        SETTLE_TO_REST("settle_to_rest", Need.REST),
        GENTLE_PLAY("gentle_play", Need.COMFORT),
        OBSERVE_REACTION("observe_reaction", null);

        private final String id;
        private final Need need;

        Action(String id, Need need) {
            this.id = id;
            this.need = need;
        }

        public String id() { return id; }
        public Need need() { return need; }
    }

    public record Care(int restoration, int bond) {
        public Care {
            checkPoints(restoration);
            checkPoints(bond);
        }
    }

    public record Needs(int satiety, int comfort, int rest) {
        public Needs {
            checkPoints(satiety);
            checkPoints(comfort);
            checkPoints(rest);
        }

        public int total() { return satiety + comfort + rest; }

        Needs afterDecay(Needs decay) {
            return new Needs(Math.max(0, satiety - decay.satiety), Math.max(0, comfort - decay.comfort),
                    Math.max(0, rest - decay.rest));
        }

        Needs restore(Action action, int points) {
            if (action.need() == null) return this;
            return switch (action.need()) {
                case SATIETY -> new Needs(Math.min(100, satiety + points), comfort, rest);
                case COMFORT -> new Needs(satiety, Math.min(100, comfort + points), rest);
                case REST -> new Needs(satiety, comfort, Math.min(100, rest + points));
            };
        }
    }

    public GrowthRules {
        Objects.requireNonNull(initialNeeds);
        Objects.requireNonNull(decay);
        Objects.requireNonNull(cooldown);
        care = Map.copyOf(care);
        if (care.size() != Action.values().length || cooldown.isZero() || cooldown.isNegative()) {
            throw new IllegalArgumentException("Expected all five care actions and a positive cooldown");
        }
        for (var action : Action.values()) {
            if ((care.get(action).restoration() == 0) != (action.need() == null)) {
                throw new IllegalArgumentException("Care action has incompatible restoration: " + action.id());
            }
        }
    }

    static void checkPoints(int points) {
        if (points < 0 || points > 100) throw new IllegalArgumentException("Points must be in [0,100]");
    }
}
