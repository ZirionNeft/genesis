package dev.ifelse.zirion.genesis.core.wild;

import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.core.wild.WildGenomeGenerator.Affinity;

import java.nio.charset.StandardCharsets;
import java.util.List;

/** Native source roles with an explicit founder policy for voluntary observation. */
public record ObservableCanid(String role, ContentId founder, String cardKey, String traitsKey, String texture,
                             ContentId distributionId, List<Integer> pigmentPercent, String affinityDomain) {
    public ObservableCanid {
        pigmentPercent = List.copyOf(pigmentPercent);
    }

    public WildDistributionPolicy distribution(CatalogBundle catalogs) {
        var pigment = CanidWildPolicy.pairs("ordinary dark", pigmentPercent.get(0), pigmentPercent.get(1), pigmentPercent.get(2));
        return CanidWildPolicy.create(catalogs, founder, distributionId, pigment);
    }

    public Affinity affinity(NpcIdentity npc) {
        return CanidWildPolicy.affinity(npc, affinityDomain.getBytes(StandardCharsets.UTF_8));
    }
}
