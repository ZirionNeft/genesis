package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.asset.builder.BuilderSupport;
import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.role.support.EntitySupport;
import com.hypixel.hytale.server.npc.corecomponents.timer.ActionTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.SensorTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderActionTimerContinue;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderSensorTimer;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import org.bson.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Native base-flag behaviour and pure state/combined codecs. Real StateSupport requires the full NPC plugin (live lab). */
class NativeAiCheckpointTest {
    private static NativeTimerCheckpoint.VerifiedArtifact artifact;
    private static final NativeTimerCheckpoint.Scope SCOPE = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
    @BeforeAll static void setup() throws IOException { artifact = NativeTimerCheckpoint.verifyArtifact(); NativeInstructionFlags.verifyAccess(artifact); }

    @Test void rawFlagRoundTripPreservesNativeOnceGatesAndActivationWithoutExecutingActions() {
        var original = action(true); original.setOnce(); original.activate(null, null);
        var source = NativeInstructionFlags.read(artifact, roots(original, null, null));
        var copy = NativeInstructionFlags.Snapshot.decode(source.snapshot().bson());
        var rebuilt = action(true); assertTrue(rebuilt.canExecute(null, null, null, 0, null));
        copy.prepareRestore(NativeInstructionFlags.read(artifact, roots(rebuilt, null, null))).run();
        assertTrue(rebuilt.isActivated()); assertTrue(rebuilt.isTriggered()); assertFalse(rebuilt.canExecute(null, null, null, 0, null));
        assertEquals(copy, NativeInstructionFlags.read(artifact, roots(rebuilt, null, null)).snapshot());
    }

    @Test void sensorOnceGateAndSharedNodeAliasesArePreserved() {
        var original = sensor(true); original.setOnce();
        var snapshot = NativeInstructionFlags.read(artifact, roots(original, original, null)).snapshot();
        assertEquals(1, snapshot.entries().size()); assertEquals(2, snapshot.entries().getFirst().paths().size());
        var rebuilt = sensor(true); assertTrue(rebuilt.matches(null, null, 0, null));
        snapshot.prepareRestore(NativeInstructionFlags.read(artifact, roots(rebuilt, rebuilt, null))).run();
        assertFalse(rebuilt.matches(null, null, 0, null));
        assertThrows(IllegalArgumentException.class, () -> snapshot.prepareRestore(NativeInstructionFlags.read(artifact, roots(sensor(true), sensor(true), null))));
    }

    @Test void onceConfigurationTypeAndPathChangesRejectFlagRestoreBeforeWriting() {
        var original = action(true); original.setOnce(); var snapshot = NativeInstructionFlags.read(artifact, roots(original, null, null)).snapshot();
        var target = action(false);
        assertThrows(IllegalArgumentException.class, () -> snapshot.prepareRestore(NativeInstructionFlags.read(artifact, roots(target, null, null))));
        assertFalse(target.isTriggered()); assertFalse(target.isActivated());
        assertThrows(IllegalArgumentException.class, () -> snapshot.prepareRestore(NativeInstructionFlags.read(artifact, roots(null, action(true), null))));
        assertThrows(IllegalArgumentException.class, () -> snapshot.prepareRestore(NativeInstructionFlags.read(artifact, roots(sensor(true), null, null))));
    }

    @Test void baseFlagSnapshotIsIndependentAndPureCaptureDoesNotConsumeTheOnceGate() {
        var original = action(true); original.setOnce(); var view = NativeInstructionFlags.read(artifact, roots(original, null, null));
        String encoded = view.snapshot().bson().toJson(); original.clearOnce();
        assertEquals(encoded, view.snapshot().bson().toJson());
        view.snapshot().prepareRestore(NativeInstructionFlags.read(artifact, roots(original, null, null))).run();
        NativeInstructionFlags.read(artifact, roots(original, null, null)); assertTrue(original.isTriggered());
        assertThrows(UnsupportedOperationException.class, () -> view.snapshot().entries().getFirst().paths().clear());
    }

    @Test void stateCodecRetainsNamedMappingLocalsAndPendingFlagsIndependently() {
        var locals = new TreeMap<>(Map.of(0, 3, 2, 4));
        var state = new NativeStateCore.Snapshot(shape(), new NativeStateCore.Memory(1, 1, locals, true, true, false));
        locals.put(0, 9);
        assertEquals(3, state.memory().locals().get(0));
        assertEquals(state, NativeStateCore.Snapshot.decode(BsonDocument.parse(state.bson().toJson())));
        assertThrows(UnsupportedOperationException.class, () -> state.memory().locals().clear());
        assertThrows(UnsupportedOperationException.class, () -> state.shape().states().getFirst().subStates().clear());
    }

