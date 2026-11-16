package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.asset.builder.BuilderSupport;
import com.hypixel.hytale.server.npc.corecomponents.timer.*;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.*;
import com.hypixel.hytale.server.npc.corecomponents.utility.*;
import com.hypixel.hytale.server.npc.corecomponents.utility.builders.*;
import com.hypixel.hytale.server.npc.instructions.BodyMotion;
import com.hypixel.hytale.server.npc.movement.Steering;
import com.hypixel.hytale.server.npc.instructions.HeadMotion;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.util.Timer;
import com.hypixel.hytale.server.npc.role.support.EntitySupport;
import org.bson.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

import static org.junit.jupiter.api.Assertions.*;

class NativeMotionStateTest {
    private static NativeTimerCheckpoint.VerifiedArtifact artifact;
    @BeforeAll static void setup() throws IOException { artifact = NativeTimerCheckpoint.verifyArtifact(); NativeMotionState.verifyAccess(artifact); }

    @Test void nativeSequenceMovesToSecondTimerAndRebuildStartsFromFirst() {
        var first = timer(1, 1, nothing()); var second = timer(4, 4, nothing());
        var source = sequence(false, false, first, second);
        source.activate(null, null, null);
        assertTrue(tick(source, 1.25));
        assertTrue(tick(source, 0.25));
        assertEquals(1, index(source)); assertSame(second, active(source));
        assertEquals(0.25, elapsed(second)); assertEquals(4, ttl(second));
        var rebuilt = sequence(false, false, timer(1, 1, nothing()), timer(4, 4, nothing()));
        rebuilt.activate(null, null, null);
        assertEquals(0, index(rebuilt));
        assertTrue(tick(rebuilt, 0.25));
        assertEquals(0.25, elapsed(second));
    }

    @Test void restoreRebindsSecondStepAndContinuesNativeTimeWithoutActivatingOrReplayingFirst() {
        var first = timer(1, 1, nothing()); var second = timer(4, 4, nothing()); var source = sequence(false, false, first, second);
        source.activate(null, null, null); tick(source, 1.25); tick(source, 0.25);
        var saved = roundTrip(read(source).snapshot());
        var targetFirst = timer(1, 1, nothing()); var targetSecond = timer(4, 4, nothing()); var target = sequence(false, false, targetFirst, targetSecond);
        saved.prepareRestore(read(target)).run();
        assertEquals(1, index(target)); assertSame(targetSecond, active(target)); assertNotSame(second, active(target));
        assertEquals(1.25, elapsed(targetFirst)); assertEquals(0.25, elapsed(targetSecond)); assertEquals(4, ttl(targetSecond));
        assertTrue(tick(target, 0.5)); assertEquals(0.75, elapsed(targetSecond)); assertEquals(1.25, elapsed(targetFirst));
        assertTrue(tick(target, 4)); assertFalse(tick(target, 0)); assertNull(active(target));
        assertTrue(read(target).snapshot().sequenceMemory().getFirst().finished()); assertEquals(4.75, elapsed(targetSecond));
        assertEquals(0.25, elapsed(second));
    }

    @Test void loopedSequenceRestartsThroughNativeCodeOnlyAfterCurrentStepExpires() {
        var source = sequence(true, false, timer(0.25, 0.25, nothing()), timer(1, 1, nothing()));
        source.activate(null, null, null); assertTrue(tick(source, 0.5)); assertTrue(tick(source, 0.5));
        var saved = roundTrip(read(source).snapshot());
        var targetTimer = timer(1, 1, nothing()); var target = sequence(true, false, timer(0.25, 0.25, nothing()), targetTimer);
        saved.prepareRestore(read(target)).run();
        assertTrue(tick(target, 0.75)); assertEquals(1.25, elapsed(targetTimer));
        assertTrue(tick(target, 0.125)); assertEquals(0, index(target));
        assertEquals(0.125, elapsed((MotionTimer<?>)active(target))); assertFalse(read(target).snapshot().sequenceMemory().getFirst().finished());
    }

