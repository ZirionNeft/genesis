package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.asset.builder.BuilderSupport;
import com.hypixel.hytale.server.npc.corecomponents.ActionWithDelay;
import com.hypixel.hytale.server.npc.corecomponents.utility.ActionTimeout;
import com.hypixel.hytale.server.npc.corecomponents.utility.builders.BuilderActionTimeout;
import com.hypixel.hytale.server.npc.instructions.Action;
import com.hypixel.hytale.server.npc.role.support.EntitySupport;
import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.corecomponents.timer.ActionTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderActionTimerContinue;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import org.bson.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.*;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;

import static org.junit.jupiter.api.Assertions.*;

class NativeActionDelaysTest {
    private static NativeTimerCheckpoint.VerifiedArtifact artifact;
    @BeforeAll static void setup() throws IOException {
        artifact = NativeTimerCheckpoint.verifyArtifact(); NativeActionDelays.verifyAccess(artifact);
    }

    @Test void rawDelayingFlagWithoutEntitySupportRegistrationDoesNotContinue() {
        var source = timeout(5, 5, false, null);
        var support = new EntitySupport();
        source.registerWithSupport(null);
        setMemory(source, 5, true);
        support.registerDelay(source);
        support.tick(0.25f);
        assertEquals(4.75, delay(source));
        var rebuilt = timeout(5, 5, false, null);
        setMemory(rebuilt, delay(source), true);
        var rebuiltSupport = new EntitySupport();
        rebuiltSupport.tick(0.25f);
        assertEquals(4.75, delay(rebuilt));
        rebuiltSupport.registerDelay(rebuilt);
        rebuiltSupport.tick(0.25f);
        assertEquals(4.5, delay(rebuilt));
    }

    @Test void restoredActiveDelayContinuesThroughNativeEntitySupportAndCompletesWithOvershoot() {
        var original = timeout(5, 5, false, null); var sourceSupport = new EntitySupport();
        setMemory(original, 5, true); sourceSupport.registerDelay(original); sourceSupport.tick(0.25f);
        var saved = roundTrip(read(original, sourceSupport).snapshot());
        var rebuilt = timeout(5, 5, false, null); var targetSupport = new EntitySupport();
        var target = read(rebuilt, targetSupport); var registry = target.registry();
        saved.prepareRestore(target).run();
        assertSame(registry, read(rebuilt, targetSupport).registry());
        assertSame(rebuilt, registry.getFirst()); assertNotSame(original, registry.getFirst());
        targetSupport.tick(0.25f); assertEquals(4.5, delay(rebuilt)); assertTrue(rebuilt.isBusy());
        targetSupport.tick(5); assertEquals(-0.5, delay(rebuilt)); assertFalse(rebuilt.isBusy()); assertTrue(registry.isEmpty());
        assertEquals(-0.5, roundTrip(read(rebuilt, targetSupport).snapshot()).memory().getFirst().remaining());
    }

    @Test void preparedButUnstartedDelayIsNotResampledOrRegisteredDuringRestore() {
        var original = timeout(1, 7, true, null); setMemory(original, 4.25, false);
        var saved = roundTrip(read(original, new EntitySupport()).snapshot());
        var rebuilt = timeout(1, 7, true, null); var support = new EntitySupport();
        saved.prepareRestore(read(rebuilt, support)).run(); support.tick(2);
        assertEquals(4.25, delay(rebuilt)); assertFalse(rebuilt.isBusy()); assertTrue(read(rebuilt, support).registry().isEmpty());
    }

    @Test void delayRangeDelayAfterAndWrappedActionChangesRejectBeforeWriting() {
        var original = timeout(1, 5, false, timerAction()); setMemory(original, 3, false);
        var saved = read(original, new EntitySupport()).snapshot();
        for (var changed : List.of(timeout(1, 6, false, timerAction()), timeout(1, 5, true, timerAction()), timeout(1, 5, false, null))) {
            var target = read(changed, new EntitySupport());
            assertThrows(IllegalArgumentException.class, () -> saved.prepareRestore(target));
            assertEquals(0, delay(changed)); assertTrue(target.registry().isEmpty());
        }
    }

    @Test void sharedDelayedWrappersAndWrappedActionAliasesMustKeepTheirPaths() {
        var shared = timeout(1, 5, false, null);
        var snapshot = NativeActionDelays.read(artifact, roots(shared, shared), new EntitySupport()).snapshot();
        assertEquals(1, snapshot.bindings().size()); assertEquals(2, snapshot.bindings().getFirst().paths().size());
        assertThrows(IllegalArgumentException.class, () -> snapshot.prepareRestore(NativeActionDelays.read(artifact,
                roots(timeout(1, 5, false, null), timeout(1, 5, false, null)), new EntitySupport())));
        var child = timerAction();
        var aliases = NativeActionDelays.read(artifact, roots(timeout(1, 5, false, child), timeout(1, 5, false, child)), new EntitySupport()).snapshot();
        assertEquals(2, aliases.bindings().getFirst().childPaths().size());
        assertThrows(IllegalArgumentException.class, () -> aliases.prepareRestore(NativeActionDelays.read(artifact,
                roots(timeout(1, 5, false, timerAction()), timeout(1, 5, false, timerAction())), new EntitySupport())));
    }

