package dev.ifelse.zirion.genesis.config;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.GameplayRules;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.mutation.v2.MutationCatalog.Category;
import dev.ifelse.zirion.genesis.core.progression.GrowthRules;
import dev.ifelse.zirion.genesis.core.progression.TrainingRules;

import java.time.Duration;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** Validates supported rules identity, algorithm order and mirrors before publication. */
final class GameplayRulesLoader {
    static GameplayRules load(JsonNode rules, JsonNode content, ServerConfig config, JsonNode configSource, ImmutableBytes source) {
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
                observationRules, scanRules, breedingRules, growth(rules.field("growth")), training(rules.field("xp"), content), source);
    }

    private static GrowthRules growth(JsonNode growth) {
        var range = growth.field("needsRange");
        range.require(range.array().stream().map(JsonNode::integer).toList().equals(List.of(0, 100)),
                "GAMEPLAY_GROWTH", "Unsupported needs range");
        var welfare = growth.field("welfareMultiplier");
        welfare.require(welfare.string().equals("0.90+0.001*mean(satiety,comfort,rest)"),
                "GAMEPLAY_GROWTH", "Unsupported welfare formula");
        var bonus = growth.field("stageMilestoneBonus");
        bonus.require(bonus.string().equals("0.05 for each distinct care milestone, cap 0.25"),
                "GAMEPLAY_GROWTH", "Unsupported care bonus formula");
        var actions = growth.field("careActions");
        var entries = actions.array();
        var care = new EnumMap<GrowthRules.Action, GrowthRules.Care>(GrowthRules.Action.class);
        actions.require(entries.size() == GrowthRules.Action.values().length, "GAMEPLAY_CARE", "Expected five care actions");
        for (var action : GrowthRules.Action.values()) {
            var matches = entries.stream().filter(entry -> entry.field("id").string().equals(action.id())).toList();
            actions.require(matches.size() == 1, "GAMEPLAY_CARE", "Expected one care action " + action.id());
            var match = matches.getFirst();
            var need = match.field("need");
            need.require(action.need() == null ? need.value().isJsonNull()
                            : need.string().equals(action.need().name().toLowerCase(Locale.ROOT)),
                    "GAMEPLAY_CARE", "Care action affects the wrong need");
            care.put(action, new GrowthRules.Care(match.field("delta").integer(), match.field("bond").integer()));
        }
        return new GrowthRules(needs(growth.field("initialNeeds")), needs(growth.field("needDecayPer10ActiveMinutes")),
                care, Duration.ofMinutes(growth.field("sameCareCooldownMinutes").integer()));
    }

    private static GrowthRules.Needs needs(JsonNode values) {
        values.keys(Set.of("satiety", "comfort", "rest"), "GAMEPLAY_GROWTH");
        return new GrowthRules.Needs(values.field("satiety").integer(), values.field("comfort").integer(),
                values.field("rest").integer());
    }

    private static TrainingRules training(JsonNode xp, JsonNode content) {
        xp.require(xp.field("eventIdDeduplication").bool() && !xp.field("passiveXp").bool() && !xp.field("globalDailyCap").bool(),
                "GAMEPLAY_XP", "Unsupported experience policy");
        var repeatable = xp.field("repeatableActions");
        var actions = new EnumMap<TrainingRules.Action, Integer>(TrainingRules.Action.class);
        for (var action : TrainingRules.Action.values()) actions.put(action, repeatable.field(action.key()).integer());
        repeatable.require(repeatable.object().size() == actions.size(), "GAMEPLAY_XP", "Unknown repeatable training action");
        var missions = new HashMap<ContentId, Integer>();
        for (var mission : content.field("trainingMissions").array()) {
            missions.put(mission.field("id").id(), mission.field("xp").integer());
        }
        var total = xp.field("missionXpTotal");
        total.require(missions.values().stream().mapToLong(Integer::longValue).sum() == total.integer(),
                "GAMEPLAY_XP", "Mission rewards do not add up to the pinned total");
        var bond = xp.field("bondEvents");
        return new TrainingRules(missions, actions, bond.field("firstMissionCompletion").integer(),
                bond.field("successfulAdventure").integer(), xp.field("veteran").field("needsDistinctAchievements").integer());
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
