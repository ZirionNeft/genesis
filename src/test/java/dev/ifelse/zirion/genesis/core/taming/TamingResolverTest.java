package dev.ifelse.zirion.genesis.core.taming;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.config.ConfigurationRuntime;
import dev.ifelse.zirion.genesis.core.content.v2.CatalogBundle;
import dev.ifelse.zirion.genesis.core.genetics.AllelePair;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.v2.Genome;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import static dev.ifelse.zirion.genesis.core.taming.TamingRules.*;
import static dev.ifelse.zirion.genesis.core.taming.TamingResolver.*;
import static org.junit.jupiter.api.Assertions.*;

class TamingResolverTest {
    private static final CatalogBundle BUNDLE = new CatalogLoader().loadBundled(TamingResolverTest.class.getClassLoader());
    private static final Facts READY = facts("2.5", 10);
    private static ContentId id(String name) { return ContentId.parse("genesis:" + name); }
    private static Facts facts(String distance, int food) { return new Facts(true, true, true, true, true, new BigDecimal(distance), food, false); }
    private static ConfigurationRuntime runtime() { return new ConfigurationRuntime(BUNDLE, BUNDLE.defaults()); }
    private static Genome genome(String family, String temper) {
        var schema = BUNDLE.families().get(id(family)); var pairs = new TreeMap<ContentId, AllelePair>();
        schema.genes().forEach((key, gene) -> { var allele = gene.variants().iterator().next(); pairs.put(key, new AllelePair(allele, allele)); });
        pairs.put(id("temper"), new AllelePair(id(temper), id(temper)));
        return schema.createGenome(pairs);
    }
    private static TamingResolver resolver() { return runtime().snapshot().tamingResolver(genome("canids", "cautious"), "example-170"); }
    private static State state(TamingResolver resolver, int trust, int fear) { return new State(resolver.context(), trust, fear, 0, Map.of(), Outcome.ACTIVE); }
    private static Result move(TamingResolver resolver, State state, ActionId action, Facts facts) {
        return resolver.turn(state, new Request(state.turns(), resolver.cue(state), action), facts);
    }
    private static Turn accepted(TamingResolver resolver, State state, ActionId action) {
        return assertInstanceOf(Turn.class, move(resolver, state, action, READY));
    }
    private static void denied(Reason reason, State state, Result result) {
        var rejected = assertInstanceOf(Rejected.class, result); assertEquals(reason, rejected.reason()); assertSame(state, rejected.state());
    }
    private static JsonObject config() {
        return JsonParser.parseString(new String(BUNDLE.documents().get("Genesis_GDD_v0.8_Server_Config.json").copy(), StandardCharsets.UTF_8)).getAsJsonObject();
    }
    private static void reload(ConfigurationRuntime runtime, JsonObject json) {
        runtime.reload(new ByteArrayInputStream(json.toString().getBytes(StandardCharsets.UTF_8)), "taming-test");
    }
    private static TamingResolver automaticResolver() {
        var runtime = runtime(); var config = config(); config.getAsJsonObject("taming").addProperty("minigameEnabled", false); reload(runtime, config);
        return runtime.snapshot().tamingResolver(genome("canids", "cautious"), "example-170");
    }

    @Test
    void normativeExampleDerivesItsOwnCuesAndSucceedsAt100And4() {
        var resolver = resolver(); var state = resolver.start();
        var actions = List.of(ActionId.OFFER_FOOD, ActionId.PLAY_INVITE, ActionId.SOFT_VOICE, ActionId.GENTLE_TOUCH);
        var cues = List.of(Cue.HUNGRY, Cue.CURIOUS, Cue.CALM, Cue.CALM);
        int[] trust = {44, 64, 82, 100}, fear = {9, 5, 0, 4};
        for (int i = 0; i < actions.size(); i++) {
            var before = state; var request = new Request(state.turns(), cues.get(i), actions.get(i));
            var turn = assertInstanceOf(Turn.class, resolver.turn(state, request, READY));
            assertEquals(turn, resolver.turn(state, request, READY)); // identical proposal, no side effects
            assertEquals(turn, new TamingResolver(state.context()).turn(state, request, READY));
            assertEquals(trust[i], turn.after().trust()); assertEquals(fear[i], turn.after().fear());
            assertEquals(i + 1, turn.after().turns()); assertEquals(i == 0 ? 1 : 0, turn.foodItems());
            assertEquals(before, turn.before()); assertEquals(0, turn.retryCooldownSeconds()); state = turn.after();
        }
        assertEquals(Outcome.SUCCEEDED, state.outcome());
        denied(Reason.TERMINAL, state, move(resolver, state, ActionId.OFFER_FOOD, READY));
    }