    @Test void orderedRegistrationsAreReboundToTargetsIncludingNativePendingRemoval() {
        var first = timeout(5, 5, false, null); var second = timeout(6, 6, false, null); var source = new EntitySupport();
        setMemory(first, 5, true); setMemory(second, 6, true); source.registerDelay(first); source.registerDelay(second);
        // Direct native completion leaves an inactive registration until the support's next tick.
        assertTrue(first.processDelay(6));
        var snapshot = roundTrip(NativeActionDelays.read(artifact, roots(first, second), source).snapshot());
        var a = timeout(5, 5, false, null); var b = timeout(6, 6, false, null); var support = new EntitySupport();
        var target = NativeActionDelays.read(artifact, roots(a, b), support); snapshot.prepareRestore(target).run();
        assertEquals(List.of(a, b), target.registry());
        support.tick(0.5f); assertEquals(List.of(b), target.registry()); assertEquals(-1, delay(a)); assertEquals(5.5, delay(b));
    }

    @Test void unknownUnboundDuplicateOrMissingRegistrationsAreRejected() {
        var action = timeout(5, 5, false, null); var support = new EntitySupport();
        setMemory(action, 2, true);
        assertThrows(IllegalArgumentException.class, () -> read(action, support));
        support.registerDelay(action); support.registerDelay(action);
        assertThrows(IllegalArgumentException.class, () -> read(action, support));
        var other = new EntitySupport(); other.registerDelay(timeout(1, 1, false, null));
        assertThrows(IllegalArgumentException.class, () -> read(action, other));
        assertThrows(IllegalArgumentException.class, () -> NativeActionDelays.read(artifact, roots(null, null), other));
        assertThrows(IllegalArgumentException.class, () -> read(action, null));
        assertThrows(IllegalArgumentException.class, () -> read(action, new EntitySupport() { }));
    }

