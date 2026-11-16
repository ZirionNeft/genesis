package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.common.thread.ticking.Tickable;
import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.util.Timer;
import org.bson.*;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class NativeTimerCheckpointTest {
    private static NativeTimerCheckpoint.VerifiedArtifact artifact;
    private static final NativeTimerCheckpoint.Scope SCOPE = new NativeTimerCheckpoint.Scope(
            UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);

    @BeforeAll static void qualifyExactNativeArtifact() throws IOException { artifact = NativeTimerCheckpoint.verifyArtifact(); }

    @Test void nativeCloneSharesMutableTimersButCheckpointDoesNot() {
        var original = fixture();
        var shallow = (Timers)original.clone();
        assertSame(original.getTimers(), shallow.getTimers());
        var snapshot = capture(original);
        var encoded = snapshot.encode();
        ((Timer)original.getTimers()[0]).setValue(3);
        assertEquals(3, ((Timer)shallow.getTimers()[0]).getValue());
        assertEquals(encoded, snapshot.encode());
        assertEquals(java.util.Set.of(0), snapshot.differences(capture(original)));
    }

    @Test void payloadRestoresAllFieldsWithoutReplacingInstructionTimerObjects() {
        var original = fixture();
        var expected = capture(original);
        var decoded = NativeTimerCheckpoint.decode(artifact, expected.encode());
        var target = fixture();
        for (var timer : target.getTimers()) ((Timer)timer).start(2, 2, 1, 9, 1, true);
        var identities = target.getTimers().clone();
        decoded.restore(SCOPE, target);
        assertEquals(expected.encode(), capture(target).encode());
        for (int i = 0; i < identities.length; i++) assertSame(identities[i], target.getTimers()[i]);
        assertFalse(((Timer)target.getTimers()[3]).isInitialised());
        assertTrue(((Timer)target.getTimers()[1]).isPaused());
        assertTrue(((Timer)target.getTimers()[2]).isStopped());
    }

    @Test void restoredRunningPausedStoppedAndUninitialisedTimersFollowNativeTickBehaviour() {
        var control = fixture();
        var restored = fixture();
        capture(control).restore(SCOPE, restored);
        for (float dt : new float[]{0.5f, 1.25f, 20f}) {
            for (var timer : control.getTimers()) timer.tick(dt);
            for (var timer : restored.getTimers()) timer.tick(dt);
            assertEquals(capture(control).encode(), capture(restored).encode());
        }
        assertEquals(38, ((Timer)restored.getTimers()[1]).getValue());
        assertEquals(39, ((Timer)restored.getTimers()[2]).getValue());
    }

    @Test void restartParametersAndRateSurviveThePayloadRoundTrip() {
        var timer = new Timer();
        timer.start(0.5, 0.5, 12, 12, 2, true);
        var source = new Timers(new Tickable[]{timer});
        var targetTimer = new Timer();
        var target = new Timers(new Tickable[]{targetTimer});
        NativeTimerCheckpoint.decode(artifact, capture(source).encode()).restore(SCOPE, target);
        timer.tick(1); targetTimer.tick(1);
        assertEquals(capture(source).encode(), capture(target).encode());
        timer.restart(); targetTimer.restart();
        assertEquals(12, targetTimer.getValue());
        timer.addValue(100); targetTimer.addValue(100);
        assertEquals(capture(source).encode(), capture(target).encode());
    }

    @Test void everyScopeMismatchIsRejectedBeforeMutation() {
        var checkpoint = capture(fixture());
        var target = fixture(); ((Timer)target.getTimers()[0]).setValue(7);
        var before = capture(target).encode();
        for (var scope : new NativeTimerCheckpoint.Scope[]{
                new NativeTimerCheckpoint.Scope(UUID.randomUUID(), SCOPE.entity(), SCOPE.operation(), SCOPE.profile()),
                new NativeTimerCheckpoint.Scope(SCOPE.world(), UUID.randomUUID(), SCOPE.operation(), SCOPE.profile()),
                new NativeTimerCheckpoint.Scope(SCOPE.world(), SCOPE.entity(), UUID.randomUUID(), SCOPE.profile()),
                new NativeTimerCheckpoint.Scope(SCOPE.world(), SCOPE.entity(), SCOPE.operation(), RoleProbeProfile.WOLF_BLACK)}) {
            assertThrows(IllegalArgumentException.class, () -> checkpoint.restore(scope, target));
            assertEquals(before, capture(target).encode());
        }
    }

    @Test void absentAndEmptyComponentsAreDistinctAndRoundTrip() {
        var absent = NativeTimerCheckpoint.decode(artifact, capture(null).encode());
        absent.restore(SCOPE, null);
        var empty = new Timers(new Tickable[0]);
        capture(empty).restore(SCOPE, empty);
        assertThrows(IllegalArgumentException.class, () -> absent.restore(SCOPE, empty));
        assertThrows(IllegalArgumentException.class, () -> capture(empty).restore(SCOPE, null));
    }

    @Test void layoutAndUnknownLastSlotAreRejectedBeforeWritingTheFirstTimer() {
        var target = fixture(); var first = (Timer)target.getTimers()[0]; first.setValue(9);
        var checkpoint = capture(fixture());
        assertThrows(IllegalArgumentException.class, () -> checkpoint.restore(SCOPE, new Timers(new Tickable[]{first})));
        assertEquals(9, first.getValue());
        target.getTimers()[3] = dt -> { };
        assertThrows(IllegalArgumentException.class, () -> checkpoint.restore(SCOPE, target));
        assertEquals(9, first.getValue());
    }

    @Test void subclassesNullSlotsAndAliasedSlotsAreUnsupported() {
        for (var timers : new Timers[]{new Timers(null), new Timers(new Tickable[]{null}),
                new Timers(new Tickable[]{new Timer() { }}), new Timers(new Tickable[0]) { }}) {
            assertThrows(IllegalArgumentException.class, () -> capture(timers));
        }
        var same = new Timer();
        assertThrows(IllegalArgumentException.class, () -> capture(new Timers(new Tickable[]{same, same})));
    }

    @Test void malformedUnknownAndUnpinnedPayloadsAreRejected() {
        var valid = capture(fixture()).encode();
        for (String field : new String[]{"Schema", "ServerSha256", "World", "Entity", "Operation", "SourceRole", "Timers"}) {
            var doc = BsonDocument.parse(valid); doc.remove(field);
            assertThrows(IllegalArgumentException.class, () -> NativeTimerCheckpoint.decode(artifact, doc.toJson()));
        }
        for (String field : new String[]{"Schema", "ServerSha256", "World", "Entity", "Operation", "SourceRole", "Unknown"}) {
            var doc = BsonDocument.parse(valid); doc.put(field, new BsonString("unsupported"));
            assertThrows(IllegalArgumentException.class, () -> NativeTimerCheckpoint.decode(artifact, doc.toJson()));
        }
        var previousRelease = BsonDocument.parse(valid);
        previousRelease.put("ServerSha256", new BsonString("23fad4c8d42b73b4139540bbae26ca0b8a43388f1e07e7b423d616e81834fa79"));
        assertThrows(IllegalArgumentException.class, () -> NativeTimerCheckpoint.decode(artifact, previousRelease.toJson()));
        var wrongSchema = BsonDocument.parse(valid); wrongSchema.put("Schema", new BsonInt32(2));
        assertThrows(IllegalArgumentException.class, () -> NativeTimerCheckpoint.decode(artifact, wrongSchema.toJson()));
        for (var text : new String[]{null, "", "[]", "{}", "not-json", " ".repeat(NativeTimerCheckpoint.MAX_BYTES + 1)}) {
            assertThrows(IllegalArgumentException.class, () -> NativeTimerCheckpoint.decode(artifact, text));
        }
    }

    @Test void invalidTimerMemoryAndExcessiveSlotCountsAreRejected() {
        var valid = capture(fixture()).encode();
        for (var replacement : new BsonValue[]{new BsonString("ANY"), new BsonString("UNKNOWN"), BsonNull.VALUE}) {
            var doc = BsonDocument.parse(valid); doc.getArray("Timers").get(0).asDocument().put("State", replacement);
            assertThrows(IllegalArgumentException.class, () -> NativeTimerCheckpoint.decode(artifact, doc.toJson()));
        }
        var missing = BsonDocument.parse(valid); missing.getArray("Timers").get(0).asDocument().remove("Rate");
        assertThrows(IllegalArgumentException.class, () -> NativeTimerCheckpoint.decode(artifact, missing.toJson()));
        for (double value : new double[]{Double.NaN, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY}) {
            var timer = new Timer(); timer.setRate(value);
            assertThrows(IllegalArgumentException.class, () -> capture(new Timers(new Tickable[]{timer})));
        }
        var many = new Tickable[65]; java.util.Arrays.setAll(many, i -> new Timer());
        assertThrows(IllegalArgumentException.class, () -> capture(new Timers(many)));
        var oversized = BsonDocument.parse(valid); var values = oversized.getArray("Timers");
        var entry = values.get(0); values.clear(); for (int i = 0; i < 65; i++) values.add(entry);
        assertThrows(IllegalArgumentException.class, () -> NativeTimerCheckpoint.decode(artifact, oversized.toJson()));
    }

    @Test void memoryRestoreDoesNotClaimElapsedTimeCompensation() {
        var source = fixture(); var baseline = capture(source);
        source.getTimers()[0].tick(5);
        assertEquals(27, ((Timer)source.getTimers()[0]).getValue());
        baseline.restore(SCOPE, source);
        assertEquals(37, ((Timer)source.getTimers()[0]).getValue());
        assertEquals(baseline.encode(), capture(source).encode());
    }

    private static NativeTimerCheckpoint capture(Timers timers) { return NativeTimerCheckpoint.capture(artifact, SCOPE, timers); }
    private static Timers fixture() {
        var timers = new Tickable[4];
        for (int i = 0; i < 3; i++) {
            var timer = new Timer(); timer.start(37 + i, 37 + i, 12 + i, 12 + i, 2 + i, i % 2 == 0);
            if (i == 1) timer.pause(); if (i == 2) timer.stop(); timers[i] = timer;
        }
        timers[3] = new Timer();
        return new Timers(timers);
    }
}
