package dev.ifelse.zirion.genesis.core.breeding.v2;

import dev.ifelse.zirion.genesis.core.config.GameplayRules;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

/** The three server-scored rounds of GDD §16. Scoring uses the frozen puzzle throughout. */
public final class Harmony {
    public enum Habitat { SHELTER, FOOD_AND_WATER, RESTING_PLACE, SAFE_SPACE, UNRELATED }
    public enum Interaction { GIVE_SPACE, SPEAK_SOFTLY, INVITE_PLAY, WATCH, FORCE_CONTACT }
    public enum Symbol { PAW, LEAF, MOON }

    public record Environment(boolean shelter, boolean foodAndWater, boolean restingPlace, boolean safeSpace) {
        public int score(GameplayRules.Breeding rules) {
            return (shelter ? rules.shelter() : 0) + (foodAndWater ? rules.foodAndWater() : 0)
                    + (restingPlace ? rules.restingPlace() : 0) + (safeSpace ? rules.safeSpace() : 0);
        }

        boolean satisfied(Habitat habitat) {
            return switch (habitat) {
                case SHELTER -> shelter;
                case FOOD_AND_WATER -> foodAndWater;
                case RESTING_PLACE -> restingPlace;
                case SAFE_SPACE -> safeSpace;
                case UNRELATED -> throw new IllegalArgumentException("Unrelated habitat answer");
            };
        }
    }

    public record Puzzle(Environment environment, ContentId firstSignal, ContentId secondSignal,
                         Interaction calmResponse, List<Symbol> rhythm) {
        public Puzzle {
            Objects.requireNonNull(environment);
            Objects.requireNonNull(firstSignal);
            Objects.requireNonNull(secondSignal);
            Objects.requireNonNull(calmResponse);
            if (calmResponse == Interaction.WATCH || calmResponse == Interaction.FORCE_CONTACT)
                throw new IllegalArgumentException("Expected an interaction suited to the displayed signals");
            rhythm = sequence(rhythm);
        }

        public RoundView view(GameplayRules.Breeding rules, int round) {
            return switch (round) {
                case 1 -> new HabitatView(environment, environment.score(rules));
                case 2 -> new SignalView(firstSignal, secondSignal);
                case 3 -> new RhythmView(rhythm);
                default -> throw new IllegalArgumentException("Unknown Harmony round");
            };
        }
    }

    public sealed interface RoundView permits HabitatView, SignalView, RhythmView {}
    public record HabitatView(Environment environment, int environmentScore) implements RoundView {}
    public record SignalView(ContentId first, ContentId second) implements RoundView {}
    public record RhythmView(List<Symbol> rhythm) implements RoundView {
        public RhythmView { rhythm = sequence(rhythm); }
    }

    public sealed interface Answer permits HabitatAnswer, SignalAnswer, RhythmAnswer {}
    public record HabitatAnswer(Habitat choice) implements Answer {
        public HabitatAnswer { Objects.requireNonNull(choice); }
    }
    public record SignalAnswer(Interaction choice) implements Answer {
        public SignalAnswer { Objects.requireNonNull(choice); }
    }
    public record RhythmAnswer(List<Symbol> choice) implements Answer {
        public RhythmAnswer { choice = sequence(choice); }
    }

    private Harmony() {}

    private static List<Symbol> sequence(List<Symbol> values) {
        var frozen = List.copyOf(values);
        if (frozen.size() != 3) throw new IllegalArgumentException("Expected three rhythm symbols");
        return frozen;
    }

    public static int roundScore(GameplayRules.Breeding rules, Puzzle puzzle, int round, Answer answer) {
        return switch (answer) {
            case HabitatAnswer a when round == 1 -> a.choice() == Habitat.UNRELATED ? rules.wrong()
                    : puzzle.environment().satisfied(a.choice()) ? rules.safe() : rules.correct();
            case SignalAnswer a when round == 2 -> a.choice() == puzzle.calmResponse() ? rules.correct()
                    : a.choice() == Interaction.WATCH ? rules.safe() : rules.wrong();
            case RhythmAnswer a when round == 3 -> {
                int matching = 0;
                for (int i = 0; i < 3; i++) {
                    if (a.choice().get(i) == puzzle.rhythm().get(i)) matching++;
                }
                yield matching == 3 ? rules.correct() : matching == 2 ? rules.safe() : rules.wrong();
            }
            default -> throw new IllegalArgumentException("Answer does not belong to the current round");
        };
    }

    public static int total(List<Integer> rounds) {
        if (rounds.size() != 3) throw new IllegalArgumentException("Three Harmony rounds required");
        return BigDecimal.valueOf(rounds.stream().mapToInt(Integer::intValue).sum())
                .divide(BigDecimal.valueOf(3), 0, RoundingMode.HALF_UP).intValueExact();
    }

    public record Quote(BigDecimal probability, Duration cooldown) {}

    public static Quote quote(ServerConfig.Breeding config, boolean sameForm, int environment, int score, boolean manual) {
        if (environment < 0 || environment > 100 || score < 0 || score > 100)
            throw new IllegalArgumentException("Breeding scores must be in [0,100]");
        BigDecimal multiplier = new BigDecimal("0.8")
                .add(new BigDecimal("0.003").multiply(BigDecimal.valueOf(environment)))
                .max(config.environmentMinMultiplier())
                .min(config.environmentMaxMultiplier());
        BigDecimal base = sameForm ? config.baseSameFormSuccess() : config.baseSameFamilySuccess();
        BigDecimal chance = base.multiply(multiplier)
                .multiply(BigDecimal.ONE.add(new BigDecimal("0.0015").multiply(BigDecimal.valueOf(score))))
                .min(config.maxSuccessProbability());
        BigDecimal minutes = BigDecimal.valueOf(config.baseCooldownMinutes());
        if (manual && score >= config.manualScoreBonusThreshold())
            minutes = minutes.multiply(BigDecimal.ONE.subtract(config.manualCooldownReduction()));
        long millis = minutes.max(BigDecimal.valueOf(config.minCooldownMinutes())).multiply(BigDecimal.valueOf(60_000))
                .setScale(0, RoundingMode.CEILING).longValueExact();
        return new Quote(chance, Duration.ofMillis(millis));
    }
}