    @Test void captureIsIndependentAndReadDoesNotConsumeOrAdvanceDelay() {
        var action = timeout(5, 5, false, null); var support = new EntitySupport();
        setMemory(action, 4, true); support.registerDelay(action);
        var snapshot = read(action, support).snapshot(); var encoded = snapshot.bson().toJson();
        assertEquals(encoded, read(action, support).snapshot().bson().toJson()); assertEquals(4, delay(action));
        support.tick(1); assertEquals(encoded, snapshot.bson().toJson());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.registered().clear());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.bindings().getFirst().paths().clear());
        snapshot.bson().getArray("Registered").clear(); assertEquals(encoded, snapshot.bson().toJson());
    }

    @Test void finalRangeArrayValuesAreCopiedAndRevalidatedAgainstTarget() {
        double[] range = {1, 5};
        var action = new ActionTimeout(new BuilderActionTimeout() {
            @Override public double[] getDelayRange(BuilderSupport ignored) { return range; }
            @Override public Action getAction(BuilderSupport ignored) { return null; }
        }, null);
        var support = new EntitySupport(); var snapshot = read(action, support).snapshot();
        range[1] = 6; assertEquals(5, snapshot.bindings().getFirst().maximum());
        assertThrows(IllegalArgumentException.class, () -> snapshot.prepareRestore(read(action, support)));
    }

    @Test void malformedClosedPayloadAndInvalidFiniteMemoryFailBeforeRestore() {
        var action = timeout(5, 5, false, null); setMemory(action, 3, true); var support = new EntitySupport(); support.registerDelay(action);
        var valid = read(action, support).snapshot().bson();
        for (String field : List.of("Graph", "Entries", "Registered")) {
            var bad = BsonDocument.parse(valid.toJson()); bad.remove(field);
            assertThrows(RuntimeException.class, () -> NativeActionDelays.Snapshot.decode(bad));
        }
        var unknown = BsonDocument.parse(valid.toJson()); unknown.getArray("Entries").getFirst().asDocument().put("Unknown", BsonNull.VALUE);
        assertThrows(IllegalArgumentException.class, () -> NativeActionDelays.Snapshot.decode(unknown));
        for (double number : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 0, 6}) {
            var bad = BsonDocument.parse(valid.toJson()); bad.getArray("Entries").getFirst().asDocument().put("Remaining", new BsonDouble(number));
            assertThrows(IllegalArgumentException.class, () -> NativeActionDelays.Snapshot.decode(bad));
        }
        var missing = BsonDocument.parse(valid.toJson()); missing.getArray("Registered").clear();
        assertThrows(IllegalArgumentException.class, () -> NativeActionDelays.Snapshot.decode(missing));
        for (var ids : List.of(List.of(-1), List.of(1), List.of(0, 0))) {
            var bad = BsonDocument.parse(valid.toJson()); bad.put("Registered", new BsonArray(ids.stream().map(BsonInt32::new).toList()));
            assertThrows(IllegalArgumentException.class, () -> NativeActionDelays.Snapshot.decode(bad));
        }
        assertThrows(IllegalArgumentException.class, () -> NativeActionDelays.Snapshot.decode(new BsonDocument("Graph", new BsonString("a".repeat(64)))
                .append("Entries", new BsonArray(Collections.nCopies(1025, valid.getArray("Entries").getFirst()))).append("Registered", new BsonArray())));
    }

    @Test void invalidRangeUnsupportedSubclassAndCorruptTargetMemoryAreRejected() {
        for (double[] range : List.of(new double[]{-1, 5}, new double[]{5, 1}, new double[]{0, Double.POSITIVE_INFINITY})) {
            assertThrows(IllegalArgumentException.class, () -> read(timeout(range[0], range[1], false, null), new EntitySupport()));
        }
        var action = timeout(5, 5, false, null); var support = new EntitySupport(); setMemory(action, Double.NaN, false);
        assertThrows(IllegalArgumentException.class, () -> read(action, support));
        var foreign = new ActionTimeout(new BuilderActionTimeout() {
            @Override public double[] getDelayRange(BuilderSupport ignored) { return new double[]{1, 1}; }
            @Override public Action getAction(BuilderSupport ignored) { return null; }
        }, null) { };
        assertThrows(IllegalArgumentException.class, () -> read(foreign, support));
    }

    @Test void lateDelayBindingFailureLeavesEarlierTimerWritesUntouched() {
        var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); var timers = new Timers(new Timer[]{timer});
        var scope = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
        var savedTimer = NativeTimerCheckpoint.capture(artifact, scope, timers); timer.setValue(4);
        var delayed = timeout(1, 5, false, null); var savedDelay = read(delayed, new EntitySupport()).snapshot();
        var changed = timeout(1, 6, false, null); var targetDelay = read(changed, new EntitySupport());
        assertThrows(IllegalArgumentException.class, () -> NativeAiCheckpoint.applyAfterPreflight(List.of(
                () -> savedTimer.prepareRestore(scope, timers), () -> savedDelay.prepareRestore(targetDelay))));
        assertEquals(4, timer.getValue()); assertEquals(0, delay(changed)); assertTrue(targetDelay.registry().isEmpty());
    }

    private static NativeActionDelays.View read(ActionTimeout action, EntitySupport support) { return NativeActionDelays.read(artifact, roots(action, null), support); }
    private static NativeActionDelays.Snapshot roundTrip(NativeActionDelays.Snapshot snapshot) { return NativeActionDelays.Snapshot.decode(BsonDocument.parse(snapshot.bson().toJson())); }
    private static Map<String, IAnnotatedComponent> roots(IAnnotatedComponent main, IAnnotatedComponent interaction) {
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", main); roots.put("interaction", interaction); roots.put("death", null); return roots;
    }
    private static ActionTimer timerAction() {
        return new ActionTimer(new BuilderActionTimerContinue() { @Override public Timer getTimer(BuilderSupport ignored) { return new Timer(); } }, null);
    }

    static ActionTimeout timeout(double min, double max, boolean after, Action nested) {
        return new ActionTimeout(new BuilderActionTimeout() {
            @Override public double[] getDelayRange(BuilderSupport ignored) { return new double[]{min, max}; }
            @Override public boolean isDelayAfter() { return after; }
            @Override public Action getAction(BuilderSupport ignored) { return nested; }
        }, null);
    }
    static double delay(ActionWithDelay action) { return (double)DELAY.get(action); }
    static void setMemory(ActionWithDelay action, double delay, boolean delaying) { DELAY.set(action, delay); DELAYING.set(action, delaying); }
    private static VarHandle field(String name, Class<?> type) {
        try { return MethodHandles.privateLookupIn(ActionWithDelay.class, MethodHandles.lookup()).findVarHandle(ActionWithDelay.class, name, type); }
        catch (ReflectiveOperationException failure) { throw new ExceptionInInitializerError(failure); }
    }
    private static final VarHandle DELAY = field("delay", double.class), DELAYING = field("isDelaying", boolean.class);
}