    @Test void invalidStateSubstateAndLocalKeySetsCannotReachWrites() {
        for (var memory : List.of(new NativeStateCore.Memory(9, 0, Map.of(0, 0, 2, 0), false, false, false),
                new NativeStateCore.Memory(0, 1, Map.of(0, 0, 2, 0), false, false, false),
                new NativeStateCore.Memory(0, 0, Map.of(0, 0), false, false, false))) {
            assertThrows(IllegalArgumentException.class, () -> new NativeStateCore.Snapshot(shape(), memory));
        }
        var doc = new NativeStateCore.Snapshot(shape(), new NativeStateCore.Memory(0, 0, Map.of(0, 0, 2, 0), false, false, false)).bson();
        doc.getArray("Locals").add(doc.getArray("Locals").getFirst());
        assertThrows(IllegalArgumentException.class, () -> NativeStateCore.Snapshot.decode(doc));
    }

    @Test void stateShapeDistinguishesNamesDefaultsResetRulesAndAbsentLocalMap() {
        var absent = new NativeStateCore.Shape(List.of(new NativeStateCore.State(0, "Idle", List.of("Default"))), 0, 0, Optional.empty(), List.of(), false, List.of());
        var empty = new NativeStateCore.Shape(absent.states(), 0, 0, Optional.of(Integer.MIN_VALUE), List.of(), true, List.of());
        assertNotEquals(absent, empty);
        assertThrows(IllegalArgumentException.class, () -> new NativeStateCore.Shape(absent.states(), 0, 0, Optional.empty(), List.of(0), false, List.of()));
        assertThrows(IllegalArgumentException.class, () -> new NativeStateCore.Shape(absent.states(), 0, 0, Optional.of(0), List.of(1), true, List.of(2)));
        assertThrows(IllegalArgumentException.class, () -> new NativeStateCore.Shape(List.of(new NativeStateCore.State(0, "Unused", List.of())), 0, 0, Optional.empty(), List.of(), false, List.of()));
    }