    @Test void restartOnActivateIsPinnedButRestoreDoesNotInvokeIt() {
        var source = sequence(false, true, timer(1, 1, nothing()), timer(4, 4, nothing()));
        source.activate(null, null, null); tick(source, 1.25); tick(source, 0.25);
        var saved = read(source).snapshot(); var target = sequence(false, true, timer(1, 1, nothing()), timer(4, 4, nothing()));
        saved.prepareRestore(read(target)).run(); assertEquals(1, index(target));
        assertEquals(0.25, elapsed((MotionTimer<?>)active(target)));
        target.activate(null, null, null); assertEquals(0, index(target)); assertEquals(0, elapsed((MotionTimer<?>)active(target)));
        assertThrows(IllegalArgumentException.class, () -> saved.prepareRestore(read(sequence(false, false, timer(1, 1, nothing()), timer(4, 4, nothing())))));
    }

    @Test void deactivatedFinishedAndEmptySequenceStatesRemainDistinct() {
        var source = sequence(false, false, timer(1, 1, nothing())); source.activate(null, null, null); tick(source, 0.5); source.deactivate(null, null, null);
        var inactive = roundTrip(read(source).snapshot()); assertFalse(inactive.sequenceMemory().getFirst().finished());
        var target = sequence(false, false, timer(1, 1, nothing())); target.activate(null, null, null);
        inactive.prepareRestore(read(target)).run(); assertNull(active(target)); assertEquals(0.5, elapsed((MotionTimer<?>)target.getComponent(0)));
        source.activate(null, null, null); tick(source, 1.5); assertFalse(tick(source, 0));
        var terminal = roundTrip(read(source).snapshot()); assertTrue(terminal.sequenceMemory().getFirst().finished());
        terminal.prepareRestore(read(target)).run(); assertNull(active(target)); assertFalse(tick(target, 0));
        var empty = sequence(false, false); assertEquals(0, roundTrip(read(empty).snapshot()).sequenceMemory().getFirst().index());
    }

    @Test void nativeRestartCanKeepAnActivePointerDifferentFromIndexAndItIsNotNormalized() {
        var source = sequence(false, false, timer(1, 1, nothing()), timer(4, 4, nothing()));
        source.activate(null, null, null); tick(source, 1.25); tick(source, 0.25); source.restart();
        assertEquals(0, index(source)); assertSame(source.getComponent(1), active(source));
        var saved = roundTrip(read(source).snapshot()); var target = sequence(false, false, timer(1, 1, nothing()), timer(4, 4, nothing()));
        saved.prepareRestore(read(target)).run(); assertEquals(0, index(target)); assertSame(target.getComponent(1), active(target));
    }

    @Test void bodyAndHeadTimersAndSequencesUseTheSameSelectedMemoryContract() {
        var timer = new HeadMotionTimer(new BuilderHeadMotionTimer() {
            @Override public double[] getTimerRange(BuilderSupport ignored) { return new double[]{2, 2}; }
        }, null, new HeadMotionNothing(new BuilderHeadMotionNothing()));
        var source = headSequence(timer); source.activate(null, null, null);
        assertTrue(source.computeSteering(null, null, null, 0.5, new Steering(), null));
        var targetTimer = new HeadMotionTimer(new BuilderHeadMotionTimer() {
            @Override public double[] getTimerRange(BuilderSupport ignored) { return new double[]{2, 2}; }
        }, null, new HeadMotionNothing(new BuilderHeadMotionNothing()));
        var target = headSequence(targetTimer); roundTrip(read(source).snapshot()).prepareRestore(read(target)).run();
        assertSame(targetTimer, active(target)); assertEquals(0.5, elapsed(targetTimer));
        assertTrue(target.computeSteering(null, null, null, 0.25, new Steering(), null)); assertEquals(0.75, elapsed(targetTimer));
    }

    @Test void hiddenTimerChildIsTraversedByAllCommonReadersIncludingNestedSequences() {
        var outer = timer(5, 5, sequence(false, false, timer(1, 1, nothing()), timer(2, 2, nothing())));
        var roots = roots(outer, null); var view = read(outer);
        assertEquals(3, view.snapshot().timers().size()); assertEquals(1, view.snapshot().sequences().size());
        var report = NativeInstructionInventory.inspect(artifact, roots);
        assertEquals(6, report.objects()); assertEquals(6, report.paths());
        assertEquals(view.snapshot().graph(), report.graph());
        assertEquals(report.graph(), NativeInstructionFlags.read(artifact, roots).snapshot().graph());
        assertEquals(report.graph(), NativeActionQueues.read(artifact, roots).snapshot().graph());
        assertEquals(report.graph(), NativeActionDelays.read(artifact, roots, new EntitySupport()).snapshot().graph());
        assertTrue(report.types().stream().filter(t -> t.type().equals(BodyMotionNothing.class.getName())).flatMap(t -> t.paths().stream()).allMatch(p -> p.startsWith("main/0/")));
    }

