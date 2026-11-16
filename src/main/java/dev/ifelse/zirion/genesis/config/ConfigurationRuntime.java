package dev.ifelse.zirion.genesis.config;

import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.breeding.v2.BreedingContext;
import dev.ifelse.zirion.genesis.core.wild.WildDistributionPolicy;
import dev.ifelse.zirion.genesis.core.wild.WildGenerationContext;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeService;
import dev.ifelse.zirion.genesis.core.taming.TamingResolver;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.v2.Genome;

import java.io.InputStream;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

import static dev.ifelse.zirion.genesis.config.StrictJson.error;

/** Config-only reload, after a validated bundle. Retained snapshots remain valid for in-flight operations. */
public final class ConfigurationRuntime {
    public record Snapshot(long revision, ServerConfig config, CatalogBundle catalogs) {
        public Snapshot {
            if (revision < 0) throw new IllegalArgumentException("Negative revision");
            Objects.requireNonNull(config); Objects.requireNonNull(catalogs);
            verifyPinnedDefinitions(config, catalogs.defaults());
        }

        /** Retain this once at operation start; later reloads must not replace its values. */
        public BreedingContext breedingContext() { return new BreedingContext(revision, config, catalogs); }

        /** Internal genetic scale is read from pinned TEMPER expression, never from a client request. */
        public TamingResolver tamingResolver(Genome genome, String contactSeed) {
            var schema = catalogs.families().get(genome.familyId());
            if (schema == null) throw new IllegalArgumentException("Unknown taming family");
            schema.validate(genome);
            var temper = ContentId.parse("genesis:temper");
            var expression = catalogs.expressionRules().genes().get(temper).pairs().get(genome.genes().get(temper));
            var scale = expression.utility().get("fearGainScale");
            if (scale == null) throw new IllegalArgumentException("Missing temperament fear scale");
            return new TamingResolver(revision, config.taming(), catalogs.gameplayRules(),
                    genome.familyId(), contactSeed, scale);
        }

        /** No bundled balance policy exists: callers must supply an explicit, validated distribution. */
        public WildGenerationContext wildContext(WildDistributionPolicy policy) {
            return new WildGenerationContext(revision, config.genetics().wildArcana(), catalogs, policy);
        }

        /** Retained pure policy, not a knowledge store or a source of server permissions. */
        public KnowledgeService knowledgeService() { return new KnowledgeService(catalogs, config.genesisCode()); }
    }

    private final CatalogBundle catalogs;
    private final AtomicReference<Snapshot> active;

    public ConfigurationRuntime(CatalogBundle catalogs, ServerConfig initialConfig) {
        this.catalogs = Objects.requireNonNull(catalogs);
        active = new AtomicReference<>(new Snapshot(0, initialConfig, catalogs));
    }

    public Snapshot snapshot() { return active.get(); }

    /**
     * Reads off the world/tick thread, then validates before the single publication point.
     * Failure leaves the old snapshot intact. No listeners or game side effects run in the CAS loop.
     */
    public Snapshot reload(InputStream source, String name) {
        ServerConfig candidate = new ConfigLoader().load(source, name);
        verifyPinnedDefinitions(candidate, catalogs.defaults());
        return active.updateAndGet(previous -> {
            if (!candidate.storage().equals(previous.config().storage())) {
                throw error("STORAGE_RELOAD_DENIED", "config#/storage", "Storage changes require explicit provider lifecycle/migration handling");
            }
            return new Snapshot(Math.incrementExact(previous.revision()), candidate, catalogs);
        });
    }

    private static void verifyPinnedDefinitions(ServerConfig candidate, ServerConfig defaults) {
        if (!candidate.gameplayRules().equals(defaults.gameplayRules())) {
            throw error("GAMEPLAY_RELOAD_DENIED", "config#/gameplayRules", "Gameplay definitions require an explicit version transition");
        }
        if (!candidate.genetics().registries().equals(defaults.genetics().registries())) {
            throw error("REGISTRY_RELOAD_DENIED", "config#/genetics/registries", "Registry changes require an explicit migration");
        }
        if (candidate.balance().geneticStatMultiplierMin().compareTo(defaults.balance().geneticStatMultiplierMin()) != 0
                || candidate.balance().geneticStatMultiplierMax().compareTo(defaults.balance().geneticStatMultiplierMax()) != 0) {
            throw error("GENETIC_RULE_CHANGE", "config#/balance", "Genetic formula bounds belong to the pinned expression rules");
        }
        if (!candidate.lifeSparks().noveltyResearchCredit().equals(defaults.lifeSparks().noveltyResearchCredit())) {
            throw error("POLICY_CHANGE_DENIED", "config#/lifeSparks/noveltyResearchCredit", "Unimplemented policy text cannot replace the catalog's novelty rule");
        }
    }
}
