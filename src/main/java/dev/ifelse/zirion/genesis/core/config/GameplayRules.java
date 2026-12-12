package dev.ifelse.zirion.genesis.core.config;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.mutation.v2.MutationCatalog.Category;
import dev.ifelse.zirion.genesis.core.progression.GrowthRules;
import dev.ifelse.zirion.genesis.core.progression.TrainingRules;
import dev.ifelse.zirion.genesis.core.taming.TamingRules;

import java.util.List;
import java.util.Objects;
import java.time.Duration;

/** Pinned normative source and the rules currently used by the implementation. */
public record GameplayRules(RulesetVersion reference, String sha256, List<Category> mutationOrder, TamingRules taming,
                            Observation observation, GeneticScan geneticScan, Breeding breeding, GrowthRules growth,
                            TrainingRules training, ImmutableBytes source) {
    public record GentlePlay(int initialComfort, int comfort, int bond, Duration cooldown) {
        public GentlePlay {
            if (initialComfort < 0 || initialComfort > 100 || comfort <= 0 || comfort > 100 || bond < 0 || bond > 100
                    || cooldown.isZero() || cooldown.isNegative()) throw new IllegalArgumentException("Invalid gentle play rules");
        }
    }

    public record Breeding(int minimumWelfare, int parentDistance, int shelter, int foodAndWater, int restingPlace,
                           int safeSpace, int correct, int safe, int wrong) {
        public Breeding {
            if (minimumWelfare < 0 || minimumWelfare > 100 || parentDistance <= 0
                    || shelter <= 0 || foodAndWater <= 0 || restingPlace <= 0 || safeSpace <= 0
                    || (long) shelter + foodAndWater + restingPlace + safeSpace != 100
                    || wrong < 0 || safe <= wrong || correct <= safe || correct > 100)
                throw new IllegalArgumentException("Invalid breeding gameplay rules");
        }
    }
    public record Observation(Duration duration, int rangeBlocks) {
        public Observation {
            if (duration.isNegative() || duration.isZero() || rangeBlocks <= 0)
                throw new IllegalArgumentException("Invalid observation rules");
        }
    }

    public record GeneticScan(Duration duration, Duration cooldown, int pairsPerScan, int maxScans) {
        public GeneticScan {
            if (duration.isNegative() || duration.isZero() || cooldown.isNegative() || cooldown.isZero()
                    || pairsPerScan <= 0 || maxScans <= 0) throw new IllegalArgumentException("Invalid genetic scan rules");
        }
    }

    public GameplayRules {
        Objects.requireNonNull(reference); Objects.requireNonNull(sha256); Objects.requireNonNull(source); Objects.requireNonNull(taming);
        Objects.requireNonNull(observation); Objects.requireNonNull(geneticScan); Objects.requireNonNull(breeding);
        Objects.requireNonNull(growth); Objects.requireNonNull(training);
        mutationOrder = List.copyOf(mutationOrder);
        if (!mutationOrder.equals(List.of(Category.MAGICAL, Category.PHYSIOLOGICAL, Category.BEHAVIORAL, Category.COSMETIC))) {
            throw new IllegalArgumentException("Unsupported gameplay mutation order");
        }
        if (!sha256.equals(digest(source.copy()))) throw new IllegalArgumentException("Gameplay source digest differs");
    }

    /** Compatibility view for the in-game, incrementally credited gentle play action. */
    public GentlePlay gentlePlay() {
        var care = growth.care().get(GrowthRules.Action.GENTLE_PLAY);
        return new GentlePlay(growth.initialNeeds().comfort(), care.restoration(), care.bond(), growth.cooldown());
    }

    public static String digest(byte[] source) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(source));
        } catch (java.security.NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }
}