    @Test void sharedOwnersWrappedMotionAndDuplicateStepAliasesCannotBeSplit() {
        var shared = timer(1, 1, nothing());
        var snapshot = NativeMotionState.read(artifact, roots(shared, shared)).snapshot(); assertEquals(2, snapshot.timers().getFirst().owner().paths().size());
        assertThrows(IllegalArgumentException.class, () -> snapshot.prepareRestore(NativeMotionState.read(artifact, roots(timer(1, 1, nothing()), timer(1, 1, nothing())))));
        var child = nothing(); var children = NativeMotionState.read(artifact, roots(timer(1, 1, child), timer(1, 1, child))).snapshot();
        assertThrows(IllegalArgumentException.class, () -> children.prepareRestore(NativeMotionState.read(artifact, roots(timer(1, 1, nothing()), timer(1, 1, nothing())))));
        var aliasSequence = sequence(false, false, shared, shared); aliasSequence.activate(null, null, null);
        var aliases = roundTrip(read(aliasSequence).snapshot()); assertEquals(1, aliases.timers().size());
        assertThrows(IllegalArgumentException.class, () -> aliases.prepareRestore(read(sequence(false, false, timer(1, 1, nothing()), timer(1, 1, nothing())))));
        var targetShared = timer(1, 1, nothing()); var target = sequence(false, false, targetShared, targetShared);
        aliases.prepareRestore(read(target)).run(); assertSame(targetShared, active(target));
    }

    @Test void timerParametersSequenceLoopAndStepOrderAreRevalidatedBeforeWrites() {
        var saved = read(sequence(false, false, timer(1, 1, nothing()), timer(2, 2, nothing()))).snapshot();
        for (var target : List.of(sequence(true, false, timer(1, 1, nothing()), timer(2, 2, nothing())),
                sequence(false, false, timer(2, 2, nothing()), timer(1, 1, nothing())), sequence(false, false, timer(1, 1, nothing()), timer(2, 3, nothing())))) {
            assertThrows(IllegalArgumentException.class, () -> saved.prepareRestore(read(target)));
            assertNull(active(target)); assertEquals(0, elapsed((MotionTimer<?>)target.getComponent(0)));
        }
    }

    @Test void captureAndBsonAreIndependentOfLiveValuesAndMutableStepArrays() {
        var first = timer(1, 1, nothing()); var second = timer(2, 2, nothing()); var array = new BodyMotion[]{first, second};
        var source = sequence(false, false, array); source.activate(null, null, null);
        var saved = read(source).snapshot(); var json = saved.bson().toJson(); tick(source, 0.5);
        assertEquals(json, saved.bson().toJson()); assertEquals(saved, roundTrip(saved));
        assertThrows(UnsupportedOperationException.class, () -> saved.sequences().getFirst().steps().clear());
        assertThrows(UnsupportedOperationException.class, () -> saved.timers().getFirst().child().paths().clear());
        saved.bson().getArray("Sequences").clear(); assertEquals(json, saved.bson().toJson());
        array[1] = first; assertThrows(IllegalArgumentException.class, () -> saved.prepareRestore(read(source)));
    }

