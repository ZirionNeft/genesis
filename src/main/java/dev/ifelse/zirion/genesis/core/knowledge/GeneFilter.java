package dev.ifelse.zirion.genesis.core.knowledge;

import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeService.AnalysisView;

import java.util.Map;
import java.util.Optional;

/** Filters an authorized projection. A missing pair cannot be classified as a mismatch. */
public record GeneFilter(ContentId gene, Optional<ContentId> allele) {
    public enum Match { MATCH, MISMATCH, UNKNOWN }

    public static GeneFilter parse(String input) {
        int separator = input.indexOf('=');
        return separator < 0 ? new GeneFilter(ContentId.parse(input), Optional.empty())
                : new GeneFilter(ContentId.parse(input.substring(0, separator)),
                        Optional.of(ContentId.parse(input.substring(separator + 1))));
    }

    public AnalysisView apply(AnalysisView view) {
        return new AnalysisView(view.subject(), match(view) == Match.MATCH
                ? Map.of(gene, view.knownGenes().get(gene)) : Map.of(), view.complete());
    }

    public Match match(AnalysisView view) {
        var pair = view.knownGenes().get(gene);
        if (pair == null) return Match.UNKNOWN;
        return allele.map(value -> value.equals(pair.first()) || value.equals(pair.second())).orElse(true)
                ? Match.MATCH : Match.MISMATCH;
    }
}