    @Test void allPreflightsCompleteBeforeAnyOfTheValidatedNativeWritesRuns() {
        var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); var component = new Timers(new Timer[]{timer});
        var checkpoint = NativeTimerCheckpoint.capture(artifact, SCOPE, component); timer.setValue(4);
        var flagBaseline = NativeInstructionFlags.read(artifact, roots(action(true), null, null)).snapshot();
        var incompatibleFlags = NativeInstructionFlags.read(artifact, roots(action(false), null, null));
        var order = new ArrayList<String>();
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                () -> { order.add("timer-preflight"); return checkpoint.prepareRestore(SCOPE, component); },
                () -> { order.add("late-preflight"); return flagBaseline.prepareRestore(incompatibleFlags); })));
        assertEquals(List.of("timer-preflight", "late-preflight"), order); assertEquals(4, timer.getValue());
        NativeAiCheckpoint.applyAfterPreflight(List.of(() -> checkpoint.prepareRestore(SCOPE, component)));
        assertEquals(37, timer.getValue());
    }

    @Test void combinedPayloadRoundTripAndPartScopeConsistencyAreEnforced() {
        var combined = combined(SCOPE);
        assertEquals(combined.encode(), NativeAiCheckpoint.decode(artifact, combined.encode()).encode());
        var different = combined(new NativeTimerCheckpoint.Scope(SCOPE.world(), SCOPE.entity(), UUID.randomUUID(), SCOPE.profile()));
        assertThrows(IllegalArgumentException.class, () -> new NativeAiCheckpoint(combined.timers(), different.transitions(), combined.state(), combined.instructions(), combined.queues(), combined.delays(), combined.motion(), combined.randomized(), combined.context(), combined.parameters()));
        assertThrows(IllegalArgumentException.class, () -> new NativeAiCheckpoint(combined.timers(), combined.transitions(), combined.state(),
                combined.instructions(), combined.queues(), combined.delays(), combined.motion(), new NativeRandomizedState.Snapshot("b".repeat(64), List.of(), List.of()), combined.context(), combined.parameters()));
        assertThrows(IllegalArgumentException.class, () -> new NativeAiCheckpoint(combined.timers(), combined.transitions(), combined.state(),
                combined.instructions(), combined.queues(), combined.delays(), combined.motion(), combined.randomized(),
                new NativeBindingContext.Snapshot("b".repeat(64), Map.of(), List.of()), combined.parameters()));
        var flags = combined.instructions();
        assertThrows(IllegalArgumentException.class, () -> new NativeAiCheckpoint(combined.timers(), combined.transitions(), combined.state(),
                new NativeInstructionFlags.Snapshot("a".repeat(64), flags.entries(), flags.flags()), combined.queues(), combined.delays(), combined.motion(), combined.randomized(), combined.context(), combined.parameters()));
    }

    @Test void combinedAndNestedPayloadsAreClosedAndBounded() {
        var valid = combined(SCOPE).encode();
        for (var key : List.of("Timers", "Transitions", "State", "Instructions", "Queues", "Delays", "Motion", "Randomized", "Context", "Parameters")) {
            var doc = BsonDocument.parse(valid); doc.remove(key);
            assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.decode(artifact, doc.toJson()));
        }
        for (int oldSchema : List.of(1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 13)) {
            var version = BsonDocument.parse(valid); version.put("Schema", new BsonInt32(oldSchema));
            assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.decode(artifact, version.toJson()));
        }
        var unknown = BsonDocument.parse(valid); unknown.getDocument("State").put("Unknown", BsonNull.VALUE);
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.decode(artifact, unknown.toJson()));
        for (var json : new String[]{null, "{}", "not-json", " ".repeat(NativeAiCheckpoint.MAX_BYTES + 1)}) {
            assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.decode(artifact, json));
        }
    }

    @Test void combinedSnapshotRejectsQueueGraphMismatchAndUnmatchedTransitionOwners() {
        var baseline = combined(SCOPE);
        assertThrows(IllegalArgumentException.class, () -> new NativeAiCheckpoint(baseline.timers(), baseline.transitions(), baseline.state(), baseline.instructions(),
                new NativeActionQueues.Snapshot("a".repeat(64), List.of()), baseline.delays(), baseline.motion(), baseline.randomized(), baseline.context(), baseline.parameters()));
        var owner = new NativeActionQueues.Owner("transition/00000001/0/0/0", com.hypixel.hytale.server.npc.instructions.ActionList.class.getName());
        var queue = new NativeActionQueues.Queue(List.of(owner), false, false, List.of(), 0);
        assertThrows(IllegalArgumentException.class, () -> new NativeAiCheckpoint(baseline.timers(), baseline.transitions(), baseline.state(), baseline.instructions(),
                new NativeActionQueues.Snapshot(baseline.queues().graph(), List.of(queue)), baseline.delays(), baseline.motion(), baseline.randomized(), baseline.context(), baseline.parameters()));
    }

    @Test void impossibleSensorActivationAndDuplicatePathsAreRejected() {
        var sensor = new NativeInstructionFlags.Entry(SensorTimer.class.getName(), false, true, List.of("main"));
        assertThrows(IllegalArgumentException.class, () -> new NativeInstructionFlags.Snapshot("a".repeat(64), List.of(sensor), List.of(new NativeInstructionFlags.Flags(false, true))));
        assertThrows(IllegalArgumentException.class, () -> new NativeInstructionFlags.Snapshot("a".repeat(64), List.of(sensor, sensor),
                List.of(new NativeInstructionFlags.Flags(false, false), new NativeInstructionFlags.Flags(false, false))));
    }

    private static NativeStateCore.Shape shape() {
        return new NativeStateCore.Shape(List.of(new NativeStateCore.State(0, "Idle", List.of("Default")), new NativeStateCore.State(1, "Combat", List.of("Windup", "Recover"))),
                0, 0, Optional.of(Integer.MIN_VALUE), List.of(0, 2), true, List.of(2));
    }
    private static NativeAiCheckpoint combined(NativeTimerCheckpoint.Scope scope) {
        var roots = roots(null, null, null);
        var bound = new BoundTimerCheckpoint(NativeTimerLayout.inspect(artifact, roots, null), NativeTimerCheckpoint.capture(artifact, scope, null));
        var state = new NativeStateCore.Snapshot(shape(), new NativeStateCore.Memory(0, 0, Map.of(0, 0, 2, 0), false, false, false));
        var context = NativeBindingContext.read(artifact, roots, Map.of());
        return new NativeAiCheckpoint(bound, NativeTransitionCheckpoint.capture(artifact, scope, null), state, NativeInstructionFlags.read(artifact, roots).snapshot(), NativeActionQueues.read(artifact, roots).snapshot(), NativeActionDelays.read(artifact, roots, new EntitySupport()).snapshot(), NativeMotionState.read(artifact, roots).snapshot(), NativeRandomizedState.read(artifact, roots).snapshot(), context.snapshot(), NativeParameterPins.read(artifact, context, Map.of()));
    }
    private static ActionTimer action(boolean configuredOnce) {
        return new ActionTimer(new BuilderActionTimerContinue() {
            @Override public boolean isOnce() { return configuredOnce; }
            @Override public Timer getTimer(BuilderSupport ignored) { return new Timer(); }
        }, null);
    }
    private static SensorTimer sensor(boolean configuredOnce) {
        return new SensorTimer(new BuilderSensorTimer() {
            @Override public boolean getOnce() { return configuredOnce; }
            @Override public Timer getTimer(BuilderSupport ignored) { return new Timer(); }
            @Override public double[] getRemainingTimeRange(BuilderSupport ignored) { return new double[]{0, Double.MAX_VALUE}; }
            @Override public Timer.TimerState getTimerState() { return Timer.TimerState.ANY; }
        }, null);
    }
    private static Map<String, IAnnotatedComponent> roots(IAnnotatedComponent main, IAnnotatedComponent interaction, IAnnotatedComponent death) {
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", main); roots.put("interaction", interaction); roots.put("death", death); return roots;
    }
}