    @Test void invalidRangesNonfiniteTimesAndUnboundPointersFailClosed() {
        for (double[] range : List.of(new double[]{-1, 1}, new double[]{2, 1}, new double[]{0, Double.POSITIVE_INFINITY})) {
            assertThrows(IllegalArgumentException.class, () -> read(timer(range[0], range[1], nothing())));
        }
        var timer = timer(1, 5, nothing()); assertEquals(0, read(timer).snapshot().timerMemory().getFirst().timeToLive());
        for (double time : new double[]{-1, Double.NaN, Double.POSITIVE_INFINITY}) {
            ELAPSED.set(timer, time); assertThrows(IllegalArgumentException.class, () -> read(timer));
        }
        ELAPSED.set(timer, 1); TTL.set(timer, 0); assertThrows(IllegalArgumentException.class, () -> read(timer));
        ELAPSED.set(timer, 0); TTL.set(timer, 6); assertThrows(IllegalArgumentException.class, () -> read(timer));
        var sequence = sequence(false, false, timer(1, 1, nothing())); ACTIVE.set(sequence, nothing());
        assertThrows(IllegalArgumentException.class, () -> read(sequence));
    }

    @Test void closedBoundedPayloadRejectsInvalidCursorsAndNoncanonicalAliasPointers() {
        var source = sequence(false, false, timer(1, 1, nothing())); var valid = read(source).snapshot().bson();
        for (String field : List.of("Graph", "Timers", "Sequences")) {
            var bad = BsonDocument.parse(valid.toJson()); bad.remove(field); assertThrows(RuntimeException.class, () -> NativeMotionState.Snapshot.decode(bad));
        }
        for (int cursor : List.of(-1, 1)) {
            var bad = BsonDocument.parse(valid.toJson()); bad.getArray("Sequences").getFirst().asDocument().put("Index", new BsonInt32(cursor));
            assertThrows(IllegalArgumentException.class, () -> NativeMotionState.Snapshot.decode(bad));
        }
        for (int pointer : List.of(-2, 1)) {
            var bad = BsonDocument.parse(valid.toJson()); bad.getArray("Sequences").getFirst().asDocument().put("ActiveStep", new BsonInt32(pointer));
            assertThrows(IllegalArgumentException.class, () -> NativeMotionState.Snapshot.decode(bad));
        }
        var finished = BsonDocument.parse(valid.toJson()); var e = finished.getArray("Sequences").getFirst().asDocument(); e.put("Finished", BsonBoolean.TRUE); e.put("ActiveStep", new BsonInt32(0));
        assertThrows(IllegalArgumentException.class, () -> NativeMotionState.Snapshot.decode(finished));
        var unknown = BsonDocument.parse(valid.toJson()); unknown.getArray("Timers").getFirst().asDocument().put("Unknown", BsonNull.VALUE);
        assertThrows(IllegalArgumentException.class, () -> NativeMotionState.Snapshot.decode(unknown));
        var shared = timer(1, 1, nothing()); var aliased = read(sequence(false, false, shared, shared)).snapshot().bson();
        aliased.getArray("Sequences").getFirst().asDocument().put("ActiveStep", new BsonInt32(1));
        assertThrows(IllegalArgumentException.class, () -> NativeMotionState.Snapshot.decode(aliased));
        var tooMany = BsonDocument.parse(valid.toJson()); tooMany.put("Timers", new BsonArray(Collections.nCopies(1025, valid.getArray("Timers").getFirst())));
        assertThrows(IllegalArgumentException.class, () -> NativeMotionState.Snapshot.decode(tooMany));
    }

