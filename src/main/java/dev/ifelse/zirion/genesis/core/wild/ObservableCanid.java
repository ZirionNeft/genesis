package dev.ifelse.zirion.genesis.core.wild;

import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.core.wild.WildGenomeGenerator.Affinity;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/** Native source roles with an explicit founder policy for voluntary observation. */
public enum ObservableCanid {
    BLACK_WOLF(BlackWolfWildPolicy.ROLE, BlackWolfWildPolicy.FOUNDER, "wolf", "wolfTraits",
            "NPC/Beast/Wolf/Models/Model_Textures/Black.png"),
    WHITE_WOLF(BlackWolfWildPolicy.WHITE_ROLE, BlackWolfWildPolicy.FOUNDER, "whiteWolf", "whiteWolfTraits",
            "NPC/Beast/Wolf/Models/Model_Textures/White.png"),
    FOX("Fox", ContentId.parse("genesis:fox"), "fox", "foxTraits", null);

    private static final ObservableCanid[] ROLES = values();
    private static final byte[] WHITE_AFFINITY = "wolf-white-affinity-v1".getBytes(StandardCharsets.UTF_8);
    private static final byte[] FOX_AFFINITY = "fox-affinity-v1".getBytes(StandardCharsets.UTF_8);
    private final String role;
    private final ContentId founder;
    private final String cardKey;
    private final String traitsKey;
    private final String texture;

    ObservableCanid(String role, ContentId founder, String cardKey, String traitsKey, String texture) {
        this.role = role;
        this.founder = founder;
        this.cardKey = cardKey;
        this.traitsKey = traitsKey;
        this.texture = texture;
    }

    public String role() { return role; }
    public ContentId founder() { return founder; }
    public String cardKey() { return cardKey; }
    public String traitsKey() { return traitsKey; }
    public String texture() { return texture; }

    public static Optional<ObservableCanid> forRole(String role) {
        for (var canid : ROLES) {
            if (canid.role.equals(role)) return Optional.of(canid);
        }
        return Optional.empty();
    }

    public WildDistributionPolicy distribution(CatalogBundle catalogs) {
        return switch (this) {
            case BLACK_WOLF -> BlackWolfWildPolicy.create(catalogs);
            case WHITE_WOLF -> BlackWolfWildPolicy.createWhite(catalogs);
            case FOX -> BlackWolfWildPolicy.canidProfile(catalogs, founder, "fox_wild_distribution",
                    BlackWolfWildPolicy.pairs("ordinary dark", 100, 0, 0));
        };
    }

    public Affinity affinity(NpcIdentity npc) {
        return switch (this) {
            case BLACK_WOLF -> BlackWolfWildPolicy.affinity(npc);
            case WHITE_WOLF -> BlackWolfWildPolicy.affinity(npc, WHITE_AFFINITY);
            case FOX -> BlackWolfWildPolicy.affinity(npc, FOX_AFFINITY);
        };
    }
}
