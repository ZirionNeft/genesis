package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.common.thread.ticking.Tickable;
import com.hypixel.hytale.server.npc.asset.builder.BuilderSupport;
import com.hypixel.hytale.server.npc.corecomponents.timer.ActionTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.SensorTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderActionTimerContinue;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderSensorTimer;
import com.hypixel.hytale.server.npc.instructions.ExecutionSupport;
import com.hypixel.hytale.server.npc.util.*;
import com.hypixel.hytale.server.npc.util.Timer;
import com.hypixel.hytale.server.npc.components.Timers;
import org.bson.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class NativeTimerLayoutTest {
    private static NativeTimerCheckpoint.VerifiedArtifact artifact;
    private static final NativeTimerCheckpoint.Scope SCOPE = new NativeTimerCheckpoint.Scope(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
    @BeforeAll static void pinArtifact() throws IOException {
        artifact = NativeTimerCheckpoint.verifyArtifact(); NativeTimerLayout.verifyAccess(artifact);
    }

    @Test void independentNativeConsumersMapToEveryTimerAndIncludeAllThreeRoots() {
        var first = timer(37); var second = timer(38);
        var roots = roots(new Node(sensor(first), action(second)), sensor(first), action(second));
        var layout = inspect(roots, first, second);
        assertEquals(List.of(List.of("interaction", "main/0"), List.of("death", "main/1")), layout.consumersBySlot());
        assertEquals(layout, NativeTimerLayout.decode(layout.bson()));
        assertThrows(UnsupportedOperationException.class, () -> layout.consumersBySlot().add(List.of("main")));
        assertThrows(UnsupportedOperationException.class, () -> layout.consumersBySlot().get(0).add("main/2"));
    }

    @Test void freshObjectsWithTheSameBindingsHaveTheSameLayoutRegardlessOfTimerValues() {
        var a = timer(37); var b = timer(2);
        assertEquals(inspect(roots(new Node(sensor(a)), null, null), a), inspect(roots(new Node(sensor(b)), null, null), b));
    }

    @Test void sameCountButPermutedSlotsCannotOverwriteTheWrongTimer() {
        var a = timer(37); var b = timer(38);
        var source = component(a, b); var roots = roots(new Node(sensor(a), action(b)), null, null);
        var checkpoint = new BoundTimerCheckpoint(NativeTimerLayout.inspect(artifact, roots, source), capture(source));
        a.setValue(1); b.setValue(2);
        var target = component(b, a); var before = capture(target).encode();
        assertThrows(IllegalArgumentException.class, () -> checkpoint.restore(SCOPE,
                NativeTimerLayout.inspect(artifact, roots, target), target));
        assertEquals(before, capture(target).encode());
    }

    @Test void movedConsumersOrChangedNodeTypesAreRejectedBeforeAnyWrite() {
        var timer = timer(37); var source = component(timer);
        var layout = inspect(roots(new Node(sensor(timer)), null, null), timer);
        var checkpoint = new BoundTimerCheckpoint(layout, capture(source)); timer.setValue(4);
        var before = capture(source).encode();
        for (var changed : List.of(roots(new Node(action(timer)), null, null),
                roots(null, new Node(sensor(timer)), null), roots(new Node(new Node(sensor(timer))), null, null))) {
            assertThrows(IllegalArgumentException.class, () -> checkpoint.restore(SCOPE,
                    NativeTimerLayout.inspect(artifact, changed, source), source));
            assertEquals(before, capture(source).encode());
        }
    }

    @Test void boundPayloadRoundTripRestoresNewNativeObjectsWithTheSameConsumerMap() {
        var a = timer(37); var b = timer(38); b.pause();
        var source = component(a, b);
        var checkpoint = new BoundTimerCheckpoint(inspect(roots(new Node(sensor(a), action(b)), null, null), a, b), capture(source));
        var restored = BoundTimerCheckpoint.decode(artifact, checkpoint.encode());
        var x = timer(1); var y = timer(2); var target = component(x, y);
        restored.restore(SCOPE, inspect(roots(new Node(sensor(x), action(y)), null, null), x, y), target);
        assertEquals(capture(source).encode(), capture(target).encode());
        assertSame(x, target.getTimers()[0]); assertSame(y, target.getTimers()[1]); assertTrue(y.isPaused());
    }

    @Test void missingUnreferencedAliasedAndUnknownSlotsAreRejected() {
        var a = timer(1); var b = timer(2); var roots = roots(sensor(a), null, null);
        assertThrows(IllegalArgumentException.class, () -> inspect(roots, b));
        assertThrows(IllegalArgumentException.class, () -> inspect(roots, a, b));
        assertThrows(IllegalArgumentException.class, () -> inspect(roots, a, a));
        assertThrows(IllegalArgumentException.class, () -> NativeTimerLayout.inspect(artifact, roots, null));
        assertThrows(IllegalArgumentException.class, () -> NativeTimerLayout.inspect(artifact, roots, new Timers(new Tickable[]{dt -> { }})));
        assertThrows(IllegalArgumentException.class, () -> NativeTimerLayout.inspect(artifact, Map.of("main", sensor(a)), component(a)));
    }

    @Test void sharedLeafIsRecordedAtEveryPathButCyclesAndOversizedGraphsAreRejected() {
        var a = timer(1); var sensor = sensor(a);
        assertEquals(List.of(List.of("main/0", "main/1")), inspect(roots(new Node(sensor, sensor), null, null), a).consumersBySlot());
        var cycle = new Node(); cycle.children.add(cycle);
        assertThrows(IllegalArgumentException.class, () -> inspect(roots(cycle, null, null)));
        IAnnotatedComponent deep = new Node(); for (int i = 0; i < 130; i++) deep = new Node(deep);
        var deepRoot = deep;
        assertThrows(IllegalArgumentException.class, () -> inspect(roots(deepRoot, null, null)));
        var wide = new Node(); for (int i = 0; i < 4097; i++) wide.children.add(null);
        assertThrows(IllegalArgumentException.class, () -> inspect(roots(wide, null, null)));
    }

    @Test void emptyGraphsAndAbsentComponentsHaveAnExplicitLayout() {
        var roots = roots(null, null, null);
        assertEquals(NativeTimerLayout.inspect(artifact, roots, null), inspect(roots));
        assertEquals(List.of(), inspect(roots).consumersBySlot());
    }

    @Test void metadataCannotDescribeDuplicateInvalidOrUnboundedConsumerPaths() {
        for (var slots : List.of(List.of(List.of("main"), List.of("main")), List.of(List.of("main", "main")),
                List.of(List.<String>of()), List.of(List.of("unknown/0")), List.of(List.of("main/x")), List.of(List.of("main/" + "0".repeat(1024))))) {
            assertThrows(IllegalArgumentException.class, () -> new NativeTimerLayout("a".repeat(64), slots));
        }
        assertThrows(IllegalArgumentException.class, () -> new NativeTimerLayout("unsupported", List.of()));
        var list = new ArrayList<>(List.of("main")); var layout = new NativeTimerLayout("a".repeat(64), List.of(list));
        list.clear(); assertEquals(List.of(List.of("main")), layout.consumersBySlot());
    }

    @Test void incompatibleAndMalformedBoundPayloadsAreRejected() {
        var timer = timer(1); var checkpoint = new BoundTimerCheckpoint(inspect(roots(sensor(timer), null, null), timer), capture(component(timer)));
        var valid = checkpoint.encode();
        for (var field : List.of("Schema", "Layout", "Memory")) {
            var doc = BsonDocument.parse(valid); doc.remove(field);
            assertThrows(IllegalArgumentException.class, () -> BoundTimerCheckpoint.decode(artifact, doc.toJson()));
        }
        var wrongVersion = BsonDocument.parse(valid); wrongVersion.put("Schema", new BsonInt32(2));
        assertThrows(IllegalArgumentException.class, () -> BoundTimerCheckpoint.decode(artifact, wrongVersion.toJson()));
        var unknown = BsonDocument.parse(valid); unknown.getDocument("Layout").put("Unknown", BsonNull.VALUE);
        assertThrows(IllegalArgumentException.class, () -> BoundTimerCheckpoint.decode(artifact, unknown.toJson()));
        var mismatch = BsonDocument.parse(valid); mismatch.getDocument("Layout").put("ConsumersBySlot", new BsonArray());
        assertThrows(IllegalArgumentException.class, () -> BoundTimerCheckpoint.decode(artifact, mismatch.toJson()));
        for (var value : new String[]{null, "{}", "not-json", " ".repeat(BoundTimerCheckpoint.MAX_BYTES + 1)}) {
            assertThrows(IllegalArgumentException.class, () -> BoundTimerCheckpoint.decode(artifact, value));
        }
    }

    private static Timer timer(double value) { var t = new Timer(); t.start(value, value, 12, 80, 2, false); return t; }
    private static Timers component(Timer... timers) { return new Timers(timers); }
    private static NativeTimerCheckpoint capture(Timers timers) { return NativeTimerCheckpoint.capture(artifact, SCOPE, timers); }
    private static NativeTimerLayout inspect(Map<String, IAnnotatedComponent> roots, Timer... timers) {
        return NativeTimerLayout.inspect(artifact, roots, component(timers));
    }
    private static Map<String, IAnnotatedComponent> roots(IAnnotatedComponent main, IAnnotatedComponent interaction, IAnnotatedComponent death) {
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", main); roots.put("interaction", interaction); roots.put("death", death); return roots;
    }
    private static SensorTimer sensor(Timer timer) {
        return new SensorTimer(new BuilderSensorTimer() {
            @Override public Timer getTimer(BuilderSupport support) { return timer; }
            @Override public double[] getRemainingTimeRange(BuilderSupport support) { return new double[]{0, Double.MAX_VALUE}; }
            @Override public Timer.TimerState getTimerState() { return Timer.TimerState.ANY; }
        }, null);
    }
    private static ActionTimer action(Timer timer) {
        return new ActionTimer(new BuilderActionTimerContinue() {
            @Override public Timer getTimer(BuilderSupport support) { return timer; }
        }, null);
    }
    private static class Node implements IAnnotatedComponentCollection {
        final List<IAnnotatedComponent> children = new ArrayList<>();
        Node(IAnnotatedComponent... children) { this.children.addAll(Arrays.asList(children)); }
        @Override public int componentCount() { return children.size(); }
        @Override public IAnnotatedComponent getComponent(int index) { return children.get(index); }
        @Override public void getInfo(ExecutionSupport support, ComponentInfo info) { }
        @Override public void setContext(IAnnotatedComponent parent, int index) { }
        @Override public IAnnotatedComponent getParent() { return null; }
        @Override public int getIndex() { return -1; }
    }
}
