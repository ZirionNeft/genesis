package dev.ifelse.zirion.genesis.persistence.hytale;

import com.hypixel.hytale.server.core.util.BsonUtil;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.GameplayRules;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;
import org.bson.BsonInt32;
import org.bson.BsonString;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class HytaleJournalCrashTest {
    private static final UUID STORE = new UUID(52, 1);
    private static final UUID ACTOR = new UUID(52, 2);
    private static final ContentId KIND = ContentId.parse("test:reservation");
    private static final RulesetVersion FORMAT = new RulesetVersion(KIND, 1);
    private static final ImmutableBytes DATA = new ImmutableBytes(new byte[] {17, -3});

    @TempDir Path directory;

    @ParameterizedTest
    @EnumSource(value = HytaleLedger.Boundary.class, names = {"JOURNAL_PUBLISHED", "HEAD_PUBLISHED"})
    void batchedChangesAndReceiptsCrossCrashBoundaryTogether(HytaleLedger.Boundary boundary) throws Exception {
        var path = directory.resolve(HytaleLedger.FILE);
        HytaleLedger.create(path, STORE).closeAsync().join();
        crashWorker(path, boundary, "batch");
        var reopened = HytaleLedger.open(path, STORE);
        try {
            var reservation = reservation();
            var marker = marker(2);
            boolean published = boundary == HytaleLedger.Boundary.HEAD_PUBLISHED;
            assertTrue(reopened.lookup(marker(1).operation()).join().isPresent());
            assertEquals(published, reopened.lookup(marker.operation()).join().isPresent());
            assertEquals(published, reopened.lookup(reservation.operation()).join().isPresent());
            for (var change : reservation.changes()) {
                assertEquals(published, reopened.read(change.key()).join().isPresent());
            }
            var receipt = reopened.commit(reservation).join();
            assertEquals(receipt, reopened.commit(reservation).join());
            assertEquals(1, reopened.pending(10).join().size());
        } finally { reopened.closeAsync().join(); }
    }

    @ParameterizedTest @EnumSource(HytaleLedger.Boundary.class)
    void processCrashKeepsWholeCommitsAndIdempotentReceipts(HytaleLedger.Boundary boundary) throws Exception {
        var path = directory.resolve(HytaleLedger.FILE);
        var ledger = HytaleLedger.create(path, STORE);
        try {
            if (boundary == HytaleLedger.Boundary.CHECKPOINT_PUBLISHED) {
                for (int i = 1; i <= 128; i++) ledger.commit(marker(i)).join();
            }
        } finally { ledger.closeAsync().join(); }

        crashWorker(path, boundary, "single");

        var attempt = reservation();
        var reopened = HytaleLedger.open(path, STORE);
        try {
            boolean committed = boundary == HytaleLedger.Boundary.HEAD_PUBLISHED;
            assertEquals(committed, reopened.lookup(attempt.operation()).join().isPresent());
            for (var change : attempt.changes()) {
                assertEquals(committed, reopened.read(change.key()).join().isPresent());
            }
            assertEquals(committed ? 1 : 0, reopened.pending(10).join().size());
            if (boundary == HytaleLedger.Boundary.CHECKPOINT_PUBLISHED)
                assertEquals(128, reopened.snapshot().join().operations().size());
            if (boundary == HytaleLedger.Boundary.JOURNAL_PUBLISHED || boundary == HytaleLedger.Boundary.HEAD_STAGED) {
                reopened.commit(marker(5000)).join();
                assertTrue(reopened.lookup(attempt.operation()).join().isEmpty());
            }
            var receipt = reopened.commit(attempt).join();
            assertEquals(receipt, reopened.commit(attempt).join());
            assertEquals(4, receipt.versions().size());
            assertEquals(1, reopened.pending(10).join().size());
        } finally { reopened.closeAsync().join(); }
        var verified = HytaleLedger.open(path, STORE);
        try {
            assertTrue(verified.lookup(attempt.operation()).join().isPresent());
            assertEquals(1, verified.pending(10).join().size());
        } finally { verified.closeAsync().join(); }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(ints = {1, 2})
    void deletingEntireOrPartialTailAfterCheckpointFailsClosed(int segmentsToDelete) throws Exception {
        var path = directory.resolve(HytaleLedger.FILE);
        var store = HytaleLedger.create(path, STORE);
        try {
            for (int i = 1; i <= 130; i++) store.commit(marker(i)).join();
        } finally { store.closeAsync().join(); }
        var head = directory.resolve(HytaleLedger.HEAD);
        byte[] marker = Files.readAllBytes(head);
        for (int i = 130; i > 130 - segmentsToDelete; i--) {
            Files.delete(directory.resolve(HytaleLedger.JOURNAL).resolve(String.format(Locale.ROOT, "%019d.json", i)));
        }
        var error = assertThrows(java.io.IOException.class, () -> HytaleLedger.open(path, STORE));
        assertTrue(error.getMessage().contains("tail is missing"));
        assertArrayEquals(marker, Files.readAllBytes(head));
    }

    @Test void missingCommitMarkerCannotAcceptWritesOrReopenStore() throws Exception {
        var path = directory.resolve(HytaleLedger.FILE);
        var store = HytaleLedger.create(path, STORE);
        try {
            store.commit(marker(1)).join();
            Files.delete(directory.resolve(HytaleLedger.HEAD));
            assertThrows(java.util.concurrent.CompletionException.class, () -> store.commit(marker(2)).join());
        } finally { store.closeAsync().join(); }
        assertThrows(java.io.IOException.class, () -> HytaleLedger.open(path, STORE));
        assertFalse(Files.exists(directory.resolve(HytaleLedger.HEAD)));
    }

    @Test void refusesLegacySnapshot() throws Exception {
        var path = directory.resolve(HytaleLedger.FILE);
        var original = HytaleLedger.create(path, STORE);
        original.closeAsync().join();
        Files.delete(directory.resolve(HytaleLedger.JOURNAL));
        var legacy = BsonUtil.readDocument(path, false).join();
        legacy.remove("Sequence");
        legacy.put("Schema", new BsonInt32(1));
        legacy.put("SHA256", new BsonString(GameplayRules.digest(legacy.getString("Payload").getValue().getBytes(StandardCharsets.UTF_8))));
        BsonUtil.writeDocument(path, legacy, false).join();
        assertThrows(java.io.IOException.class, () -> HytaleLedger.open(path, STORE));
        assertFalse(Files.exists(directory.resolve(HytaleLedger.JOURNAL)));
    }

    @Test void missingMiddleSegmentFailsClosed() throws Exception {
        var path = directory.resolve(HytaleLedger.FILE);
        var upgraded = HytaleLedger.create(path, STORE);
        try {
            upgraded.commit(marker(1)).join();
            upgraded.commit(marker(2)).join();
        } finally { upgraded.closeAsync().join(); }
        var reopened = HytaleLedger.open(path, STORE);
        try { assertEquals(2, reopened.snapshot().join().operations().size()); }
        finally { reopened.closeAsync().join(); }
        Files.delete(directory.resolve(HytaleLedger.JOURNAL).resolve(String.format(Locale.ROOT, "%019d.json", 1)));
        assertThrows(java.io.IOException.class, () -> HytaleLedger.open(path, STORE));
    }

    @Test void missingJournalDuringRuntimeCannotBeRecreatedEvenAtCheckpointBoundary() throws Exception {
        var path = directory.resolve(HytaleLedger.FILE);
        var ledger = HytaleLedger.create(path, STORE);
        try {
            for (int i = 1; i <= 128; i++) ledger.commit(marker(i)).join();
            var journal = directory.resolve(HytaleLedger.JOURNAL);
            var displaced = Files.move(journal, directory.resolve("displaced"));
            byte[] before = Files.readAllBytes(path);
            assertThrows(java.util.concurrent.CompletionException.class, () -> ledger.commit(reservation()).join());
            assertFalse(Files.exists(journal));
            assertArrayEquals(before, Files.readAllBytes(path));
            Files.move(displaced, journal);
            assertThrows(java.util.concurrent.CompletionException.class, () -> ledger.commit(reservation()).join());
        } finally { ledger.closeAsync().join(); }
        var reopened = HytaleLedger.open(path, STORE);
        try {
            assertEquals(128, reopened.snapshot().join().operations().size());
            assertTrue(reopened.lookup(reservation().operation()).join().isEmpty());
        } finally { reopened.closeAsync().join(); }
    }

    @Test void modifiedSegmentFailsClosedWithoutRewritingSource() throws Exception {
        var path = directory.resolve(HytaleLedger.FILE);
        var ledger = HytaleLedger.create(path, STORE);
        try { ledger.commit(reservation()).join(); }
        finally { ledger.closeAsync().join(); }
        var segment = directory.resolve(HytaleLedger.JOURNAL).resolve("0000000000000000001.json");
        var damaged = BsonUtil.readDocument(segment, false).join();
        damaged.put("SHA256", new BsonString("0".repeat(64)));
        BsonUtil.writeDocument(segment, damaged, false).join();
        byte[] before = Files.readAllBytes(segment);
        assertThrows(java.io.IOException.class, () -> HytaleLedger.open(path, STORE));
        assertArrayEquals(before, Files.readAllBytes(segment));
    }

    @Test void missingLastSegmentWhileOpenRefusesFurtherWrites() throws Exception {
        var path = directory.resolve(HytaleLedger.FILE);
        var ledger = HytaleLedger.create(path, STORE);
        try {
            ledger.commit(marker(1)).join();
            Files.delete(directory.resolve(HytaleLedger.JOURNAL).resolve("0000000000000000001.json"));
            assertThrows(java.util.concurrent.CompletionException.class, () -> ledger.commit(marker(2)).join());
            assertFalse(Files.exists(directory.resolve(HytaleLedger.JOURNAL).resolve("0000000000000000002.json")));
        } finally { ledger.closeAsync().join(); }
    }

    public static final class Worker {
        public static void main(String[] args) throws Exception {
            var boundary = HytaleLedger.Boundary.valueOf(args[1]);
            if (args[2].equals("batch")) {
                var firstStaged = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var stages = new AtomicInteger();
                var ledger = HytaleLedger.open(Path.of(args[0]), STORE, point -> {
                    if (point == HytaleLedger.Boundary.JOURNAL_STAGED && stages.incrementAndGet() == 1) {
                        firstStaged.countDown();
                        await(release);
                    }
                    if (point == boundary && stages.get() == 2) Runtime.getRuntime().halt(73);
                });
                var first = ledger.commit(marker(1));
                await(firstStaged);
                var second = ledger.commit(reservation());
                var third = ledger.commit(marker(2));
                release.countDown();
                first.join();
                second.join();
                third.join();
                throw new AssertionError("Batch did not reach crash boundary");
            }
            var ledger = HytaleLedger.open(Path.of(args[0]), STORE, point -> {
                if (point == boundary) Runtime.getRuntime().halt(73);
            });
            ledger.commit(reservation()).join();
        }
    }

    private static void crashWorker(Path path, HytaleLedger.Boundary boundary, String mode) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Djava.util.logging.manager=com.hypixel.hytale.logger.backend.HytaleLogManager",
                "-cp", System.getProperty("genesis.testRuntimeClasspath"), Worker.class.getName(),
                path.toString(), boundary.name(), mode).redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(73, process.exitValue(), () -> readOutput(process));
        } finally { if (process.isAlive()) process.destroyForcibly(); }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Batch fixture timed out");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(error);
        }
    }

    private static Commit marker(int i) {
        return new Commit(new OperationKey(new UUID(53, i), ACTOR, KIND, DATA), List.of(), List.of(), DATA);
    }

    private static Commit reservation() {
        var rows = java.util.stream.LongStream.rangeClosed(1, 4).mapToObj(i ->
                new Change(new Key(KIND, new UUID(54, i)), Optional.empty(), 0, FORMAT, DATA, Optional.empty())).toList();
        return new Commit(new OperationKey(new UUID(55, 1), ACTOR, KIND, DATA), rows,
                List.of(new Event(new UUID(55, 2), KIND, FORMAT, DATA)), DATA);
    }

    private static String readOutput(Process process) {
        try { return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8); }
        catch (java.io.IOException failure) { return failure.toString(); }
    }
}
