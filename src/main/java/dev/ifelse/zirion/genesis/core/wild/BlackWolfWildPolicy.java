package dev.ifelse.zirion.genesis.core.wild;

import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.genetics.AllelePair;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.core.wild.WildDistributionPolicy.Distribution;
import dev.ifelse.zirion.genesis.core.wild.WildDistributionPolicy.Profile;
import dev.ifelse.zirion.genesis.core.wild.WildGenomeGenerator.Affinity;

import java.math.BigDecimal;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HashMap;
import java.util.Map;

public final class BlackWolfWildPolicy {
    public static final ContentId FOUNDER = id("wolf");
    public static final String ROLE = "Wolf_Black";
    public static final String WHITE_ROLE = "Wolf_White";
    private static final byte[] AFFINITY_DOMAIN = "wolf-black-affinity-v1".getBytes(StandardCharsets.UTF_8);

    private BlackWolfWildPolicy() {}

    public static WildDistributionPolicy create(CatalogBundle catalogs) {
        return canidProfile(catalogs, FOUNDER, "wolf_black_wild_distribution", pairs("dark ordinary", 70, 30, 0));
    }

    public static WildDistributionPolicy createWhite(CatalogBundle catalogs) {
        return canidProfile(catalogs, FOUNDER, "wolf_white_wild_distribution", pairs("ordinary dark", 90, 10, 0));
    }

    static WildDistributionPolicy canidProfile(CatalogBundle catalogs, ContentId founder, String policyId, Distribution pigment) {
        var genes = Map.ofEntries(
                Map.entry(id("pigment"), pigment),
                Map.entry(id("body_frame"), common("normal large")),
                Map.entry(id("coat_density"), common("normal thick")),
                Map.entry(id("muscle"), common("normal strong")),
                Map.entry(id("endurance"), common("normal deep")),
                Map.entry(id("senses"), common("normal alert")),
                Map.entry(id("head_form"), uncommon("standard broad")),
                Map.entry(id("ear_form"), uncommon("standard keen")),
                Map.entry(id("tail_form"), uncommon("standard plumed")),
                Map.entry(id("limb_form"), uncommon("standard long")),
                Map.entry(id("foot_form"), uncommon("standard surefoot")),
                Map.entry(id("cover_type"), uncommon("standard layered")),
                Map.entry(id("defense"), uncommon("normal hide")),
                Map.entry(id("trainability"), uncommon("normal curious")),
                Map.entry(id("resource_trait"), uncommon("normal gifted")),
                Map.entry(id("pattern"), pairs("plain spotted", 94, 5, 1)),
                Map.entry(id("eye_appearance"), pairs("ordinary luminous", 94, 5, 1)),
                Map.entry(id("temper"), pairs("cautious steady nervous", 35, 30, 10, 15, 8, 2)),
                Map.entry(id("bone_strength"), physiology("normal dense brittle")),
                Map.entry(id("metabolism"), physiology("normal efficient voracious")),
                Map.entry(id("healing"), physiology("normal quick sluggish")),
                Map.entry(id("element"), pairs("stone ember mist verdant storm",
                        4, 8, 8, 8, 8, 4, 8, 8, 8, 4, 8, 8, 4, 8, 4)));
        var awake = new Distribution(Map.of(
                new AllelePair(id("awake"), id("quiet")), BigDecimal.valueOf(90, 2),
                new AllelePair(id("awake"), id("awake")), BigDecimal.valueOf(10, 2)));
        return new WildDistributionPolicy(new RulesetVersion(id(policyId), 1),
                catalogs.defaults().genetics().registries().geneSchema().fingerprint(), Map.of(founder, new Profile(genes, awake)));
    }

    public static Affinity affinity(NpcIdentity npc) {
        return affinity(npc, AFFINITY_DOMAIN);
    }

    static Affinity affinity(NpcIdentity npc, byte[] domain) {
        var ids = ByteBuffer.allocate(32)
                .putLong(npc.worldId().getMostSignificantBits()).putLong(npc.worldId().getLeastSignificantBits())
                .putLong(npc.entityId().getMostSignificantBits()).putLong(npc.entityId().getLeastSignificantBits());
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(domain);
            long bucket = ByteBuffer.wrap(digest.digest(ids.array())).getLong();
            return Long.remainderUnsigned(bucket, 10) == 0 ? Affinity.AFFINITY_TAGGED : Affinity.ORDINARY;
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static Distribution common(String variants) { return pairs(variants, 70, 25, 5); }
    private static Distribution uncommon(String variants) { return pairs(variants, 85, 14, 1); }
    private static Distribution physiology(String variants) { return pairs(variants, 70, 18, 7, 3, 1, 1); }

    static Distribution pairs(String variants, int... percent) {
        var alleles = variants.split(" ");
        if (percent.length != alleles.length * (alleles.length + 1) / 2)
            throw new IllegalArgumentException("Incomplete wolf pair weights");
        var weights = new HashMap<AllelePair, BigDecimal>();
        int index = 0;
        for (int first = 0; first < alleles.length; first++) {
            for (int second = first; second < alleles.length; second++) {
                weights.put(new AllelePair(id(alleles[first]), id(alleles[second])), BigDecimal.valueOf(percent[index++], 2));
            }
        }
        return new Distribution(weights);
    }

    private static ContentId id(String path) { return ContentId.parse("genesis:" + path); }
}