    @Test
    void fearOverridesTrustAndHashAtEveryThreshold() {
        var resolver = resolver();
        assertEquals(Cue.FRIGHTENED, resolver.cue(state(resolver, 100, 80)));
        assertEquals(Cue.WARY, resolver.cue(state(resolver, 100, 79)));
        assertEquals(Cue.WARY, resolver.cue(state(resolver, 100, 50)));
        assertEquals(Cue.CALM, resolver.cue(state(resolver, 65, 49)));
        assertEquals(Cue.HUNGRY, resolver.cue(state(resolver, 64, 0)));
    }

    @Test
    void earlyTouchIsAChargedMismatchAndRepeatedNegativeTrustDoesNotFade() {
        var resolver = resolver(); var state = resolver.start();
        for (int i = 1; i <= 3; i++) {
            var turn = accepted(resolver, state, ActionId.GENTLE_TOUCH); assertEquals(Band.MISMATCH, turn.band());
            assertEquals(20 - 6 * i, turn.after().trust()); assertEquals(15 + 22 * i, turn.after().fear());
            assertEquals(i, turn.after().turns()); state = turn.after();
        }
    }

    @Test
    void temperamentComesFromPinnedExpressionAndOnlyScalesPositiveFearHalfUp() {
        for (var entry : Map.of("steady", 14, "cautious", 16, "nervous", 19).entrySet()) {
            var resolver = runtime().snapshot().tamingResolver(genome("canids", entry.getKey()), "temper");
            var turn = accepted(resolver, state(resolver, 20, 50), ActionId.GENTLE_APPROACH);
            assertEquals(50 + entry.getValue(), turn.after().fear()); assertEquals(16, turn.after().trust());
            var calm = accepted(resolver, state(resolver, 20, 80), ActionId.GIVE_SPACE);
            assertEquals(62, calm.after().fear()); assertEquals(32, calm.after().trust());
        }
        var resolver = runtime().snapshot().tamingResolver(genome("canids", "steady"), "touch");
        assertEquals(3, accepted(resolver, state(resolver, 65, 0), ActionId.GENTLE_TOUCH).actualDelta().fear());
    }

    @Test
    void repetitionRoundsPositiveTrustAndContinuesCalmingAfterThirdUse() {
        var resolver = resolver(); var state = state(resolver, 65, 30); int[] trust = {83, 94, 94};
        for (int i = 0; i < 3; i++) {
            state = accepted(resolver, state, ActionId.SOFT_VOICE).after();
            assertEquals(trust[i], state.trust()); assertEquals(30 - 8 * (i + 1), state.fear());
        }
        assertEquals(Outcome.ACTIVE, state.outcome()); assertEquals(3, state.uses().get(ActionId.SOFT_VOICE));
    }

    @Test
    void badFoodChoiceStillProposesOneFeedAndInvalidCommandsNeverDo() {
        var resolver = resolver(); var state = state(resolver, 20, 50);
        var badFood = accepted(resolver, state, ActionId.OFFER_FOOD);
        assertEquals(Band.MISMATCH, badFood.band()); assertEquals(1, badFood.foodItems());
        denied(Reason.NO_FOOD, state, move(resolver, state, ActionId.OFFER_FOOD, facts("2.5", 0)));
        assertInstanceOf(Turn.class, move(resolver, state, ActionId.SOFT_VOICE, facts("2.5", 0)));
    }

    @Test
    void staleRequestsAndUntrustedFactsAreRejectedWithoutAdvancingState() {
        var resolver = resolver(); var state = resolver.start();
        denied(Reason.STALE_TURN, state, resolver.turn(state, new Request(-1, Cue.HUNGRY, ActionId.SOFT_VOICE), READY));
        denied(Reason.STALE_CUE, state, resolver.turn(state, new Request(0, Cue.CALM, ActionId.SOFT_VOICE), READY));
        var next = accepted(resolver, state, ActionId.SOFT_VOICE).after();
        denied(Reason.STALE_TURN, next, resolver.turn(next, new Request(0, Cue.HUNGRY, ActionId.SOFT_VOICE), READY));
        for (int i = 0; i < 5; i++) {
            var facts = new Facts(i != 0, i != 1, i != 2, i != 3, i != 4, BigDecimal.ONE, 10, false);
            denied(List.of(Reason.NOT_AUTHORIZED, Reason.NOT_OBSERVED, Reason.CONTACT_NOT_CONFIRMED,
                    Reason.CANDIDATE_UNAVAILABLE, Reason.INACCESSIBLE).get(i), state, move(resolver, state, ActionId.SOFT_VOICE, facts));
        }
    }

