package dev.ifelse.zirion.genesis.config;

import dev.ifelse.zirion.genesis.core.taming.TamingRules;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;

import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

import static dev.ifelse.zirion.genesis.core.taming.TamingRules.*;

/** Compiles the explicitly supported rule grammar; descriptive text is never evaluated as arbitrary code. */
final class TamingRulesLoader {
    static TamingRules load(JsonNode source) {
        try { return decode(source); }
        catch (ConfigurationException failure) { throw failure; }
        catch (IllegalArgumentException failure) {
            throw StrictJson.error("TAMING_RULES", source.path(), "Invalid executable taming definitions");
        }
    }
    private static TamingRules decode(JsonNode source) {
        source.keys(Set.of(
                "initialTrust", "initialFear", "successTrust", "successFearBelow", "panicFearAt",
                "failureFearAt", "maxTurns", "observationRangeBlocks", "contactRangeBlocks", "contactMaxDistanceForTouch",
                "onInterruptTrustRetention", "retryCooldownSeconds", "minDifferentActionsForSuccess", "fearGainScaleSource", "cues",
                "cueDeckByFamily", "cueDraw", "cueOverride", "actions", "sameActionUseFactors",
                "sameActionFactorAppliesTo", "positiveFearTempered", "stepOrder", "successExample", "foodCost",
                "foodTagsByFounder", "foodTagPolicy", "failurePolicy", "quickTaming", "noMinigameFallback"
        ), "TAMING_RULES");
        var decks = new TreeMap<ContentId, List<Cue>>();
        var deckNode = source.field("cueDeckByFamily");
        deckNode.keys(Set.of("genesis:canids", "genesis:runners", "genesis:heavies", "genesis:avians"), "TAMING_RULES");
        for (String key : deckNode.object().keySet()) decks.put(ContentId.parse(key), cues(deckNode.field(key)));
        source.field("cues").require(Set.copyOf(cues(source.field("cues"))).equals(Set.of(Cue.values())), "TAMING_RULES", "Unsupported cues");
        var draw = source.field("cueDraw");
        var matcher = Pattern.compile("if fear>=(\\d{1,3}) frightened; else if fear>=(\\d{1,3}) wary; else if trust>=(\\d{1,3}) calm; else SHA256\\(utf8\\(contactSeed \\+ \\\":tameCue:\\\" \\+ turnIndex\\)\\) first unsigned 32 bits mod family cueDeck length; turnIndex starts 0; seed fixed for candidate/contact; all inputs server controlled").matcher(draw.string());
        draw.require(matcher.matches(), "TAMING_ALGORITHM", "Unsupported cue draw grammar");
        int panic = Integer.parseInt(matcher.group(1)), wary = Integer.parseInt(matcher.group(2)), calm = Integer.parseInt(matcher.group(3));
        draw.require(panic == source.field("panicFearAt").integer() && wary < panic, "TAMING_RULES", "Cue thresholds differ");
        BigDecimal observation = source.field("observationRangeBlocks").number(false), contact = source.field("contactRangeBlocks").number(false),
                touch = source.field("contactMaxDistanceForTouch").number(false);
        var actions = new EnumMap<ActionId, Action>(ActionId.class);
        int touchTrust = -1, touchFear = -1;
        for (JsonNode row : source.field("actions").array()) {
            ActionId id = actionId(row.field("id"));
            var fields = new java.util.HashSet<>(Set.of("id", "ru", "en", "successCues", "success", "safeCues", "safe", "mismatch", "conditions"));
            if (id == ActionId.GENTLE_TOUCH) fields.add("successConditions");
            row.keys(fields, "TAMING_RULES");
            row.require(!actions.containsKey(id), "TAMING_RULES", "Duplicate taming action");
            var expectedConditions = switch (id) {
                case OFFER_FOOD -> List.of("appropriate species-safe food in inventory", "player within " + number(contact) + " blocks");
                case PLAY_INVITE -> List.of("animal not panicking");
                case SOFT_VOICE -> List.of("within " + number(contact) + " blocks");
                case GENTLE_APPROACH -> List.of("within " + number(contact) + " blocks", "not already touching");
                case GIVE_SPACE -> List.of("remain within " + number(observation) + " blocks");
                case GENTLE_TOUCH -> List.of("distance<=" + number(touch) + " blocks", "animal accessible");
            };
            row.field("conditions").require(row.field("conditions").strings().equals(expectedConditions), "TAMING_ALGORITHM", "Unsupported action constraints");
            if (id == ActionId.GENTLE_TOUCH) {
                var conditions = row.field("successConditions").strings();
                row.require(conditions.size() == 2, "TAMING_ALGORITHM", "Unsupported touch conditions");
                touchTrust = threshold(row.field("successConditions").array().get(0), "trust>=");
                touchFear = threshold(row.field("successConditions").array().get(1), "fear<=");
            }
            actions.put(id, new Action(Set.copyOf(cues(row.field("successCues"))), Set.copyOf(cues(row.field("safeCues"))),
                    delta(row.field("success")), delta(row.field("safe")), delta(row.field("mismatch"))));
        }
        source.field("stepOrder").require(source.field("stepOrder").strings().equals(List.of(
                "validate contact and visible cue", "select action band and constraints",
                "multiply positive trust gain by repetition factor", "apply TEMPER multiplier to positive fear",
                "clamp trust/fear to 0..100", "count this turn and committed outcome",
                "check trust>=100, fear<80, >=3 distinct actions; else failure at fear>=100 or turn 6",
                "commit adoption only on success")), "TAMING_ALGORITHM", "Unsupported turn order");
        exact(source.field("fearGainScaleSource"), "expressionRules v2 genes.TEMPER pairRules[*].utility.fearGainScale");
        exact(source.field("sameActionFactorAppliesTo"), "positive trust only; calming fear reduction remains available");
        exact(source.field("positiveFearTempered"), "roundHalfUp(deltaFear * fearGainScale); only if deltaFear>0; negative fear changes unscaled");
        exact(source.field("foodCost"), "one suitable ordinary feed item on valid offer_food turn; invalid command consumes nothing");
        var wolfFood = source.field("foodTagsByFounder").field("wolf");
        wolfFood.require(wolfFood.strings().contains("protein"), "TAMING_RULES", "Wolf protein binding requires the protein tag");
        // The supported auto algorithm is versioned alongside the resolver; reject changed semantics even if rehashed.
        exact(source.field("noMinigameFallback"), "after observation and explicit consent, server simulates up to 6 normal turns; at each turn score every currently legal action as actualTrustGain - max(actualFearDelta,0) + 0.5*max(-actualFearDelta,0), where actual means after repeat/temperament/clamping; pick highest score with lexicographic action-ID tiebreak; when no legal move stop with NO_VALID_ACTION, no turn charged; normal failure and cooldown on six turns or fear 100; no candidate/genome reroll");
        try {
            return new TamingRules(actions, decks, source.field("sameActionUseFactors").array().stream().map(n -> n.number(false)).toList(),
                    observation, contact, touch, wary, calm, touchTrust, touchFear,
                    source.field("minDifferentActionsForSuccess").integer(), source.field("retryCooldownSeconds").integer());
        } catch (IllegalArgumentException failure) {
            throw StrictJson.error("TAMING_RULES", source.path(), "Invalid executable taming definitions");
        }
    }
    private static String number(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }
    private static int threshold(JsonNode node, String prefix) {
        var match = Pattern.compile(Pattern.quote(prefix) + "(\\d{1,3})").matcher(node.string());
        node.require(match.matches(), "TAMING_ALGORITHM", "Unsupported threshold expression");
        return Integer.parseInt(match.group(1));
    }
    private static List<Cue> cues(JsonNode node) {
        return node.strings().stream().map(s -> {
            try {
                Cue cue = Cue.valueOf(s.toUpperCase(Locale.ROOT));
                node.require(s.equals(cue.name().toLowerCase(Locale.ROOT)), "TAMING_RULES", "Noncanonical cue ID");
                return cue;
            }
            catch (IllegalArgumentException failure) { throw StrictJson.error("TAMING_RULES", node.path(), "Unsupported cue"); }
        }).toList();
    }
    private static ActionId actionId(JsonNode node) {
        try {
            ActionId action = ActionId.valueOf(node.string().toUpperCase(Locale.ROOT));
            node.require(node.string().equals(action.id()), "TAMING_RULES", "Noncanonical action ID");
            return action;
        }
        catch (IllegalArgumentException failure) { throw StrictJson.error("TAMING_RULES", node.path(), "Unsupported action"); }
    }
    private static Delta delta(JsonNode node) {
        node.keys(Set.of("trust", "fear"), "TAMING_RULES");
        try { return new Delta(node.field("trust").integer(), node.field("fear").integer()); }
        catch (IllegalArgumentException failure) { throw StrictJson.error("TAMING_RULES", node.path(), "Invalid action delta"); }
    }
    private static void exact(JsonNode node, String expected) {
        node.require(node.string().equals(expected), "TAMING_ALGORITHM", "Unsupported taming algorithm");
    }
}
