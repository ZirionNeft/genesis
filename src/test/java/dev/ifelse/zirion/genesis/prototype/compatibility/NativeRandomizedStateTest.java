package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.common.map.WeightedMap;
import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.instructions.Instruction;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import org.bson.*;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/** Pure payload/preflight tests and native map semantics. Actual Instruction construction/execution requires the live NPC plugin. */
class NativeRandomizedStateTest {
    private static final String GRAPH = "a".repeat(64);
    @Test void selectedBranchAndRemainingTimeRoundTripWithoutParentOrHolderReferences() {
        var snapshot = snapshot(binding(), new NativeRandomizedState.Memory(1, 3.25));
        assertEquals(snapshot, roundTrip(snapshot)); assertEquals(1, snapshot.memory().getFirst().selected());
        assertEquals(3.25, snapshot.memory().getFirst().timeout());
        assertFalse(snapshot.bson().toJson().contains("InstructionHolder"));
    }
    @Test void noCurrentChoiceDoesNotResetTheRemainingTimeoutAndEmptyListsRemainUnselected() {
        var unselected = snapshot(binding(), new NativeRandomizedState.Memory(-1, 3.25));
        assertEquals(unselected, roundTrip(unselected));
        var empty = new NativeRandomizedState.Binding(owner(), true, 4, 4, NativeRandomizedState.SINGLETON, List.of());
        assertEquals(-1, roundTrip(snapshot(empty, new NativeRandomizedState.Memory(-1, 0))).memory().getFirst().selected());
        assertThrows(IllegalArgumentException.class, () -> snapshot(empty, new NativeRandomizedState.Memory(0, 0)));
        assertThrows(IllegalArgumentException.class, () -> snapshot(empty, new NativeRandomizedState.Memory(-1, 1)));
    }
    @Test void duplicateInstructionAliasesRetainDistinctWeightedHolderIndices() {
        var shared = new NativeRandomizedState.Reference(Instruction.class.getName(), List.of("main/1", "main/2"));
        var choices = List.of(new NativeRandomizedState.Choice(shared, 1, 1), new NativeRandomizedState.Choice(shared, 1, 1));
        var binding = new NativeRandomizedState.Binding(owner(), false, 4, 4, NativeRandomizedState.MAP, choices);
        var first = snapshot(binding, new NativeRandomizedState.Memory(0, 3)); var second = snapshot(binding, new NativeRandomizedState.Memory(1, 3));
        assertEquals(first, roundTrip(first)); assertEquals(second, roundTrip(second)); assertNotEquals(first, second);
    }
    @Test void singletonMapEffectiveWeightIsOneAndMultiMapKeepsOriginalWeights() {
        var singleton = WeightedMap.builder(new String[0]).put("only", 7).build(); var singleWeights = new ArrayList<Double>();
        singleton.forEachEntry((key, weight) -> singleWeights.add(weight)); assertEquals(List.of(1.0), singleWeights);
        var single = new NativeRandomizedState.Binding(owner(), true, 4, 4, singleton.getClass().getName(),
                List.of(new NativeRandomizedState.Choice(child(1), 7, singleWeights.getFirst())));
        assertEquals(single, roundTrip(snapshot(single, new NativeRandomizedState.Memory(0, 2))).bindings().getFirst());
        var multi = WeightedMap.builder(new String[0]).put("first", 1).put("second", 3).build(); var weights = new ArrayList<Double>();
        multi.forEachEntry((key, weight) -> weights.add(weight)); assertEquals(List.of(1.0, 3.0), weights); assertEquals(NativeRandomizedState.MAP, multi.getClass().getName());
        assertEquals("first", multi.get(0.1)); assertEquals("second", multi.get(0.75));
    }
    @Test void invalidWeightsRangesAndMapTypesAreRejected() {
        for (double weight : new double[]{0, -1, Double.NaN, Double.POSITIVE_INFINITY}) {
            assertThrows(IllegalArgumentException.class, () -> new NativeRandomizedState.Choice(child(1), weight, 1));
            assertThrows(IllegalArgumentException.class, () -> new NativeRandomizedState.Choice(child(1), 1, weight));
        }
        for (double[] range : List.of(new double[]{0, 4}, new double[]{-1, 4}, new double[]{5, 4}, new double[]{1, Double.POSITIVE_INFINITY})) {
            assertThrows(IllegalArgumentException.class, () -> new NativeRandomizedState.Binding(owner(), true, range[0], range[1], NativeRandomizedState.MAP, binding().choices()));
        }
        assertThrows(IllegalArgumentException.class, () -> new NativeRandomizedState.Binding(owner(), true, 4, 4, "foreign.Map", binding().choices()));
        assertThrows(IllegalArgumentException.class, () -> new NativeRandomizedState.Binding(owner(), true, 4, 4, NativeRandomizedState.MAP,
                List.of(new NativeRandomizedState.Choice(child(1), 1, 2), new NativeRandomizedState.Choice(child(2), 1, 1))));
        assertThrows(IllegalArgumentException.class, () -> new NativeRandomizedState.Binding(owner(), true, 4, 4, NativeRandomizedState.MAP,
                List.of(new NativeRandomizedState.Choice(child(1), Double.MAX_VALUE, Double.MAX_VALUE), new NativeRandomizedState.Choice(child(2), Double.MAX_VALUE, Double.MAX_VALUE))));
    }
    @Test void unknownSelectedIndexNonfiniteTimeoutAndOutOfRangeRemainingTimeFailClosed() {
        for (int selected : List.of(-2, 2)) {
            assertThrows(IllegalArgumentException.class, () -> snapshot(binding(), new NativeRandomizedState.Memory(selected, 3)));
        }
        for (double value : new double[]{-1, Double.NaN, Double.POSITIVE_INFINITY, 5}) {
            assertThrows(IllegalArgumentException.class, () -> snapshot(binding(), new NativeRandomizedState.Memory(1, value)));
        }
        assertEquals(0, roundTrip(snapshot(binding(), new NativeRandomizedState.Memory(1, 0))).memory().getFirst().timeout());
        var eternal = new NativeRandomizedState.Binding(owner(), true, Double.MAX_VALUE, Double.MAX_VALUE, NativeRandomizedState.MAP, binding().choices());
        assertEquals(Double.MAX_VALUE, roundTrip(snapshot(eternal, new NativeRandomizedState.Memory(1, Double.MAX_VALUE))).memory().getFirst().timeout());
    }
    @Test void ownerAndChildPathsAndGlobalAliasesCannotConflict() {
        assertThrows(IllegalArgumentException.class, () -> new NativeRandomizedState.Reference(NativeRandomizedState.RANDOMIZED, List.of("invalid")));
        assertThrows(IllegalArgumentException.class, () -> new NativeRandomizedState.Reference(NativeRandomizedState.RANDOMIZED, List.of("main", "main")));
        assertThrows(IllegalArgumentException.class, () -> new NativeRandomizedState.Binding(owner(), true, 4, 4, NativeRandomizedState.MAP,
                List.of(new NativeRandomizedState.Choice(child(2), 1, 1), new NativeRandomizedState.Choice(child(1), 3, 3))));
        assertThrows(IllegalArgumentException.class, () -> new NativeRandomizedState.Snapshot(GRAPH, List.of(binding(), binding()), List.of(new NativeRandomizedState.Memory(1, 3), new NativeRandomizedState.Memory(0, 3))));
        var conflict = new NativeRandomizedState.Reference(Instruction.class.getName(), List.of("main/1", "main/2"));
        var bad = new NativeRandomizedState.Binding(owner(), true, 4, 4, NativeRandomizedState.MAP,
                List.of(new NativeRandomizedState.Choice(conflict, 1, 1), new NativeRandomizedState.Choice(child(2), 3, 3)));
        assertThrows(IllegalArgumentException.class, () -> snapshot(bad, new NativeRandomizedState.Memory(1, 3)));
    }
    @Test void inputCollectionsAndEncodedBsonAreIndependentImmutableCopies() {
        var paths = new ArrayList<>(List.of("main/1")); var child = new NativeRandomizedState.Reference(Instruction.class.getName(), paths);
        var choices = new ArrayList<>(List.of(new NativeRandomizedState.Choice(child, 7, 1)));
        var binding = new NativeRandomizedState.Binding(owner(), true, 4, 4, NativeRandomizedState.SINGLETON, choices);
        var snapshot = snapshot(binding, new NativeRandomizedState.Memory(0, 3)); var json = snapshot.bson().toJson();
        paths.clear(); choices.clear(); assertEquals(json, snapshot.bson().toJson());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.bindings().getFirst().choices().clear());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.bindings().getFirst().owner().paths().clear());
        snapshot.bson().getArray("Entries").clear(); assertEquals(json, snapshot.bson().toJson());
    }
    @Test void nestedPayloadIsClosedAndStructuralBoundsApplyBeforeAnyRestore() {
        var valid = snapshot(binding(), new NativeRandomizedState.Memory(1, 3)).bson();
        for (String key : List.of("Graph", "Entries")) {
            var doc = BsonDocument.parse(valid.toJson()); doc.remove(key); assertThrows(RuntimeException.class, () -> NativeRandomizedState.Snapshot.decode(doc));
        }
        var unknown = BsonDocument.parse(valid.toJson()); unknown.getArray("Entries").getFirst().asDocument().put("Unknown", BsonNull.VALUE);
        assertThrows(IllegalArgumentException.class, () -> NativeRandomizedState.Snapshot.decode(unknown));
        var nested = BsonDocument.parse(valid.toJson()); nested.getArray("Entries").getFirst().asDocument().getArray("Choices").getFirst().asDocument().put("Unknown", BsonNull.VALUE);
        assertThrows(IllegalArgumentException.class, () -> NativeRandomizedState.Snapshot.decode(nested));
        var oversized = BsonDocument.parse(valid.toJson()); oversized.put("Entries", new BsonArray(Collections.nCopies(1025, valid.getArray("Entries").getFirst())));
        assertThrows(IllegalArgumentException.class, () -> NativeRandomizedState.Snapshot.decode(oversized));
        assertThrows(IllegalArgumentException.class, () -> new NativeRandomizedState.Binding(owner(), true, 4, 4, NativeRandomizedState.MAP, Collections.nCopies(1025, binding().choices().getFirst())));
    }
    @Test void missingTargetInstructionRejectsFinalPreflightWithoutChangingEarlierNativeTimer() throws IOException {
        var artifact = NativeTimerCheckpoint.verifyArtifact();
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", null); roots.put("interaction", null); roots.put("death", null);
        var empty = NativeRandomizedState.read(artifact, roots); // Does not initialize the NPCPlugin-dependent Instruction statics.
        var expected = new NativeRandomizedState.Snapshot(empty.snapshot().graph(), List.of(binding()), List.of(new NativeRandomizedState.Memory(1, 3)));
        var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); var timers = new Timers(new Timer[]{timer});
        var scope = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
        var saved = NativeTimerCheckpoint.capture(artifact, scope, timers); timer.setValue(4);
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                () -> saved.prepareRestore(scope, timers), () -> expected.prepareRestore(empty))));
        assertEquals(4, timer.getValue());
        empty.snapshot().prepareRestore(empty).run(); assertEquals(empty.snapshot(), NativeRandomizedState.read(artifact, roots).snapshot());
    }
    private static NativeRandomizedState.Reference owner() { return new NativeRandomizedState.Reference(NativeRandomizedState.RANDOMIZED, List.of("main")); }
    private static NativeRandomizedState.Reference child(int index) { return new NativeRandomizedState.Reference(Instruction.class.getName(), List.of("main/" + index)); }
    private static NativeRandomizedState.Binding binding() {
        return new NativeRandomizedState.Binding(owner(), true, 4, 4, NativeRandomizedState.MAP,
                List.of(new NativeRandomizedState.Choice(child(1), 1, 1), new NativeRandomizedState.Choice(child(2), 3, 3)));
    }
    private static NativeRandomizedState.Snapshot snapshot(NativeRandomizedState.Binding binding, NativeRandomizedState.Memory memory) {
        return new NativeRandomizedState.Snapshot(GRAPH, List.of(binding), List.of(memory));
    }
    private static NativeRandomizedState.Snapshot roundTrip(NativeRandomizedState.Snapshot snapshot) {
        return NativeRandomizedState.Snapshot.decode(BsonDocument.parse(snapshot.bson().toJson()));
    }
}