    @Test
    void actionRangesAndPanicConstraintsAreEnforcedBeforeTheTurn() {
        var resolver = resolver(); var state = resolver.start();
        assertInstanceOf(Turn.class, move(resolver, state, ActionId.SOFT_VOICE, facts("6", 10)));
        denied(Reason.OUT_OF_RANGE, state, move(resolver, state, ActionId.SOFT_VOICE, facts("6.001", 10)));
        assertInstanceOf(Turn.class, move(resolver, state, ActionId.GIVE_SPACE, facts("16", 10)));
        denied(Reason.OUT_OF_RANGE, state, move(resolver, state, ActionId.GIVE_SPACE, facts("16.001", 10)));
        denied(Reason.OUT_OF_RANGE, state, move(resolver, state, ActionId.GENTLE_TOUCH, facts("2.501", 10)));
        denied(Reason.ALREADY_TOUCHING, state, move(resolver, state, ActionId.GENTLE_APPROACH,
                new Facts(true, true, true, true, true, BigDecimal.ONE, 10, true)));
        var panic = state(resolver, 20, 80);
        denied(Reason.PANICKING, panic, move(resolver, panic, ActionId.PLAY_INVITE, READY));
        assertEquals(Outcome.ACTIVE, accepted(resolver, panic, ActionId.GENTLE_APPROACH).after().outcome());
        var failed = accepted(resolver, panic, ActionId.GENTLE_TOUCH);
        assertEquals(100, failed.after().fear()); assertEquals(Outcome.FEAR_FAILURE, failed.after().outcome());
        assertEquals(180, failed.retryCooldownSeconds());
    }

    @Test
    void victoryNeedsThreeDistinctActionsAndFearStrictlyBelowPanic() {
        var resolver = resolver();
        var state = new State(resolver.context(), 100, 10, 2, Map.of(ActionId.SOFT_VOICE, 2), Outcome.ACTIVE);
        state = accepted(resolver, state, ActionId.GIVE_SPACE).after(); assertEquals(Outcome.ACTIVE, state.outcome());
        state = accepted(resolver, state, ActionId.GENTLE_TOUCH).after(); assertEquals(Outcome.SUCCEEDED, state.outcome());
        var afraid = new State(resolver.context(), 100, 84, 2, Map.of(ActionId.OFFER_FOOD, 1, ActionId.GIVE_SPACE, 1), Outcome.ACTIVE);
        afraid = accepted(resolver, afraid, ActionId.SOFT_VOICE).after(); assertEquals(80, afraid.fear()); assertEquals(Outcome.ACTIVE, afraid.outcome());
        afraid = accepted(resolver, afraid, ActionId.SOFT_VOICE).after(); assertEquals(76, afraid.fear()); assertEquals(Outcome.SUCCEEDED, afraid.outcome());
    }

    @Test
    void sixthTurnCanWinAndOtherwiseFailsWithoutDeathOrFurtherMoves() {
        var resolver = resolver();
        var state = new State(resolver.context(), 99, 0, 5, Map.of(ActionId.SOFT_VOICE, 2, ActionId.OFFER_FOOD, 3), Outcome.ACTIVE);
        assertEquals(Outcome.SUCCEEDED, accepted(resolver, state, ActionId.GIVE_SPACE).after().outcome());
        var repeated = new State(resolver.context(), 99, 0, 5, Map.of(ActionId.SOFT_VOICE, 5), Outcome.ACTIVE);
        var turn = accepted(resolver, repeated, ActionId.SOFT_VOICE);
        assertEquals(Outcome.TURN_LIMIT_FAILURE, turn.after().outcome()); assertEquals(180, turn.retryCooldownSeconds());
        denied(Reason.TERMINAL, turn.after(), move(resolver, turn.after(), ActionId.GIVE_SPACE, READY));
    }

