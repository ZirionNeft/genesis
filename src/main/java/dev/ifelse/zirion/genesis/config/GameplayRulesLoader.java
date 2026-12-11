package dev.ifelse.zirion.genesis.config;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.GameplayRules;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.mutation.v2.MutationCatalog.Category;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.time.Duration;

/** Validates supported rules identity, algorithm order and mirrors before publication. */
final class GameplayRulesLoader {
    static GameplayRules load(JsonNode rules, ServerConfig config, JsonNode configSource, ImmutableBytes source) {
        var pin = config.gameplayRules();
        rules.require(pin.id().toString().equals("genesis:gameplay_rules") && pin.version() == 1,
                "GAMEPLAY_VERSION", "Unsupported gameplay rules reference");
        rules.require(rules.field("id").id().equals(pin.id()) && rules.field("version").integer() == pin.version()
                && rules.field("gddVersion").string().equals("0.8"), "GAMEPLAY_VERSION", "Gameplay identity differs");
        rules.require(GameplayRules.digest(source.copy()).equals(pin.sha256()), "FINGERPRINT", "Gameplay raw-byte digest differs");
        rules.keys(Set.of("id", "version", "gddVersion", "authority", "references", "taming", "research", "breeding",
                "sparks", "growth", "xp", "roles", "lifecycle", "guide", "storage"), "GAMEPLAY_FIELDS");
        var refs = rules.field("references");
        refs.keys(Set.of("geneSchema", "expressionRules", "morphologySet", "hybridGraph", "genesisCode"), "GAMEPLAY_REFERENCE");
        var pins = config.genetics().registries();
        equal(refs.field("geneSchema"), pins.geneSchema().id() + "@" + pins.geneSchema().version());
        equal(refs.field("expressionRules"), pins.expressionRules().id() + "@" + pins.expressionRules().version());
        equal(refs.field("morphologySet"), pins.morphologySet().id() + "@" + pins.morphologySet().version());
        equal(refs.field("hybridGraph"), pins.hybridGraph().id() + "@" + pins.hybridGraph().version());
        equal(refs.field("genesisCode"), "GEN1");
        for (String section : List.of("taming", "research", "breeding", "sparks", "growth", "xp", "roles", "lifecycle", "guide", "storage")) {
            rules.field(section).object();
        }
        List<String> names = rules.field("breeding").field("mutation").field("categoriesOrder").strings();
        rules.require(names.equals(List.of("magical", "physiological", "behavioral", "cosmetic")),
                "GAMEPLAY_ALGORITHM", "Unsupported mutation category order");
        var taming = rules.field("taming");
        mirror(taming.field("initialTrust"), config.taming().initialTrust());
        mirror(taming.field("initialFear"), config.taming().initialFear());
        mirror(taming.field("successTrust"), config.taming().trustThreshold());
        mirror(taming.field("panicFearAt"), config.taming().criticalFearThreshold());
        mirror(taming.field("successFearBelow"), config.taming().criticalFearThreshold());
        mirror(taming.field("failureFearAt"), config.taming().failureFearThreshold());
        mirror(taming.field("maxTurns"), config.taming().maxContactRounds());
        var retention = taming.field("onInterruptTrustRetention");
        retention.require(retention.number(false).compareTo(config.taming().retainedTrustOnInterrupt()) == 0,
                "CONFIG_MIRROR", "Interrupt retention differs");
        // These are mirrors in the packaged preset, not restrictions on operator config-only overrides.
        for (String[] pair : new String[][] {
                {"breeding/baseSameForm", "breeding/baseSameFormSuccess"},
                {"breeding/baseDifferentFormSameFamily", "breeding/baseSameFamilySuccess"},
                {"breeding/maxSuccess", "breeding/maxSuccessProbability"},
                {"breeding/harmony/highScoreThreshold", "breeding/manualScoreBonusThreshold"},
                {"breeding/harmony/highScoreCooldownReduction", "breeding/manualCooldownReduction"},
                {"sparks/defaultCapacity", "lifeSparks/initialCradleCapacity"},
                {"sparks/expandedCapacity", "lifeSparks/upgradedCradleCapacity"},
                {"growth/stageMinutes/infant", "growth/infantDurationMinutes"},
                {"growth/stageMinutes/juvenile", "growth/juvenileDurationMinutes"},
                {"growth/maxOfflineMinutes", "growth/maxOfflineProgressMinutes"},
                {"growth/neglectDeath", "growth/allowNeglectDeath"},
                {"xp/maxLevel", "experience/maxLevel"},
                {"xp/repeatWindowMinutes", "experience/repetitiveActionWindowMinutes"},
                {"xp/repeatMultipliers", "experience/noveltyMultipliers"},
                {"xp/veteran/minLevel", "progression/veteranMinLevel"},
                {"xp/veteran/minBond", "progression/veteranMinBond"},
                {"xp/veteran/mentorXpBonusMax", "progression/mentorXpBonusMax"},
                {"roles/activeRoleAbilitySlots", "progression/roleSkillSlots"},
                {"lifecycle/default", "companionLifecycle/deathPolicy"},
                {"lifecycle/maxRevivesDefault", "companionLifecycle/maxRevives"},
                {"lifecycle/summonCombatAllowedDefault", "companionLifecycle/summon/allowInCombat"},
                {"lifecycle/combatExitGraceSeconds", "companionLifecycle/summon/combatExitGraceSeconds"},
                {"lifecycle/dismissCombatAllowedDefault", "companionLifecycle/dismiss/allowInCombat"},
                {"lifecycle/stationRecovery/hpFraction", "companionLifecycle/revival/stationHealthFraction"},
                {"lifecycle/stationRecovery/staminaFraction", "companionLifecycle/revival/stationStaminaFraction"},
                {"lifecycle/instantRecovery/hpFraction", "companionLifecycle/revival/instantHealthFraction"},
                {"lifecycle/instantRecovery/staminaFraction", "companionLifecycle/revival/instantStaminaFraction"},
                {"research/familyTiers/base/magicRate", "genetics/mutation/probabilityByTier/base/magical"},
                {"research/familyTiers/discovery/magicRate", "genetics/mutation/probabilityByTier/discovery/magical"},
                {"research/familyTiers/mastery/magicRate", "genetics/mutation/probabilityByTier/mastery/magical"},
                {"lifecycle/stationRecovery/temporaryStatMultiplier", "companionLifecycle/revival/stationRecovery/temporaryStatMultiplier"},
                {"lifecycle/stationRecovery/durationSeconds", "companionLifecycle/revival/stationRecovery/penaltyDurationSeconds"},
                {"lifecycle/stationRecovery/abilityLockSeconds", "companionLifecycle/revival/stationRecovery/abilityLockSeconds"},
                {"lifecycle/instantRecovery/temporaryStatMultiplier", "companionLifecycle/revival/instantRecovery/temporaryStatMultiplier"},
                {"lifecycle/instantRecovery/durationSeconds", "companionLifecycle/revival/instantRecovery/penaltyDurationSeconds"},
                {"lifecycle/instantRecovery/abilityLockSeconds", "companionLifecycle/revival/instantRecovery/abilityLockSeconds"}
        }) {
            JsonNode rule = at(rules, pair[0]), setting = at(configSource, pair[1]);
            rule.require(rule.value().equals(setting.value()), "CONFIG_MIRROR", "Gameplay default differs from config");
        }
        var research = rules.field("research");
        var observation = research.field("observation");
        var observationRules = new GameplayRules.Observation(Duration.ofSeconds(observation.field("timeSeconds").integer()),
                observation.field("rangeBlocks").integer());
        var scan = research.field("geneticScan");
        var scanRules = new GameplayRules.GeneticScan(Duration.ofSeconds(scan.field("timeSeconds").integer()),
                Duration.ofSeconds(scan.field("repeatCooldownSeconds").integer()),
                scan.field("completeGenePairsRevealedPerUse").integer(), scan.field("maxScansForFullGenotype").integer());
        var breeding = rules.field("breeding");
        var weights = breeding.field("environmentScore");
        var scores = breeding.field("harmony").field("scores");
        var breedingRules = new GameplayRules.Breeding(breeding.field("minimumWelfare").integer(),
                breeding.field("parentDistanceMaxBlocks").integer(), weights.field("shelter").integer(),
                weights.field("foodAndWater").integer(), weights.field("restingPlace").integer(),
                weights.field("safeSpace").integer(), scores.field("correct").integer(), scores.field("safe").integer(),
                scores.field("wrong").integer());
        return new GameplayRules(new RulesetVersion(pin.id(), pin.version()), pin.sha256(),
                names.stream().map(name -> Category.valueOf(name.toUpperCase(Locale.ROOT))).toList(), TamingRulesLoader.load(taming),
                 observationRules, scanRules, breedingRules, gentlePlay(rules.field("growth")), source);
    }

    private static GameplayRules.GentlePlay gentlePlay(JsonNode growth) {
        var actions = growth.field("careActions").array().stream()
                .filter(action -> action.field("id").string().equals("gentle_play")).toList();
        growth.require(actions.size() == 1, "GAMEPLAY_CARE", "Expected one gentle_play action");
        var action = actions.getFirst();
        equal(action.field("need"), "comfort");
        return new GameplayRules.GentlePlay(growth.field("initialNeeds").field("comfort").integer(),
                action.field("delta").integer(), action.field("bond").integer(),
                Duration.ofMinutes(growth.field("sameCareCooldownMinutes").integer()));
    }

    private static JsonNode at(JsonNode node, String path) {
        for (String key : path.split("/")) node = node.field(key);
        return node;
    }
    private static void equal(JsonNode node, String value) {
        node.require(node.string().equals(value), "GAMEPLAY_REFERENCE", "Gameplay registry reference differs");
    }
    private static void mirror(JsonNode node, int value) {
        node.require(node.integer() == value, "CONFIG_MIRROR", "Gameplay default differs from config");
    }
}
