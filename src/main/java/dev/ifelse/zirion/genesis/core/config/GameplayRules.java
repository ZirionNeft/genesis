package dev.ifelse.zirion.genesis.core.config;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.mutation.v2.MutationCatalog.Category;
import dev.ifelse.zirion.genesis.core.taming.TamingRules;

import java.util.List;
import java.util.Objects;
import java.time.Duration;

/** Pinned normative source and the rules currently used by the implementation. */
public record GameplayRules(RulesetVersion reference, String sha256, List<Category> mutationOrder, TamingRules taming,
                            Observation observation, GeneticScan geneticScan, ImmutableBytes source) {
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
        Objects.requireNonNull(observation); Objects.requireNonNull(geneticScan);
        mutationOrder = List.copyOf(mutationOrder);
        if (!mutationOrder.equals(List.of(Category.MAGICAL, Category.PHYSIOLOGICAL, Category.BEHAVIORAL, Category.COSMETIC))) {
            throw new IllegalArgumentException("Unsupported gameplay mutation order");
        }
        if (!sha256.equals(digest(source.copy()))) throw new IllegalArgumentException("Gameplay source digest differs");
    }

    public static String digest(byte[] source) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(source));
        } catch (java.security.NoSuchAlgorithmException exception) { throw new IllegalStateException(exception); }
    }
}
