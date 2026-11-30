package dev.ifelse.zirion.genesis.persistence.rocksdb;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class RocksLedgerTest {
    private static final UUID STORE = new UUID(64, 1);
    private static final UUID ACTOR = new UUID(64, 2);
    private static final ContentId KIND = ContentId.parse("test:reservation");
    private static final RulesetVersion FORMAT = new RulesetVersion(KIND, 1);
    private static final ImmutableBytes DATA = new ImmutableBytes(new byte[] {-2, 0, 3});
    @TempDir Path temp;

    @ParameterizedTest
    @EnumSource(RocksLedger.Boundary.class)
    void processExitPreservesWholeReservationAndStableRepeat(RocksLedger.Boundary boundary) throws Exception {
        var path = temp.resolve(RocksLedger.DIRECTORY);
        RocksLedger.create(path, STORE).closeAsync().join();
        crash(path, boundary);
        var saved = reservation(1);
        var reopened = RocksLedger.open(path, STORE);
        try {
            boolean committed = boundary != RocksLedger.Boundary.BEFORE_WRITE;
            assertEquals(committed, reopened.lookup(saved.operation()).join().isPresent());
            for (var change : saved.changes()) assertEquals(committed, reopened.read(change.key()).join().isPresent());
            assertEquals(committed ? 1 : 0, reopened.pending(10).join().size());

            var receipt = reopened.commit(saved).join();
            assertEquals(receipt, reopened.commit(saved).join());
            assertEquals(4, receipt.versions().size());
            assertEquals(saved.events().getFirst(), reopened.pendingAfter(0, Set.of(KIND), 1).join().getFirst().event());
            assertTrue(reopened.pendingAfter(1, Set.of(), 10).join().isEmpty());
            assertTrue(reopened.acknowledge(saved.events().getFirst().id()).join());
        } finally { reopened.closeAsync().join(); }

        var verified = RocksLedger.open(path, STORE);
        try {
            assertEquals(saved.result(), verified.lookup(saved.operation()).join().orElseThrow().result());
            assertTrue(verified.pending(10).join().isEmpty());
            assertTrue(verified.acknowledge(saved.events().getFirst().id()).join());
        } finally { verified.closeAsync().join(); }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void deletingOrTruncatingActiveWalCannotRollBackConfirmedBatch(boolean truncate) throws Exception {
        var path = temp.resolve(RocksLedger.DIRECTORY);
        RocksLedger.create(path, STORE).closeAsync().join();
        crash(path, RocksLedger.Boundary.AFTER_HEAD, true);
        var head = path.resolve(RocksCommitHead.FILE);
        byte[] before = Files.readAllBytes(head);
        var prefix = Files.readAllLines(temp.resolve("wal-prefix"));
        var wal = path.resolve(prefix.getFirst());
        assertTrue(Files.size(wal) > Long.parseLong(prefix.getLast()));
        if (truncate) {
            try (var channel = java.nio.channels.FileChannel.open(wal, StandardOpenOption.WRITE)) {
                channel.truncate(Long.parseLong(prefix.getLast()));
            }
        } else {
            Files.delete(wal);
        }
        var failure = assertThrows(IOException.class, () -> RocksLedger.open(path, STORE));
        assertTrue(failure.getMessage().contains("commit marker does not match"), failure.toString());
        assertArrayEquals(before, Files.readAllBytes(head));
        assertThrows(IOException.class, () -> RocksLedger.open(path, STORE));
    }

    @Test void removalOfUnconfirmedTailDoesNotLosePriorAcknowledgedState() throws Exception {
        var path = temp.resolve(RocksLedger.DIRECTORY);
        RocksLedger.create(path, STORE).closeAsync().join();
        crash(path, RocksLedger.Boundary.AFTER_WRITE, true);
        var prefix = Files.readAllLines(temp.resolve("wal-prefix"));
        try (var channel = java.nio.channels.FileChannel.open(path.resolve(prefix.getFirst()), StandardOpenOption.WRITE)) {
            channel.truncate(Long.parseLong(prefix.getLast()));
        }
        var reopened = RocksLedger.open(path, STORE);
        try {
            assertTrue(reopened.lookup(operation(99)).join().isPresent());
            assertTrue(reopened.lookup(reservation(1).operation()).join().isEmpty());
            assertTrue(reopened.pending(10).join().isEmpty());
        } finally { reopened.closeAsync().join(); }
    }

    @Test void missingOrCorruptMarkerCannotBlessTheContentsOfAnExistingDatabase() throws Exception {
        var path = temp.resolve(RocksLedger.DIRECTORY);
        RocksLedger.create(path, STORE).closeAsync().join();
        var head = path.resolve(RocksCommitHead.FILE);
        Files.writeString(head, Files.readString(head).replace("genesis-rocksdb-head-v1", "broken"));
        assertThrows(IOException.class, () -> RocksLedger.open(path, STORE));
        Files.delete(head);
        assertThrows(IOException.class, () -> RocksLedger.open(path, STORE));
        assertThrows(IOException.class, () -> RocksLedger.migrationSnapshot(path, STORE, true));
        assertTrue(Files.notExists(head));
    }

    @Test void opensMarkerlessV1OnlyForAnExplicitlyVerifiedOfflineMigration() throws Exception {
        var path = temp.resolve(RocksLedger.DIRECTORY);
        try (var store = new RocksStore(path, true)) {
            store.write(batch -> batch.put("meta", ("\"genesis-rocksdb-v1/" + STORE + "\"").getBytes(StandardCharsets.UTF_8)),
                    () -> {}, () -> {});
        }
        assertThrows(IOException.class, () -> RocksLedger.open(path, STORE));
        assertThrows(IOException.class, () -> RocksLedger.migrationSnapshot(path, STORE, false));
        assertEquals(STORE, RocksLedger.migrationSnapshot(path, STORE, true).storeId());
        assertTrue(Files.notExists(path.resolve(RocksCommitHead.FILE)));
    }

    @Test void competingCasAndNpcBindingDoNotPublishLosingReceiptsOrEvents() throws Exception {
        var ledger = RocksLedger.create(temp.resolve(RocksLedger.DIRECTORY), STORE);
        try {
            var key = new Key(KIND, new UUID(66, 1));
            var npc = new NpcIdentity(KIND, new UUID(66, 2), new UUID(66, 3));
            var create = new Change(key, Optional.empty(), 2, FORMAT, DATA, Optional.of(npc));
            ledger.commit(new Commit(operation(1), List.of(create), List.of(), DATA)).join();
            var update = new Change(key, Optional.of(new Version(0, 2)), 3, FORMAT, DATA, Optional.of(npc));
            var winner = new Commit(operation(2), List.of(update), List.of(event(2)), DATA);
            var loser = new Commit(operation(3), List.of(update), List.of(event(3)), DATA);
            var first = ledger.commit(winner);
            var second = ledger.commit(loser);
            first.join();
            conflict(LedgerConflict.Reason.STALE_VERSION, second);
            assertTrue(ledger.lookup(loser.operation()).join().isEmpty());
            assertEquals(List.of(event(2)), ledger.pending(10).join().stream().map(Pending::event).toList());
            assertEquals(new Version(1, 3), ledger.findNpc(npc).join().orElseThrow().version());
            var duplicate = new Change(new Key(KIND, new UUID(66, 4)), Optional.empty(), 0, FORMAT, DATA, Optional.of(npc));
            conflict(LedgerConflict.Reason.NPC_ALREADY_BOUND, ledger.commit(new Commit(operation(4), List.of(duplicate), List.of(), DATA)));
            conflict(LedgerConflict.Reason.PRECONDITION_CHANGED, ledger.commit(new Commit(operation(5), List.of(),
                    List.of(), DATA, Map.of(key, new Version(0, 2)))));
            conflict(LedgerConflict.Reason.PROPOSAL_CHANGED,
                    ledger.commit(new Commit(winner.operation(), winner.changes(), List.of(), DATA)));
        } finally { ledger.closeAsync().join(); }
    }

    @Test void openRejectsMissingStoreAndDifferentIdentity() throws Exception {
        var path = temp.resolve(RocksLedger.DIRECTORY);
        assertThrows(IOException.class, () -> RocksLedger.open(path, STORE));
        assertFalse(Files.exists(path));
        RocksLedger.create(path, STORE).closeAsync().join();
        assertThrows(IOException.class, () -> RocksLedger.open(path, ACTOR));
        assertThrows(IOException.class, () -> RocksLedger.create(path, STORE));
    }

    private static void conflict(LedgerConflict.Reason expected, java.util.concurrent.CompletableFuture<?> request) {
        var failure = assertThrows(CompletionException.class, request::join);
        assertEquals(expected, assertInstanceOf(LedgerConflict.class, failure.getCause()).reason());
    }

    private static Commit reservation(long id) {
        var changes = java.util.stream.LongStream.rangeClosed(1, 4).mapToObj(index -> new Change(
                new Key(KIND, new UUID(63, index)), Optional.empty(), 0, FORMAT, DATA, Optional.empty())).toList();
        return new Commit(operation(id), changes, List.of(event(id)), DATA);
    }

    private static OperationKey operation(long id) { return new OperationKey(new UUID(62, id), ACTOR, KIND, DATA); }
    private static Event event(long id) { return new Event(new UUID(61, id), KIND, FORMAT, DATA); }

    private static void crash(Path path, RocksLedger.Boundary point) throws Exception {
        crash(path, point, false);
    }

    private static void crash(Path path, RocksLedger.Boundary point, boolean preservePrefix) throws Exception {
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Djava.util.logging.manager=com.hypixel.hytale.logger.backend.HytaleLogManager",
                "-cp", System.getProperty("genesis.testRuntimeClasspath"), Worker.class.getName(),
                path.toString(), point.name(), Boolean.toString(preservePrefix)).redirectErrorStream(true).start();
        try {
            assertTrue(process.waitFor(20, TimeUnit.SECONDS));
            assertEquals(73, process.exitValue(), () -> {
                try { return new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8); }
                catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
            });
        } finally { if (process.isAlive()) process.destroyForcibly(); }
    }

    public static final class Worker {
        public static void main(String[] args) throws Exception {
            var point = RocksLedger.Boundary.valueOf(args[1]);
            var path = Path.of(args[0]);
            boolean preservePrefix = Boolean.parseBoolean(args[2]);
            var hits = new AtomicInteger();
            var ledger = RocksLedger.open(path, STORE, boundary -> {
                if (boundary == point && hits.incrementAndGet() == (preservePrefix ? 2 : 1)) Runtime.getRuntime().halt(73);
            });
            if (preservePrefix) {
                ledger.commit(new Commit(operation(99), List.of(), List.of(), DATA)).join();
                try (var files = Files.list(path)) {
                    var wal = files.filter(file -> file.getFileName().toString().matches("[0-9]+\\.log"))
                            .sorted().reduce((previous, next) -> next).orElseThrow();
                    Files.writeString(path.resolveSibling("wal-prefix"), wal.getFileName() + "\n" + Files.size(wal));
                }
            }
            ledger.commit(reservation(1)).join();
            throw new AssertionError("Write did not meet crash boundary");
        }
    }
}
