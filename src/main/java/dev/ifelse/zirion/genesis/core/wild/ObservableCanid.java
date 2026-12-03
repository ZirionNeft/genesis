package dev.ifelse.zirion.genesis.core.wild;

import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.core.wild.WildGenomeGenerator.Affinity;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/** Native source roles with an explicit founder policy for voluntary observation. */
public enum ObservableCanid {
    BLACK_WOLF(BlackWolfWildPolicy.ROLE, BlackWolfWildPolicy.FOUNDER),
    FOX("Fox", ContentId.parse("genesis:fox"));

    private static final byte[] FOX_AFFINITY = "fox-affinity-v1".getBytes(StandardCharsets.UTF_8);
    private final String role;
    private final ContentId founder;

    ObservableCanid(String role, ContentId founder) {
        this.role = role;
        this.founder = founder;
    }

    public String role() { return role; }
    public ContentId founder() { return founder; }

    public static Optional<ObservableCanid> forRole(String role) {
        for (var canid : values()) {
            if (canid.role.equals(role)) return Optional.of(canid);
        }
        return Optional.empty();
    }

    public WildDistributionPolicy distribution(CatalogBundle catalogs) {
        return switch (this) {
            case BLACK_WOLF -> BlackWolfWildPolicy.create(catalogs);
            case FOX -> BlackWolfWildPolicy.canidProfile(catalogs, founder, "fox_wild_distribution",
                    BlackWolfWildPolicy.pairs("ordinary dark", 100, 0, 0));
        };
    }

    public Affinity affinity(NpcIdentity npc) {
        return switch (this) {
            case BLACK_WOLF -> BlackWolfWildPolicy.affinity(npc);
            case FOX -> BlackWolfWildPolicy.affinity(npc, FOX_AFFINITY);
        };
    }
}
