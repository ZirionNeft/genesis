package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord;
import java.util.*;

/** Private genetic snapshot; neither a public passport nor evidence of wild provenance/ownership. */
public record CandidateSnapshot(WildCandidateRecord candidate, Map<RulesetVersion, ImmutableBytes> extensions) {
    public CandidateSnapshot { Objects.requireNonNull(candidate); extensions = checkedExtensions(extensions); }
    static Map<RulesetVersion, ImmutableBytes> checkedExtensions(Map<RulesetVersion, ImmutableBytes> values) {
        var copy = Map.copyOf(values);
        if (copy.keySet().stream().map(RulesetVersion::id).distinct().count() != copy.size()) throw new IllegalArgumentException("Duplicate extension ID");
        return copy;
    }
}