    @Test
    void interruptionUsesFloorAndPreservesSeedFearAndCountersWithoutInventingCooling() {
        var resolver = resolver();
        for (var row : Map.of(100, 68, 99, 67, 14, 20).entrySet()) {
            var before = state(resolver, row.getKey(), 41);
            var interrupted = assertInstanceOf(Interrupted.class, resolver.interrupt(before));
            assertEquals(row.getValue(), interrupted.retainedTrust()); assertEquals(180, interrupted.retryCooldownSeconds());
            assertEquals(41, interrupted.after().fear()); assertEquals(before.uses(), interrupted.after().uses());
            assertSame(before.context(), interrupted.after().context()); assertEquals(Outcome.INTERRUPTED, interrupted.after().outcome());
            denied(Reason.TERMINAL, interrupted.after(), resolver.interrupt(interrupted.after()));
        }
    }

    @Test
    void automaticModeChoosesNormativeSequenceWithNormalFoodAndTurnCosts() {
        var resolver = automaticResolver(); var state = resolver.start();
        var actions = List.of(ActionId.OFFER_FOOD, ActionId.PLAY_INVITE, ActionId.SOFT_VOICE, ActionId.GENTLE_APPROACH); int food = 1;
        for (var action : actions) {
            var turn = assertInstanceOf(Turn.class, resolver.automaticStep(state, facts("2.5", food)));
            assertEquals(action, turn.action()); food -= turn.foodItems(); state = turn.after();
        }
        assertEquals(0, food); assertEquals(Outcome.SUCCEEDED, state.outcome()); assertEquals(4, state.turns());
        assertEquals(100, state.trust()); assertEquals(2, state.fear());
        denied(Reason.TERMINAL, state, resolver.automaticStep(state, READY));
    }

    @Test
    void automaticModeScoresActualClampedDeltasAndBreaksTiesLexicographically() {
        var resolver = automaticResolver(); var state = state(resolver, 100, 0);
        var turn = assertInstanceOf(Turn.class, resolver.automaticStep(state, READY));
        assertEquals(ActionId.GIVE_SPACE, turn.action()); assertEquals(new Delta(0, 0), turn.actualDelta());
        var almost = state(resolver, 99, 0);
        assertEquals(ActionId.GIVE_SPACE, assertInstanceOf(Turn.class, resolver.automaticStep(almost, READY)).action());
    }

    @Test
    void automaticModeHasNoFreeFoodNoFreeSuccessAndNoTurnWhenNoLegalAction() {
        var resolver = automaticResolver(); var state = resolver.start();
        denied(Reason.NO_VALID_ACTION, state, resolver.automaticStep(state, facts("17", 0)));
        while (state.outcome() == Outcome.ACTIVE) {
            var turn = assertInstanceOf(Turn.class, resolver.automaticStep(state, facts("16", 0)));
            assertEquals(ActionId.GIVE_SPACE, turn.action()); assertEquals(0, turn.foodItems()); state = turn.after();
        }
        assertEquals(6, state.turns()); assertEquals(Outcome.TURN_LIMIT_FAILURE, state.outcome());
        var manual = resolver(); var manualState = manual.start(); denied(Reason.AUTO_NOT_AVAILABLE, manualState, manual.automaticStep(manualState, READY));
    }

    @Test
    void quickInterfaceDoesNotGrantAutomaticSuccessAndDisabledTamingFailsClosed() {
        var resolver = resolver(); assertFalse(resolver.quickInterfaceAvailable(2)); assertTrue(resolver.quickInterfaceAvailable(3));
        assertTrue(resolver.quickInterfaceAvailable(30)); assertThrows(IllegalArgumentException.class, () -> resolver.quickInterfaceAvailable(-1));
        var runtime = runtime(); var config = config(); config.getAsJsonObject("taming").addProperty("enabled", false); reload(runtime, config);
        var disabled = runtime.snapshot().tamingResolver(genome("canids", "cautious"), "disabled"); var state = disabled.start();
        denied(Reason.DISABLED, state, move(disabled, state, ActionId.SOFT_VOICE, READY));
        denied(Reason.DISABLED, state, disabled.automaticStep(state, READY)); assertFalse(disabled.quickInterfaceAvailable(10));
    }