    @Test void hiddenCyclesNullChildrenAndForeignImplementationsAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> read(timer(1, 1, null)));
        var steps = new BodyMotion[]{nothing()}; var sequence = sequence(false, false, steps); var cyclic = timer(1, 1, sequence); steps[0] = cyclic;
        assertThrows(IllegalArgumentException.class, () -> read(cyclic));
        var foreign = new BodyMotionTimer(new BuilderBodyMotionTimer() {
            @Override public double[] getTimerRange(BuilderSupport ignored) { return new double[]{1, 1}; }
        }, null, nothing()) { };
        assertThrows(IllegalArgumentException.class, () -> read(foreign));
        var foreignChild = new BodyMotionNothing(new BuilderBodyMotionNothing()) { };
        assertThrows(IllegalArgumentException.class, () -> read(timer(1, 1, foreignChild)));
        steps[0] = null; assertThrows(IllegalArgumentException.class, () -> read(sequence));
        var foreignSequence = new BodyMotionSequence(new BuilderBodyMotionSequence() {
            @Override public BodyMotion[] getSteps(BuilderSupport ignored) { return new BodyMotion[]{nothing()}; }
        }, null) {
            @Override public int componentCount() { throw new AssertionError("Foreign traversal must not be invoked"); }
        };
        assertThrows(IllegalArgumentException.class, () -> NativeTimerLayout.inspect(artifact, roots(foreignSequence, null), null));
    }

    @Test void finalMotionPreflightFailureLeavesEarlierTimerAndDelayMemoryUntouched() {
        var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); var timers = new Timers(new Timer[]{timer});
        var scope = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
        var savedTimer = NativeTimerCheckpoint.capture(artifact, scope, timers); timer.setValue(4);
        var delayed = NativeActionDelaysTest.timeout(5, 5, false, null); NativeActionDelaysTest.setMemory(delayed, 3, false);
        var savedDelay = NativeActionDelays.read(artifact, roots(delayed, null), new EntitySupport()).snapshot();
        var targetDelay = NativeActionDelaysTest.timeout(5, 5, false, null);
        var delayView = NativeActionDelays.read(artifact, roots(targetDelay, null), new EntitySupport());
        var savedMotion = read(timer(1, 1, nothing())).snapshot(); var changed = read(timer(2, 2, nothing()));
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                () -> savedTimer.prepareRestore(scope, timers), () -> savedDelay.prepareRestore(delayView), () -> savedMotion.prepareRestore(changed))));
        assertEquals(4, timer.getValue()); assertEquals(0, NativeActionDelaysTest.delay(targetDelay)); assertEquals(0, elapsed(changed.timers().getFirst()));
    }

    private static NativeMotionState.View read(IAnnotatedComponent root) { return NativeMotionState.read(artifact, roots(root, null)); }
    private static NativeMotionState.Snapshot roundTrip(NativeMotionState.Snapshot snapshot) { return NativeMotionState.Snapshot.decode(BsonDocument.parse(snapshot.bson().toJson())); }
    private static Map<String, IAnnotatedComponent> roots(IAnnotatedComponent main, IAnnotatedComponent interaction) {
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", main); roots.put("interaction", interaction); roots.put("death", null); return roots;
    }
    private static HeadMotionSequence headSequence(HeadMotion... motionSteps) {
        return new HeadMotionSequence(new BuilderHeadMotionSequence() {
            @Override public HeadMotion[] getSteps(BuilderSupport ignored) { return motionSteps; }
        }, null);
    }

    static BodyMotionTimer timer(double min, double max, BodyMotion child) {
        return new BodyMotionTimer(new BuilderBodyMotionTimer() {
            @Override public double[] getTimerRange(BuilderSupport ignored) { return new double[]{min, max}; }
        }, null, child);
    }
    static BodyMotionNothing nothing() { return new BodyMotionNothing(new BuilderBodyMotionNothing()); }
    static BodyMotionSequence sequence(boolean shouldLoop, boolean restart, BodyMotion... motionSteps) {
        return new BodyMotionSequence(new BuilderBodyMotionSequence() {
            @Override public BodyMotion[] getSteps(BuilderSupport ignored) { return motionSteps; }
            @Override public boolean isLooped() { return shouldLoop; }
            @Override public boolean isRestartOnActivate() { return restart; }
        }, null);
    }
    static boolean tick(BodyMotion motion, double dt) { return motion.computeSteering(null, null, null, dt, new Steering(), null); }
    static int index(MotionSequence<?> sequence) { return (int)INDEX.get(sequence); }
    static Object active(MotionSequence<?> sequence) { return ACTIVE.get(sequence); }
    static double elapsed(MotionTimer<?> timer) { return (double)ELAPSED.get(timer); }
    static double ttl(MotionTimer<?> timer) { return (double)TTL.get(timer); }
    private static VarHandle field(Class<?> owner, String name, Class<?> type) {
        try { return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findVarHandle(owner, name, type); }
        catch (ReflectiveOperationException failure) { throw new ExceptionInInitializerError(failure); }
    }
    private static final VarHandle INDEX = field(MotionSequence.class, "index", int.class),
            ACTIVE = field(MotionSequence.class, "activeMotion", com.hypixel.hytale.server.npc.instructions.Motion.class),
            ELAPSED = field(MotionTimer.class, "activeTime", double.class), TTL = field(MotionTimer.class, "timeToLive", double.class);
}
