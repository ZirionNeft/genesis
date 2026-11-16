package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.asset.builder.BuilderSupport;
import com.hypixel.hytale.server.npc.corecomponents.timer.ActionTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderActionTimerContinue;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderSensorTimer;
import com.hypixel.hytale.server.npc.instructions.Action;
import com.hypixel.hytale.server.npc.instructions.ActionList;
import com.hypixel.hytale.server.npc.statetransition.StateTransitionController;
import com.hypixel.hytale.server.npc.statetransition.builders.*;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import com.hypixel.hytale.server.npc.util.expression.ExecutionContext;
import com.hypixel.hytale.server.npc.components.Timers;
import org.bson.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class NativeTransitionCheckpointTest {
    private static NativeTimerCheckpoint.VerifiedArtifact artifact;
    private static final NativeTimerCheckpoint.Scope SCOPE = new NativeTimerCheckpoint.Scope(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
    private static BuilderSupport support;

    @BeforeAll static void setup() throws IOException {
        artifact = NativeTimerCheckpoint.verifyArtifact(); NativeTransitionGraph.verifyAccess(artifact);
        support = new BuilderSupport(null, null, new ExecutionContext(), new BuilderSensorTimer(), null);
    }

    @Test void readsNativePriorityOrderAndSharedSequencesWithoutExecutingOrChangingCursors() {
        var fixture = fixture(20); var view = read(fixture.controller);
        assertEquals(2, view.shape().edges().size()); assertEquals(2, view.shape().sequences().size());
        var composite = view.shape().edges().getFirst();
        assertTrue(composite.composite()); assertEquals(List.of(20, 10), composite.branches().stream().map(NativeTransitionGraph.Branch::priority).toList());
        assertEquals(composite.branches().get(1).list(), view.shape().edges().get(1).branches().getFirst().list());
        var before = view.cursors();
        assertEquals(before, read(fixture.controller).cursors());
        assertEquals(before, capture(fixture.controller).cursors());
        assertFalse(fixture.timer.isInitialised());
    }

    @Test void roundTripRestoresRunningHolderAndPartialSequenceOnNewNativeObjects() {
        var original = fixture(20); original.controller.initiateStateTransition(0, 2);
        assertTrue(original.controller.runTransitionActions(null, null, 0, null));
        var checkpoint = NativeTransitionCheckpoint.decode(artifact, capture(original.controller).encode());
        assertTrue(checkpoint.cursors().actionIndices().contains(1));
        var rebuilt = fixture(20); var before = read(rebuilt.controller);
        checkpoint.restore(artifact, SCOPE, rebuilt.controller);
        assertEquals(checkpoint, capture(rebuilt.controller));
        assertNotSame(read(original.controller).holders().getFirst(), before.holders().getFirst());
        assertSame(before.lists().getFirst(), read(rebuilt.controller).lists().getFirst());
        assertFalse(original.controller.runTransitionActions(null, null, 0, null));
        assertFalse(rebuilt.controller.runTransitionActions(null, null, 0, null));
        assertEquals(capture(original.controller), capture(rebuilt.controller));
    }

    @Test void compositeCursorResumesTheRemainingBranchInsteadOfRestartingTheFirst() {
        var original = fixture(20); original.controller.initiateStateTransition(0, 1);
        assertTrue(original.controller.runTransitionActions(null, null, 0, null));
        var checkpoint = capture(original.controller);
        assertEquals(1, checkpoint.cursors().holderIndices().getFirst());
        var target = fixture(20); checkpoint.restore(artifact, SCOPE, target.controller);
        for (int i = 0; i < 2; i++) {
            assertEquals(original.controller.runTransitionActions(null, null, 0, null), target.controller.runTransitionActions(null, null, 0, null));
            assertEquals(capture(original.controller), capture(target.controller));
        }
    }

    @Test void completionPendingPositionsAreReadWithoutCallingMutatingCompletionChecks() {
        var fixture = fixture(20); var view = read(fixture.controller);
        var terminal = new NativeTransitionGraph.Cursors(Optional.of(view.shape().edges().getFirst().key()),
                List.of(2, 0), view.shape().sequences().stream().map(s -> s.actionTypes().size()).toList());
        view.write(terminal);
        assertEquals(terminal, capture(fixture.controller).cursors());
        assertEquals(terminal, read(fixture.controller).cursors());
    }

    @Test void everyScopeMismatchRejectsRestoreBeforeAnyNativeWrite() {
        var original = fixture(20); NativeTransitionGraph.seedFixture(read(original.controller)); var checkpoint = capture(original.controller);
        var target = fixture(20); var before = capture(target.controller);
        for (var scope : List.of(new NativeTimerCheckpoint.Scope(UUID.randomUUID(), SCOPE.entity(), SCOPE.operation(), SCOPE.profile()),
                new NativeTimerCheckpoint.Scope(SCOPE.world(), UUID.randomUUID(), SCOPE.operation(), SCOPE.profile()),
                new NativeTimerCheckpoint.Scope(SCOPE.world(), SCOPE.entity(), UUID.randomUUID(), SCOPE.profile()),
                new NativeTimerCheckpoint.Scope(SCOPE.world(), SCOPE.entity(), SCOPE.operation(), RoleProbeProfile.WOLF_WHITE))) {
            assertThrows(IllegalArgumentException.class, () -> checkpoint.restore(artifact, scope, target.controller));
            assertEquals(before, capture(target.controller));
        }
    }

    @Test void priorityShapeAndAliasChangesRejectRestoreBeforeAnyNativeWrite() {
        var original = fixture(20); NativeTransitionGraph.seedFixture(read(original.controller)); var checkpoint = capture(original.controller);
        var priority = fixture(21);
        var split = fixture(20); // Same action types/lengths, different sharing of the sequence between edges.
        var distinctList = sequence(split.timer, 2);
        var splitController = controller(List.of(entry(sequence(split.timer, 2), 10, 1), entry(distinctList, 10, 2), entry(sequence(split.timer, 1), 20, 1)));
        for (var target : List.of(priority.controller, splitController, controller(List.of()))) {
            var before = capture(target);
            assertThrows(IllegalArgumentException.class, () -> checkpoint.restore(artifact, SCOPE, target));
            assertEquals(before, capture(target));
        }
    }

    @Test void transitionOnlyTimerConsumersAreIncludedAndPriorityChangesAlterTheirLayout() {
        var a = fixture(20); var b = fixture(21);
        var roots = timerRoots(a.controller); var layout = NativeTimerLayout.inspect(artifact, roots, new Timers(new Timer[]{a.timer}));
        assertEquals(5, layout.consumersBySlot().getFirst().size());
        assertTrue(layout.consumersBySlot().getFirst().stream().allMatch(p -> p.startsWith("transition/")));
        assertNotEquals(layout, NativeTimerLayout.inspect(artifact, timerRoots(b.controller), new Timers(new Timer[]{b.timer})));
    }

    @Test void absentAndEmptyControllersAreDistinctAndCannotBeInterchanged() {
        var absent = NativeTransitionCheckpoint.decode(artifact, capture(null).encode()); absent.restore(artifact, SCOPE, null);
        var empty = controller(List.of()); assertTrue(capture(empty).shape().present());
        assertThrows(IllegalArgumentException.class, () -> absent.restore(artifact, SCOPE, empty));
        assertThrows(IllegalArgumentException.class, () -> capture(empty).restore(artifact, SCOPE, null));
    }

    @Test void invalidCursorPayloadsCannotBeConstructedOrDecoded() {
        var fixture = fixture(20); var shape = capture(fixture.controller).shape();
        for (var cursor : List.of(new NativeTransitionGraph.Cursors(Optional.of(999), List.of(0, 0), List.of(0, 0)),
                new NativeTransitionGraph.Cursors(Optional.empty(), List.of(3, 0), List.of(0, 0)),
                new NativeTransitionGraph.Cursors(Optional.empty(), List.of(0, 1), List.of(0, 0)),
                new NativeTransitionGraph.Cursors(Optional.empty(), List.of(0, 0), List.of(-1, 0)),
                new NativeTransitionGraph.Cursors(Optional.empty(), List.of(0, 0), List.of(0, 3)))) {
            assertThrows(IllegalArgumentException.class, () -> new NativeTransitionCheckpoint(SCOPE, shape, cursor));
        }
        var doc = BsonDocument.parse(capture(fixture.controller).encode()); doc.getArray("ActionIndices").set(0, new BsonInt32(999));
        assertThrows(IllegalArgumentException.class, () -> NativeTransitionCheckpoint.decode(artifact, doc.toJson()));
    }

    @Test void closedBoundedPayloadRejectsUnknownFieldsVersionsPinsAndMissingData() {
        var valid = capture(fixture(20).controller).encode();
        for (String key : List.of("Shape", "Operation", "RunningEdge", "HolderIndices", "ServerSha256")) {
            var doc = BsonDocument.parse(valid); doc.remove(key);
            assertThrows(IllegalArgumentException.class, () -> NativeTransitionCheckpoint.decode(artifact, doc.toJson()));
        }
        var version = BsonDocument.parse(valid); version.put("Schema", new BsonInt32(2));
        var pin = BsonDocument.parse(valid); pin.put("ServerSha256", new BsonString("a".repeat(64)));
        var unknown = BsonDocument.parse(valid); unknown.getDocument("Shape").put("Unknown", BsonNull.VALUE);
        for (var doc : List.of(version, pin, unknown)) assertThrows(IllegalArgumentException.class, () -> NativeTransitionCheckpoint.decode(artifact, doc.toJson()));
        for (var value : new String[]{null, "", "{}", "not-json", " ".repeat(NativeTransitionCheckpoint.MAX_BYTES + 1)}) {
            assertThrows(IllegalArgumentException.class, () -> NativeTransitionCheckpoint.decode(artifact, value));
        }
    }

    @Test void checkpointDoesNotRetainMutableNativeListsOrCursorCollections() {
        var fixture = fixture(20); var checkpoint = capture(fixture.controller); String encoded = checkpoint.encode();
        NativeTransitionGraph.seedFixture(read(fixture.controller)); assertEquals(encoded, checkpoint.encode());
        assertThrows(UnsupportedOperationException.class, () -> checkpoint.cursors().actionIndices().set(0, 1));
        assertThrows(UnsupportedOperationException.class, () -> checkpoint.shape().edges().clear());
        assertThrows(UnsupportedOperationException.class, () -> checkpoint.shape().edges().getFirst().branches().clear());
        assertThrows(UnsupportedOperationException.class, () -> checkpoint.shape().sequences().getFirst().actionTypes().clear());
    }

    @Test void foreignRunningPointerAndCorruptNativeCursorAreRejectedWithoutNormalisingThem() throws ReflectiveOperationException {
        var target = fixture(20); var foreign = read(fixture(20).controller).holders().getFirst();
        var running = StateTransitionController.class.getDeclaredField("runningActions"); running.setAccessible(true);
        running.set(target.controller, foreign);
        assertThrows(IllegalArgumentException.class, () -> capture(target.controller));
        assertSame(foreign, running.get(target.controller));
        running.set(target.controller, null);
        var index = ActionList.class.getDeclaredField("actionIndex"); index.setAccessible(true);
        var list = read(target.controller).lists().getFirst(); index.setInt(list, -1);
        assertThrows(IllegalArgumentException.class, () -> capture(target.controller));
        assertEquals(-1, index.getInt(list));
    }

    @Test void oversizedNativeEdgeBranchAndActionGraphsAreRejected() {
        var destinations = java.util.stream.IntStream.rangeClosed(1, 129).toArray();
        var timer = new Timer();
        var edges = controller(List.of(entry(sequence(timer, 1), 0, destinations)));
        assertThrows(IllegalArgumentException.class, () -> read(edges));
        var branches = new ArrayList<BuilderStateTransition.StateTransition>();
        for (int i = 0; i < 17; i++) branches.add(entry(sequence(timer, 1), i, 1));
        var composite = controller(branches);
        assertThrows(IllegalArgumentException.class, () -> read(composite));
        var actions = controller(List.of(entry(sequence(timer, 1025), 0, 1)));
        assertThrows(IllegalArgumentException.class, () -> read(actions));
    }

    private record Fixture(StateTransitionController controller, Timer timer) { }
    private static Fixture fixture(int priority) {
        var timer = new Timer(); var shared = sequence(timer, 2);
        return new Fixture(controller(List.of(entry(shared, 10, 1, 2), entry(sequence(timer, 1), priority, 1))), timer);
    }
    private static ActionList sequence(Timer timer, int count) {
        var actions = new Action[count];
        Arrays.setAll(actions, i -> new ActionTimer(new BuilderActionTimerContinue() {
            @Override public Timer getTimer(BuilderSupport ignored) { return timer; }
        }, null));
        var list = new ActionList(actions); list.setBlocking(true); return list;
    }
    private static BuilderStateTransition.StateTransition entry(ActionList list, int priorityValue, int... to) {
        var edge = new BuilderStateTransitionEdges() {{ fromStateIndices = new int[]{0}; toStateIndices = to; priority = priorityValue; }}.build(support);
        return new BuilderStateTransition() {
            @Override public List<BuilderStateTransitionEdges.StateTransitionEdges> getStateTransitionEdges(BuilderSupport ignored) { return List.of(edge); }
            @Override public ActionList getActionList(BuilderSupport ignored) { return list; }
        }.build(support);
    }
    private static StateTransitionController controller(List<BuilderStateTransition.StateTransition> entries) {
        return new StateTransitionController(new BuilderStateTransitionController() {
            @Override public List<BuilderStateTransition.StateTransition> getStateTransitionEntries(BuilderSupport ignored) { return entries; }
        }, support);
    }
    private static NativeTransitionGraph.View read(StateTransitionController controller) { return NativeTransitionGraph.read(artifact, controller); }
    private static NativeTransitionCheckpoint capture(StateTransitionController controller) { return NativeTransitionCheckpoint.capture(artifact, SCOPE, controller); }
    private static Map<String, IAnnotatedComponent> timerRoots(StateTransitionController controller) {
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", null); roots.put("interaction", null); roots.put("death", null);
        roots.putAll(read(controller).timerRoots()); return roots;
    }
}
