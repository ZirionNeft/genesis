package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.config.*;
import dev.ifelse.zirion.genesis.core.genetics.*;
import dev.ifelse.zirion.genesis.core.genetics.v2.FamilyGeneSchema;
import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.taming.*;
import dev.ifelse.zirion.genesis.core.wild.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

/** Explicit test-only weights, never an approved gameplay wild policy. No player/world or item debit is simulated. */
public final class TamingStoreFixtures {
    static final CatalogBundle BUNDLE = new CatalogLoader().loadBundled(TamingStoreFixtures.class.getClassLoader());
    static final UUID CANDIDATE = new UUID(71, 1), SESSION = new UUID(71, 2), ACTOR = new UUID(71, 3), STORE = new UUID(71, 4);
    static final WildCandidateRecord.NpcIdentity NPC = new WildCandidateRecord.NpcIdentity(ContentId.parse("test:npc_store"), new UUID(72, 1), new UUID(72, 2));
    static final ContentId WOLF = ContentId.parse("genesis:wolf");
    static final ControlRoleBinding WOLF_BINDING = NpcTamingCatalog.bundled().forSource("Wolf_Black");
    static final Instant CLOCK = Instant.parse("2026-11-16T10:00:00.123456789Z");
    static final Duration TIMEOUT = Duration.ofSeconds(3);
    static final TamingResolver.Facts FACTS = new TamingResolver.Facts(true, true, true, true, true, new BigDecimal("2.5"), 10, false);
    static WildDistributionPolicy policy() {
        var schema = BUNDLE.families().get(ContentId.parse("genesis:canids"));
        var genes = new TreeMap<ContentId, WildDistributionPolicy.Distribution>();
        schema.genes().forEach((gene, definition) -> {
            if (FamilyGeneSchema.HERITAGE_GENES.contains(gene) || gene.equals(WildDistributionPolicy.ARCANA)) return;
            var variants = definition.variants().stream().sorted().toList();
            ContentId chosen = gene.equals(ContentId.parse("genesis:temper")) ? ContentId.parse("genesis:cautious") : variants.getFirst();
            var pairs = new HashMap<AllelePair, BigDecimal>();
            for (var a : variants) {
                for (var b : variants) pairs.put(new AllelePair(a,b), a.equals(chosen) && b.equals(chosen) ? BigDecimal.ONE : BigDecimal.ZERO);
            }
            genes.put(gene, new WildDistributionPolicy.Distribution(pairs));
        });
        var awake = new WildDistributionPolicy.Distribution(Map.of(new AllelePair(WildDistributionPolicy.AWAKE, WildDistributionPolicy.AWAKE), new BigDecimal("0.25"),
                new AllelePair(WildDistributionPolicy.AWAKE, WildDistributionPolicy.QUIET), new BigDecimal("0.75")));
        return new WildDistributionPolicy(new RulesetVersion(ContentId.parse("test:storage_fixture"), 1), schema.reference(), Map.of(WOLF, new WildDistributionPolicy.Profile(genes, awake)));
    }
    static CandidateSnapshot candidate(UUID id, long seed) { return candidate(id, seed, NPC); }
    static CandidateSnapshot candidate(UUID id, long seed, WildCandidateRecord.NpcIdentity npc) {
        var context = new ConfigurationRuntime(BUNDLE, BUNDLE.defaults()).snapshot().wildContext(policy());
        var value = new WildGenomeGenerator(context).observe(new WildGenomeGenerator.Request(npc, id, WOLF, WildGenomeGenerator.Affinity.AFFINITY_TAGGED, seed), Optional.empty());
        return new CandidateSnapshot(value, Map.of());
    }
    static CandidateSnapshot candidate() { return candidate(CANDIDATE, 42); }
    static TamingSessionSnapshot session(CandidateSnapshot value) {
        var resolver = new ConfigurationRuntime(BUNDLE, BUNDLE.defaults()).snapshot().tamingResolver(value.candidate().genome(), "example-170");
        return TamingSessionSnapshot.start(SESSION, value.candidate().candidateId(), ACTOR, resolver, CLOCK);
    }
    static TamingSessionSnapshot turn(TamingSessionSnapshot snapshot, TamingRules.ActionId action, int seconds) {
        var resolver = new TamingResolver(snapshot.state().context());
        var result = resolver.turn(snapshot.state(), new TamingResolver.Request(snapshot.state().turns(), resolver.cue(snapshot.state()), action), FACTS);
        return snapshot.after(result, CLOCK.plusSeconds(seconds));
    }
    static <T> T await(CompletableFuture<T> future) throws Exception { return future.get(20, TimeUnit.SECONDS); }
}