    @Test
    void snapshotsRetainPolicyAndRejectForeignStateAfterReload() {
        var runtime = runtime(); var genome = genome("canids", "cautious"); var old = runtime.snapshot().tamingResolver(genome, "example-170");
        var config = config(); config.getAsJsonObject("taming").addProperty("initialTrust", 25); reload(runtime, config);
        var next = runtime.snapshot().tamingResolver(genome, "example-170");
        assertEquals(20, old.start().trust()); assertEquals(25, next.start().trust());
        assertThrows(IllegalArgumentException.class, () -> next.turn(old.start(), new Request(0, Cue.HUNGRY, ActionId.OFFER_FOOD), READY));
        assertEquals(44, accepted(old, old.start(), ActionId.OFFER_FOOD).after().trust());
        assertThrows(UnsupportedOperationException.class, () -> old.context().rules().actions().clear());
        assertThrows(UnsupportedOperationException.class, () -> old.context().rules().decks().get(id("canids")).clear());
        assertThrows(UnsupportedOperationException.class, () -> accepted(old, old.start(), ActionId.OFFER_FOOD).after().uses().clear());
    }

    @Test
    void independentReferenceVectorsCoverFamiliesTemperamentsBandsAndRepeatCounts() {
        try (var input = new InputStreamReader(java.util.Objects.requireNonNull(getClass().getResourceAsStream("/taming-v08-vectors.json")), StandardCharsets.UTF_8)) {
            var rows = JsonParser.parseReader(input).getAsJsonArray(); assertEquals(1512, rows.size());
            for (var element : rows) {
                var row = element.getAsJsonObject(); var before = row.getAsJsonObject("before"); var expected = row.getAsJsonObject("expected");
                var resolver = runtime().snapshot().tamingResolver(genome(row.get("family").getAsString().substring("genesis:".length()),
                        row.get("temper").getAsString()), row.get("seed").getAsString());
                var action = ActionId.valueOf(row.get("action").getAsString().toUpperCase(java.util.Locale.ROOT));
                var uses = new java.util.EnumMap<ActionId, Integer>(ActionId.class);
                before.getAsJsonObject("uses").entrySet().forEach(entry -> uses.put(ActionId.valueOf(entry.getKey().toUpperCase(java.util.Locale.ROOT)), entry.getValue().getAsInt()));
                var state = new State(resolver.context(), before.get("trust").getAsInt(), before.get("fear").getAsInt(), before.get("turns").getAsInt(), uses, Outcome.ACTIVE);
                assertEquals(row.get("cue").getAsString(), resolver.cue(state).name().toLowerCase(java.util.Locale.ROOT));
                var result = move(resolver, state, action, READY);
                if (!row.get("valid").getAsBoolean()) { denied(Reason.PANICKING, state, result); continue; }
                var turn = assertInstanceOf(Turn.class, result); var after = turn.after();
                assertEquals(expected.get("trust").getAsInt(), after.trust()); assertEquals(expected.get("fear").getAsInt(), after.fear());
                assertEquals(expected.get("turns").getAsInt(), after.turns());
                Outcome outcome = switch (expected.get("outcome").getAsString()) {
                    case "ongoing" -> Outcome.ACTIVE; case "success" -> Outcome.SUCCEEDED;
                    case "failure" -> after.fear() >= 100 ? Outcome.FEAR_FAILURE : Outcome.TURN_LIMIT_FAILURE;
                    default -> throw new AssertionError("Unknown reference outcome");
                };
                assertEquals(outcome, after.outcome()); assertEquals(action == ActionId.OFFER_FOOD ? 1 : 0, turn.foodItems());
            }
        } catch (java.io.IOException failure) { throw new AssertionError(failure); }
    }

    @Test
    void malformedStatesCannotBypassTerminalOrCounterGuards() {
        var resolver = resolver();
        assertThrows(IllegalArgumentException.class, () -> new State(resolver.context(), 20, 15, 1, Map.of(), Outcome.ACTIVE));
        assertThrows(IllegalArgumentException.class, () -> new State(resolver.context(), 20, 100, 0, Map.of(), Outcome.ACTIVE));
        assertThrows(IllegalArgumentException.class, () -> new State(resolver.context(), 20, 15, 0, Map.of(ActionId.SOFT_VOICE, 0), Outcome.ACTIVE));
        assertThrows(IllegalArgumentException.class, () -> new Facts(true, true, true, true, true, BigDecimal.ONE.negate(), 1, false));
    }
}
