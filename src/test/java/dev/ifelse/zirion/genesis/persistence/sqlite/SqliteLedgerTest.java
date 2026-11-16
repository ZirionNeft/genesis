package dev.ifelse.zirion.genesis.persistence.sqlite;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

import static dev.ifelse.zirion.genesis.persistence.sqlite.LedgerFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class SqliteLedgerTest {
    @TempDir Path directory;
    final UUID identity = UUID.randomUUID();
    Path file() { return directory.resolve("ledger.db"); }
    SqliteLedger newLedger() throws Exception { return await(SqliteLedger.create(file(), identity, CONFIG, TIMEOUT)); }
    SqliteLedger open() throws Exception { return await(SqliteLedger.open(file(), identity, CONFIG, TIMEOUT)); }
    static Throwable failed(CompletableFuture<?> future) {
        return assertThrows(ExecutionException.class, () -> future.get(15, TimeUnit.SECONDS)).getCause();
    }
    static void conflict(LedgerConflict.Reason reason, CompletableFuture<?> future) {
        assertEquals(reason, assertInstanceOf(LedgerConflict.class, failed(future)).reason());
    }
    static void close(SqliteLedger ledger) throws Exception { await(ledger.closeAsync()); }

    @Test void bytesFormatsVersionsAndReceiptSurviveCloseReopen() throws Exception {
        var ledger = newLedger(); var body = new ImmutableBytes(new byte[]{0, -1, 0, 127, 10});
        var change = new Change(KEY, Optional.empty(), 8, FORMAT, body, Optional.empty());
        var commit = proposal(UUID.randomUUID(), List.of(change), List.of(event(EVENT)));
        var receipt = await(ledger.commit(commit)); close(ledger);
        ledger = open();
        assertEquals(identity, ledger.storeId()); var row = await(ledger.read(KEY)).orElseThrow();
        assertEquals(body, row.payload()); assertEquals(FORMAT, row.format()); assertEquals(new Version(0, 8), row.version());
        assertEquals(receipt, await(ledger.lookup(commit.operation())).orElseThrow());
        assertEquals(List.of(event(EVENT)), await(ledger.pending(10)).stream().map(Pending::event).toList()); close(ledger);
    }
    @Test void retryReturnsOriginalReceiptEvenAfterAnotherOperationAdvancedTheRecord() throws Exception {
        var ledger = newLedger();
        var first = proposal(UUID.randomUUID(), List.of(create(KEY, "seed/genome fixed")), List.of(event(EVENT)));
        var receipt = await(ledger.commit(first));
        var row = await(ledger.read(KEY)).orElseThrow(); await(ledger.commit(proposal(UUID.randomUUID(), List.of(update(row, "next", 1)), List.of())));
        assertEquals(receipt, await(ledger.commit(first))); assertEquals(receipt, await(ledger.lookup(first.operation())).orElseThrow());
        assertEquals(bytes("next"), await(ledger.read(KEY)).orElseThrow().payload()); assertEquals(1, await(ledger.pending(10)).size()); close(ledger);
    }
    @Test void actorActionRequestAndProposalCannotBeChangedUnderTheSameOperationId() throws Exception {
        var ledger = newLedger(); var first = proposal(UUID.randomUUID(), List.of(create(KEY, "retained")), List.of());
        await(ledger.commit(first)); var key = first.operation();
        for (var changed : List.of(new OperationKey(key.id(), UUID.randomUUID(), key.action(), key.request()),
                new OperationKey(key.id(), key.actor(), ContentId.parse("test:other"), key.request()),
                new OperationKey(key.id(), key.actor(), key.action(), bytes("changed request")))) {
            conflict(LedgerConflict.Reason.OPERATION_ID_COLLISION, ledger.lookup(changed));
        }
        conflict(LedgerConflict.Reason.PROPOSAL_CHANGED, ledger.commit(new Commit(key, first.changes(), first.events(), bytes("different result"))));
        assertEquals(bytes("retained"), await(ledger.read(KEY)).orElseThrow().payload()); close(ledger);
    }
    @Test void concurrentCasAcrossConnectionsHasOneWinner() throws Exception {
        var left = newLedger(); await(left.commit(proposal(UUID.randomUUID(), List.of(create(KEY, "base")), List.of())));
        var right = open(); var row = await(left.read(KEY)).orElseThrow();
        var a = left.commit(proposal(UUID.randomUUID(), List.of(update(row, "left", 1)), List.of()));
        var b = right.commit(proposal(UUID.randomUUID(), List.of(update(row, "right", 1)), List.of()));
        int won = 0;
        for (var future : List.of(a, b)) { try { await(future); won++; } catch (ExecutionException failure) { assertEquals(LedgerConflict.Reason.STALE_VERSION, assertInstanceOf(LedgerConflict.class, failure.getCause()).reason()); } }
        assertEquals(1, won); assertEquals(new Version(1, 1), await(left.read(KEY)).orElseThrow().version()); close(left); close(right);
    }
    @Test void staleSecondRecordRollsBackEarlierWriteJournalAndOutbox() throws Exception {
        var ledger = newLedger(); var other = new Key(KEY.kind(), UUID.randomUUID());
        await(ledger.commit(proposal(UUID.randomUUID(), List.of(create(other, "existing")), List.of())));
        var commit = proposal(UUID.randomUUID(), List.of(create(KEY, "must rollback"), create(other, "collision")), List.of(event(EVENT)));
        conflict(LedgerConflict.Reason.STALE_VERSION, ledger.commit(commit));
        assertTrue(await(ledger.read(KEY)).isEmpty()); assertTrue(await(ledger.lookup(commit.operation())).isEmpty()); assertTrue(await(ledger.pending(10)).isEmpty()); close(ledger);
    }
    @Test void npcBindingIsUniqueAndCannotBeReboundOrDropped() throws Exception {
        var ledger = newLedger(); var npc = new NpcIdentity(ContentId.parse("test:provider"), UUID.randomUUID(), UUID.randomUUID());
        assertTrue(await(ledger.findNpc(npc)).isEmpty());
        var initial = new Change(KEY, Optional.empty(), 0, FORMAT, bytes("candidate"), Optional.of(npc));
        await(ledger.commit(proposal(UUID.randomUUID(), List.of(initial), List.of())));
        var duplicate = new Change(new Key(KEY.kind(), UUID.randomUUID()), Optional.empty(), 0, FORMAT, bytes("second genome"), Optional.of(npc));
        conflict(LedgerConflict.Reason.NPC_ALREADY_BOUND, ledger.commit(proposal(UUID.randomUUID(), List.of(duplicate), List.of())));
        assertTrue(await(ledger.read(duplicate.key())).isEmpty());
        var row = await(ledger.read(KEY)).orElseThrow();
        assertEquals(row, await(ledger.findNpc(npc)).orElseThrow());
        conflict(LedgerConflict.Reason.NPC_BINDING_CHANGED, ledger.commit(proposal(UUID.randomUUID(), List.of(new Change(KEY, Optional.of(row.version()), 0, FORMAT, bytes("x"), Optional.empty())), List.of())));
        close(ledger);
    }
    @Test void simultaneousFirstObservationCanBindNpcOnlyOnce() throws Exception {
        var left = newLedger(); var right = open();
        var npc = new NpcIdentity(ContentId.parse("test:provider"), UUID.randomUUID(), UUID.randomUUID());
        var one = new Change(KEY, Optional.empty(), 0, FORMAT, bytes("first seed"), Optional.of(npc));
        var two = new Change(new Key(KEY.kind(), UUID.randomUUID()), Optional.empty(), 0, FORMAT, bytes("other seed"), Optional.of(npc));
        var a = proposal(UUID.randomUUID(), List.of(one), List.of(event(UUID.randomUUID())));
        var b = proposal(UUID.randomUUID(), List.of(two), List.of(event(UUID.randomUUID())));
        var futures = List.of(left.commit(a), right.commit(b)); int won = 0;
        for (var future : futures) {
            try { await(future); won++; } catch (ExecutionException failure) {
                assertEquals(LedgerConflict.Reason.NPC_ALREADY_BOUND, assertInstanceOf(LedgerConflict.class, failure.getCause()).reason());
            }
        }
        assertEquals(1, won);
        assertEquals(1, (await(left.read(one.key())).isPresent() ? 1 : 0) + (await(left.read(two.key())).isPresent() ? 1 : 0));
        assertEquals(1, (await(left.lookup(a.operation())).isPresent() ? 1 : 0) + (await(left.lookup(b.operation())).isPresent() ? 1 : 0));
        assertEquals(1, await(left.pending(10)).size());
        var winner = await(right.findNpc(npc)).orElseThrow(); assertEquals(Optional.of(npc), winner.npc());
        assertEquals(winner, await(left.read(winner.key())).orElseThrow());
        close(left); close(right);
    }
    @Test void epochChangesAreCasProtectedAndCannotMoveBackwards() throws Exception {
        var ledger = newLedger(); await(ledger.commit(proposal(UUID.randomUUID(), List.of(create(KEY, "base")), List.of())));
        var first = await(ledger.read(KEY)).orElseThrow(); await(ledger.commit(proposal(UUID.randomUUID(), List.of(update(first, "active", 4)), List.of())));
        conflict(LedgerConflict.Reason.STALE_VERSION, ledger.commit(proposal(UUID.randomUUID(), List.of(update(first, "stale", 0)), List.of())));
        var current = await(ledger.read(KEY)).orElseThrow(); assertThrows(IllegalArgumentException.class, () -> update(current, "back", 3)); close(ledger);
    }
    @Test void outboxConstraintFailureRollsBackStateAndOperation() throws Exception {
        var ledger = newLedger(); await(ledger.commit(proposal(UUID.randomUUID(), List.of(create(KEY, "before")), List.of(event(EVENT)))));
        var row = await(ledger.read(KEY)).orElseThrow(); var bad = proposal(UUID.randomUUID(), List.of(update(row, "bad", 1)), List.of(event(EVENT)));
        assertInstanceOf(SQLException.class, failed(ledger.commit(bad))); assertEquals(row, await(ledger.read(KEY)).orElseThrow());
        assertTrue(await(ledger.lookup(bad.operation())).isEmpty()); assertEquals(1, await(ledger.pending(10)).size()); close(ledger);
    }
    @Test void outboxReadIsRepeatableAndAckSurvivesRestart() throws Exception {
        var ledger = newLedger(); var second = UUID.randomUUID();
        await(ledger.commit(proposal(UUID.randomUUID(), List.of(), List.of(event(EVENT), event(second)))));
        var firstPage = await(ledger.pending(1)); assertEquals(firstPage, await(ledger.pending(1)));
        assertEquals(EVENT, firstPage.getFirst().event().id()); assertTrue(await(ledger.acknowledge(EVENT))); assertTrue(await(ledger.acknowledge(EVENT)));
        assertFalse(await(ledger.acknowledge(UUID.randomUUID()))); close(ledger); ledger = open();
        assertEquals(List.of(second), await(ledger.pending(10)).stream().map(p -> p.event().id()).toList()); close(ledger);
    }
    @Test void missingEmptyCorruptForeignOrWrongIdentityNeverCreatesAnEmptyReplacement() throws Exception {
        assertNotNull(failed(SqliteLedger.open(file(), identity, CONFIG, TIMEOUT))); assertFalse(Files.exists(file()));
        Files.write(file(), new byte[0]); assertNotNull(failed(SqliteLedger.open(file(), identity, CONFIG, TIMEOUT))); assertEquals(0, Files.size(file()));
        Files.writeString(file(), "not a database"); byte[] bad = Files.readAllBytes(file());
        assertNotNull(failed(SqliteLedger.open(file(), identity, CONFIG, TIMEOUT))); assertArrayEquals(bad, Files.readAllBytes(file()));
        assertNotNull(failed(SqliteLedger.create(file(), identity, CONFIG, TIMEOUT))); assertArrayEquals(bad, Files.readAllBytes(file()));
        Files.delete(file());
        try (var connection = new org.sqlite.JDBC().connect("jdbc:sqlite:" + file(), new Properties()); var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE unrelated_data (value TEXT)"); statement.execute("INSERT INTO unrelated_data VALUES ('preserve')");
        }
        byte[] foreign = Files.readAllBytes(file());
        assertInstanceOf(SQLException.class, failed(SqliteLedger.open(file(), identity, CONFIG, TIMEOUT))); assertArrayEquals(foreign, Files.readAllBytes(file()));
        Files.delete(file()); var ledger = newLedger(); close(ledger);
        assertNotNull(failed(SqliteLedger.open(file(), UUID.randomUUID(), CONFIG, TIMEOUT)));
        ledger = open(); assertEquals(identity, ledger.storeId()); close(ledger);
    }
    @Test void busyDatabaseFailsWithoutFallbackAndCanRetryAfterWriterReleasesIt() throws Exception {
        var ledger = newLedger(); close(ledger);
        ledger = await(SqliteLedger.open(file(), identity, CONFIG, java.time.Duration.ofMillis(100)));
        var proposal = proposal(UUID.randomUUID(), List.of(create(KEY, "retry once")), List.of(event(EVENT)));
        try (var blocker = new org.sqlite.JDBC().connect("jdbc:sqlite:" + file(), new Properties()); var statement = blocker.createStatement()) {
            statement.execute("BEGIN IMMEDIATE");
            assertInstanceOf(SQLException.class, failed(ledger.commit(proposal)));
            assertTrue(await(ledger.read(KEY)).isEmpty()); assertTrue(await(ledger.lookup(proposal.operation())).isEmpty());
            assertTrue(await(ledger.pending(10)).isEmpty()); statement.execute("ROLLBACK");
        }
        await(ledger.commit(proposal)); assertEquals(bytes("retry once"), await(ledger.read(KEY)).orElseThrow().payload()); close(ledger);
    }
    @Test void unknownSchemaIsRejectedWithoutMigrationOrReset() throws Exception {
        var ledger = newLedger(); await(ledger.commit(proposal(UUID.randomUUID(), List.of(create(KEY, "unchanged")), List.of()))); close(ledger);
        try (var connection = new org.sqlite.JDBC().connect("jdbc:sqlite:" + file(), new Properties()); var statement = connection.createStatement()) { statement.execute("PRAGMA user_version=999"); }
        byte[] before = Files.readAllBytes(file()); assertInstanceOf(SQLException.class, failed(SqliteLedger.open(file(), identity, CONFIG, TIMEOUT)));
        assertArrayEquals(before, Files.readAllBytes(file()));
    }
    @Test void cancellationIsNotRollbackAndCloseDrainsAcceptedWorkWithoutBlockingCaller() throws Exception {
        var ledger = newLedger(); close(ledger);
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1);
        ledger = await(SqliteLedger.open(file(), identity, CONFIG, TIMEOUT, point -> {
            if (point == SqliteLedger.Boundary.AFTER_STATE) { entered.countDown(); try { if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("release missing"); } catch (InterruptedException failure) { throw new RuntimeException(failure); } }
        }));
        var commit = proposal(UUID.randomUUID(), List.of(create(KEY, "accepted")), List.of()); var future = ledger.commit(commit);
        assertTrue(entered.await(5, TimeUnit.SECONDS)); future.cancel(false);
        var closed = ledger.closeAsync(); assertFalse(closed.isDone()); assertSame(closed, ledger.closeAsync());
        assertInstanceOf(IllegalStateException.class, failed(ledger.read(KEY))); release.countDown(); await(closed);
        ledger = open(); assertTrue(await(ledger.lookup(commit.operation())).isPresent()); assertEquals(bytes("accepted"), await(ledger.read(KEY)).orElseThrow().payload()); close(ledger);
    }
    @Test void workerPerformsIoAndFailureRollsBackWithoutPoisoningNextTransaction() throws Exception {
        var ledger = newLedger(); close(ledger); var observed = new AtomicReference<String>();
        ledger = await(SqliteLedger.open(file(), identity, CONFIG, TIMEOUT, point -> { observed.set(Thread.currentThread().getName()); if (point == SqliteLedger.Boundary.AFTER_STATE) throw new IllegalStateException("injected"); }));
        var failed = proposal(UUID.randomUUID(), List.of(create(KEY, "rollback")), List.of()); assertInstanceOf(IllegalStateException.class, failed(ledger.commit(failed)));
        assertEquals("genesis-sqlite", observed.get()); assertTrue(await(ledger.read(KEY)).isEmpty()); close(ledger);
        ledger = open(); await(ledger.commit(failed)); assertEquals(bytes("rollback"), await(ledger.read(KEY)).orElseThrow().payload()); close(ledger);
    }
    @ParameterizedTest @EnumSource(SqliteLedger.Boundary.class)
    void abruptProcessTerminationHasAnAtomicRecoverableResult(SqliteLedger.Boundary boundary) throws Exception {
        var ledger = newLedger(); await(ledger.commit(proposal(UUID.randomUUID(), List.of(create(KEY, "before")), List.of()))); close(ledger);
        var output = directory.resolve("child.log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "--enable-native-access=ALL-UNNAMED",
                "-cp", System.getProperty("genesis.testRuntimeClasspath"), LedgerCrashWorker.class.getName(), file().toString(), identity.toString(), boundary.name())
                .redirectErrorStream(true).redirectOutput(output.toFile()).start();
        try { assertTrue(process.waitFor(15, TimeUnit.SECONDS), "child timed out"); assertEquals(73, process.exitValue(), () -> readLog(output)); }
        finally { if (process.isAlive()) process.destroyForcibly(); }
        ledger = open(); boolean committed = boundary == SqliteLedger.Boundary.AFTER_COMMIT;
        assertEquals(bytes(committed ? "after" : "before"), await(ledger.read(KEY)).orElseThrow().payload());
        assertEquals(committed, await(ledger.lookup(operation(CRASH_OP))).isPresent()); assertEquals(committed ? 1 : 0, await(ledger.pending(10)).size());
        await(ledger.commit(crashProposal())); assertEquals(new Version(1, 1), await(ledger.read(KEY)).orElseThrow().version()); assertEquals(1, await(ledger.pending(10)).size()); close(ledger);
    }
    private static String readLog(Path path) { try { return Files.readString(path); } catch (Exception failure) { return failure.toString(); } }
}
