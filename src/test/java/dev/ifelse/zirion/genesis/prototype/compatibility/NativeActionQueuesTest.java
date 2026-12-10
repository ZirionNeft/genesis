package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.asset.builder.BuilderSupport;
import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.corecomponents.timer.ActionTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderActionTimerContinue;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderSensorTimer;
import com.hypixel.hytale.server.npc.corecomponents.utility.ActionSequence;
import com.hypixel.hytale.server.npc.corecomponents.utility.builders.BuilderActionSequence;
import com.hypixel.hytale.server.npc.instructions.*;
import com.hypixel.hytale.server.npc.statetransition.StateTransitionController;
import com.hypixel.hytale.server.npc.statetransition.builders.*;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import com.hypixel.hytale.server.npc.util.expression.ExecutionContext;
import org.bson.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class NativeActionQueuesTest {
    private static NativeTimerCheckpoint.VerifiedArtifact artifact;
    private static final NativeTimerCheckpoint.Scope SCOPE = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
    @BeforeAll static void setup() throws IOException { artifact = NativeTimerCheckpoint.verifyArtifact(); }

    @Test void restoredBlockingQueueContinuesTheSecondNativeActionWithoutRepeatingTheFirst() {
        var a = paused(); var b = paused(); var list = list(true, action(a), action(b));
        assertFalse(list.execute(null, null, null, 0, null)); assertFalse(a.isPaused()); assertTrue(b.isPaused());
        var snapshot = copy(read(roots(sequence(list), null)).snapshot()); assertEquals(1, snapshot.queues().getFirst().cursor());
        var x = paused(); var y = paused(); var rebuilt = list(true, action(x), action(y)); var view = read(roots(sequence(rebuilt), null));
        snapshot.prepareRestore(view).run();
        assertTrue(rebuilt.execute(null, null, null, 0, null)); assertTrue(x.isPaused()); assertFalse(y.isPaused());
        assertEquals(2, read(roots(sequence(rebuilt), null)).snapshot().queues().getFirst().cursor());
    }

    @Test void completionPendingAndEmptyListPositionsAreCapturedWithoutConsumingCompletion() {
        var list = list(true, action(paused())); assertTrue(list.execute(null, null, null, 0, null));
        var roots = roots(sequence(list), sequence(ActionList.EMPTY_ACTION_LIST));
        var snapshot = read(roots).snapshot(); assertEquals(List.of(0, 1), snapshot.queues().stream().map(NativeActionQueues.Queue::cursor).toList());
        assertEquals(snapshot, read(roots).snapshot()); assertEquals(snapshot, copy(snapshot));
        assertTrue(list.hasCompletedRun()); // Explicit execution check ONLY in the test; readers never call it.
        assertEquals(0, read(roots).snapshot().queues().getLast().cursor());
        snapshot.prepareRestore(read(roots)).run(); assertEquals(snapshot, read(roots).snapshot());
    }

    @Test void sharedListsAcrossOwnersHaveOneCursorAndSplittingOrMergingAliasesRejectsRestore() {
        var shared = list(false, action(paused()));
        var original = read(roots(sequence(shared), sequence(shared))); NativeActionQueues.seedFixture(original);
        var snapshot = copy(read(roots(sequence(shared), sequence(shared))).snapshot());
        assertEquals(1, snapshot.queues().size()); assertEquals(2, snapshot.queues().getFirst().owners().size());
        var a = list(false, action(paused())); var b = list(false, action(paused()));
        var split = read(roots(sequence(a), sequence(b)));
        assertThrows(IllegalArgumentException.class, () -> snapshot.prepareRestore(split));
        assertThrows(IllegalArgumentException.class, () -> split.snapshot().prepareRestore(original));
        assertEquals(0, read(roots(sequence(a), sequence(b))).snapshot().queues().getFirst().cursor());
        var rebuilt = list(false, action(paused())); var aliased = read(roots(sequence(rebuilt), sequence(rebuilt)));
        snapshot.prepareRestore(aliased).run(); assertEquals(snapshot, read(roots(sequence(rebuilt), sequence(rebuilt))).snapshot());
    }

    @Test void nestedSequenceOwnersAreCapturedAndTargetReferencesArePreserved() {
        var inner = list(false, action(paused())); var outer = list(true, sequence(inner));
        var view = read(roots(sequence(outer), null)); assertEquals(2, view.snapshot().queues().size());
        NativeActionQueues.seedFixture(view); var snapshot = copy(read(roots(sequence(outer), null)).snapshot());
        var targetInner = list(false, action(paused())); var targetOuter = list(true, sequence(targetInner));
        var target = read(roots(sequence(targetOuter), null)); snapshot.prepareRestore(target).run();
        assertSame(targetOuter, target.lists().getFirst()); assertSame(targetInner, target.lists().getLast());
        assertEquals(List.of(1, 1), read(roots(sequence(targetOuter), null)).snapshot().queues().stream().map(NativeActionQueues.Queue::cursor).toList());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.queues().getFirst().owners().clear());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.queues().getFirst().actions().clear());
    }

    @Test void blockingAtomicPathAndChildCountMismatchesAreRejectedBeforeWriting() {
        var source = read(roots(sequence(list(true, action(paused()))), null)); NativeActionQueues.seedFixture(source);
        var checkpoint = read(roots(sequence(source.lists().getFirst()), null)).snapshot();
        var atomic = list(true, action(paused())); atomic.setAtomic(true);
        for (var roots : List.of(roots(sequence(list(false, action(paused()))), null), roots(sequence(atomic), null),
                roots(null, sequence(list(true, action(paused())))), roots(sequence(list(true, action(paused()), action(paused()))), null))) {
            var target = read(roots); var before = target.snapshot();
            assertThrows(IllegalArgumentException.class, () -> checkpoint.prepareRestore(target)); assertEquals(before, read(roots).snapshot());
        }
    }

    @Test void lateQueuePreflightFailureDoesNotWriteAnEarlierValidatedNativeTimer() {
        var timer = paused(); var component = new Timers(new Timer[]{timer}); var memory = NativeTimerCheckpoint.capture(artifact, SCOPE, component); timer.setValue(4);
        var source = read(roots(sequence(list(true, action(paused()))), null)).snapshot();
        var target = read(roots(sequence(list(false, action(paused()))), null));
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                () -> memory.prepareRestore(SCOPE, component), () -> source.prepareRestore(target))));
        assertEquals(4, timer.getValue());
    }

    @Test void listSharedBetweenSequenceAndTransitionKeepsGlobalAliasesAndConsistentPositions() {
        var shared = list(true, action(paused())); var controller = controller(shared);
        var roots = roots(sequence(shared), null); roots.putAll(NativeTransitionGraph.read(artifact, controller).timerRoots());
        var view = read(roots); assertEquals(1, view.snapshot().queues().size()); assertEquals(2, view.snapshot().queues().getFirst().owners().size());
        NativeActionQueues.seedFixture(view); var snapshot = copy(read(roots).snapshot());
        snapshot.validateTransitions(NativeTransitionCheckpoint.capture(artifact, SCOPE, controller));
        var transition = NativeTransitionCheckpoint.capture(artifact, SCOPE, controller);
        var bad = new NativeTransitionCheckpoint(SCOPE, transition.shape(), new NativeTransitionGraph.Cursors(Optional.empty(), List.of(0), List.of(0)));
        assertThrows(IllegalArgumentException.class, () -> snapshot.validateTransitions(bad));
        var separate = roots(sequence(list(true, action(paused()))), null);
        separate.putAll(NativeTransitionGraph.read(artifact, controller).timerRoots());
        assertThrows(IllegalArgumentException.class, () -> snapshot.prepareRestore(read(separate)));
    }

    @Test void malformedPayloadsAndInvalidCursorOrOwnerSetsAreRejected() {
        var snapshot = read(roots(sequence(list(true, action(paused()))), null)).snapshot(); var queue = snapshot.queues().getFirst();
        for (int cursor : new int[]{-1, 2}) {
            assertThrows(IllegalArgumentException.class,
                    () -> new NativeActionQueues.Queue(queue.owners(), true, false, queue.actions(), cursor));
        }
        assertThrows(IllegalArgumentException.class, () -> new NativeActionQueues.Snapshot(snapshot.graph(), List.of(queue, queue)));
        assertThrows(IllegalArgumentException.class, () -> new NativeActionQueues.Snapshot(snapshot.graph(), Collections.nCopies(1025, queue)));
        var doc = snapshot.bson(); doc.getArray("Queues").getFirst().asDocument().put("Unknown", BsonNull.VALUE);
        assertThrows(IllegalArgumentException.class, () -> NativeActionQueues.Snapshot.decode(doc));
        var missing = snapshot.bson(); missing.getArray("Queues").getFirst().asDocument().remove("Cursor");
        assertThrows(RuntimeException.class, () -> NativeActionQueues.Snapshot.decode(missing));
        assertThrows(IllegalArgumentException.class, () -> new NativeActionQueues.Owner("elsewhere/0", ActionSequence.class.getName()));
    }

    @Test void foreignListsAndOwnersAndCorruptCurrentCursorsCannotBeReadAsSupportedQueues() throws Exception {
        var unknownList = new ActionList(new Action[]{action(paused())}) { };
        assertThrows(IllegalArgumentException.class, () -> read(roots(sequence(unknownList), null)));
        var unknownOwner = new ActionSequence(new BuilderActionSequence() {
            @Override public ActionList getActionList(BuilderSupport ignored) { return list(true, action(paused())); }
        }, null) { };
        assertThrows(IllegalArgumentException.class, () -> read(roots(unknownOwner, null)));
        var list = list(true, action(paused())); var index = ActionList.class.getDeclaredField("actionIndex"); index.setAccessible(true); index.setInt(list, -1);
        assertThrows(IllegalArgumentException.class, () -> read(roots(sequence(list), null))); assertEquals(-1, index.getInt(list));
    }

    private static NativeActionQueues.Snapshot copy(NativeActionQueues.Snapshot snapshot) { return NativeActionQueues.Snapshot.decode(BsonDocument.parse(snapshot.bson().toJson())); }
    private static NativeActionQueues.View read(Map<String, IAnnotatedComponent> roots) { return NativeActionQueues.read(artifact, roots); }
    private static Timer paused() { var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); timer.pause(); return timer; }
    private static ActionTimer action(Timer timer) {
        return new ActionTimer(new BuilderActionTimerContinue() { @Override public Timer getTimer(BuilderSupport ignored) { return timer; } }, null);
    }
    private static ActionList list(boolean blocking, Action... actions) { var list = new ActionList(actions); list.setBlocking(blocking); return list; }
    private static ActionSequence sequence(ActionList list) {
        return new ActionSequence(new BuilderActionSequence() { @Override public ActionList getActionList(BuilderSupport ignored) { return list; } }, null);
    }
    private static Map<String, IAnnotatedComponent> roots(IAnnotatedComponent main, IAnnotatedComponent interaction) {
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", main); roots.put("interaction", interaction); roots.put("death", null); return roots;
    }
    private static StateTransitionController controller(ActionList list) {
        var support = new BuilderSupport(null, null, new ExecutionContext(), new BuilderSensorTimer(), null);
        var edge = new BuilderStateTransitionEdges() {{ fromStateIndices = new int[]{0}; toStateIndices = new int[]{1}; }}.build(support);
        var entry = new BuilderStateTransition() {
            @Override public List<BuilderStateTransitionEdges.StateTransitionEdges> getStateTransitionEdges(BuilderSupport ignored) { return List.of(edge); }
            @Override public ActionList getActionList(BuilderSupport ignored) { return list; }
        }.build(support);
        return new StateTransitionController(new BuilderStateTransitionController() {
            @Override public List<BuilderStateTransition.StateTransition> getStateTransitionEntries(BuilderSupport ignored) { return List.of(entry); }
        }, support);
    }
}
