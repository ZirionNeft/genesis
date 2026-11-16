package dev.ifelse.zirion.genesis.core.config;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.mutation.v2.MutationCatalog.Category;
import dev.ifelse.zirion.genesis.core.taming.TamingRules;

import java.util.List;
import java.util.Objects;

/** Pinned normative source. Mutation order and taming definitions are executable; other gameplay resolvers remain separate work. */
public record GameplayRules(RulesetVersion reference, String sha256, List<Category> mutationOrder, TamingRules taming, ImmutableBytes source) {
    public GameplayRules {
        Objects.requireNonNull(reference); Objects.requireNonNull(sha256); Objects.requireNonNull(source); Objects.requireNonNull(taming);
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
