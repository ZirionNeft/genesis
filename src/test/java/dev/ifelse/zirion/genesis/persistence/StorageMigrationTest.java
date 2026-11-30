package dev.ifelse.zirion.genesis.persistence;

import com.google.gson.JsonParser;
import dev.ifelse.zirion.genesis.config.CatalogLoader;
import dev.ifelse.zirion.genesis.config.RuntimeBootstrap;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.hytale.HytaleLedger;
import dev.ifelse.zirion.genesis.persistence.rocksdb.RocksLedger;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static dev.ifelse.zirion.genesis.core.config.ServerConfig.Provider.*;
import static org.junit.jupiter.api.Assertions.*;

class StorageMigrationTest {
    private static final ServerConfig.Storage CONFIG = new CatalogLoader()
            .loadBundled(StorageMigrationTest.class.getClassLoader()).defaults().storage();
    private static final Duration TIMEOUT = Duration.ofSeconds(3);
    private static final OperationKey WAL_OPERATION = new OperationKey(new UUID(73, 1), new UUID(73, 2),
            ContentId.parse("test:wal"), new ImmutableBytes(new byte[] {42}));
    @TempDir Path directory;

    @Test void roundTripPreservesOpaqueBytesVersionsNpcBindingsReceiptsAndOutbox() throws Exception {
        var source = source();
        var database = source.resolve(CONFIG.sqlite().file());
        var id = StorageRuntime.read(source.resolve(StorageRuntime.SELECTION)).id();
        var kind = ContentId.parse("test:migration");
        var format = new RulesetVersion(kind, 99);
        var entity = new NpcIdentity(kind, UUID.randomUUID(), UUID.randomUUID());
        var key = new Key(kind, UUID.randomUUID());
        var payload = new ImmutableBytes(new byte[] {-1, 0, 21, 42});
        var actor = UUID.randomUUID();
        var firstEvent = new Event(UUID.randomUUID(), kind, format, payload);
        var secondEvent = new Event(UUID.randomUUID(), kind, format, payload);
        var firstOperation = new OperationKey(UUID.randomUUID(), actor, kind, payload);
        var firstCommit = new Commit(firstOperation,
                List.of(new Change(key, Optional.empty(), 3, format, payload, Optional.of(entity))), List.of(firstEvent), payload);
        Receipt firstReceipt;
        var sqlite = SqliteLedger.open(database, id, CONFIG.sqlite(), TIMEOUT).join();
        try {
            firstReceipt = sqlite.commit(firstCommit).join();
            var secondOperation = new OperationKey(UUID.randomUUID(), actor, kind, payload);
            sqlite.commit(new Commit(secondOperation, List.of(new Change(key, Optional.of(new Version(0, 3)), 7,
                    format, payload, Optional.of(entity))), List.of(secondEvent), payload)).join();
            sqlite.acknowledge(firstEvent.id()).join();
        } finally { sqlite.closeAsync().join(); }
        byte[] originalDatabase = Files.readAllBytes(database);
        byte[] originalPin = Files.readAllBytes(source.resolve(StorageRuntime.SELECTION));

        var nativeDirectory = directory.resolve("migrated-native");
        var snapshot = StorageMigration.migrate(source, nativeDirectory, NATIVE);
        assertArrayEquals(originalDatabase, Files.readAllBytes(database));
        assertArrayEquals(originalPin, Files.readAllBytes(source.resolve(StorageRuntime.SELECTION)));
        assertTrue(Files.notExists(source.resolve(RuntimeBootstrap.CONFIG_FILENAME)));
        var nativeLedger = HytaleLedger.open(nativeDirectory.resolve(HytaleLedger.FILE), id);
        try {
            assertEquals(firstReceipt, nativeLedger.commit(firstCommit).join());
            assertEquals(new Version(1, 7), nativeLedger.findNpc(entity).join().orElseThrow().version());
            assertEquals(payload, nativeLedger.read(key).join().orElseThrow().payload());
            assertEquals(secondEvent, nativeLedger.pending(10).join().getFirst().event());
            assertEquals(1, nativeLedger.pending(10).join().size());
        } finally { nativeLedger.closeAsync().join(); }

        var restored = directory.resolve("restored-sqlite");
        assertEquals(snapshot, StorageMigration.migrate(nativeDirectory, restored, SQLITE));
        var runtimeConfig = RuntimeBootstrap.load(getClass().getClassLoader(), restored.resolve(RuntimeBootstrap.CONFIG_FILENAME)).snapshot().config();
        assertEquals(SQLITE, runtimeConfig.storage().provider());
        var reopened = SqliteLedger.open(restored.resolve(CONFIG.sqlite().file()), id, CONFIG.sqlite(), TIMEOUT).join();
        try {
            assertEquals(snapshot, reopened.snapshot().join());
            assertEquals(firstReceipt, reopened.lookup(firstOperation).join().orElseThrow());
            var thirdEvent = new Event(UUID.randomUUID(), kind, format, payload);
            var third = new OperationKey(UUID.randomUUID(), actor, kind, payload);
            reopened.commit(new Commit(third, List.of(), List.of(thirdEvent), payload, Map.of(key, new Version(1, 7)))).join();
            assertEquals(List.of(2L, 3L), reopened.pending(10).join().stream().map(Pending::sequence).toList());
        } finally { reopened.closeAsync().join(); }
    }

    @Test void refusesLiveSourceAndExistingOrNestedDestination() throws Exception {
        var source = source();
        var existing = Files.createDirectory(directory.resolve("existing"));
        var marker = Files.writeString(existing.resolve("keep"), "unchanged");
        assertThrows(IOException.class, () -> StorageMigration.migrate(source, existing, NATIVE));
        assertEquals("unchanged", Files.readString(marker));
        assertThrows(IOException.class, () -> StorageMigration.migrate(source, source.resolve("inside"), NATIVE));
        var runtime = StorageRuntime.start(source, CONFIG, TIMEOUT);
        try {
            runtime.ready().join();
            var destination = directory.resolve("while-running");
            assertThrows(IOException.class, () -> StorageMigration.migrate(source, destination, NATIVE));
            assertFalse(Files.exists(destination));
        } finally { runtime.closeAsync().join(); }
    }

    @Test void rocksRoundTripsWithBothProvidersAndPreservesSourceAndOutboxIndex() throws Exception {
        var source = source();
        var id = StorageRuntime.read(source.resolve(StorageRuntime.SELECTION)).id();
        var kind = WAL_OPERATION.action();
        var key = new Key(kind, UUID.randomUUID());
        var npc = new NpcIdentity(kind, UUID.randomUUID(), UUID.randomUUID());
        var format = new RulesetVersion(kind, 99);
        var payload = new ImmutableBytes(new byte[] {-1, 0, 3});
        var delivered = new Event(UUID.randomUUID(), kind, format, payload);
        var waiting = new Event(UUID.randomUUID(), kind, format, payload);
        var commit = new Commit(WAL_OPERATION, List.of(new Change(key, Optional.empty(), 7, format, payload,
                Optional.of(npc))), List.of(delivered, waiting), payload);
        var sqlite = SqliteLedger.open(source.resolve(CONFIG.sqlite().file()), id, CONFIG.sqlite(), TIMEOUT).join();
        Receipt original;
        try {
            original = sqlite.commit(commit).join();
            assertTrue(sqlite.acknowledge(delivered.id()).join());
        } finally { sqlite.closeAsync().join(); }

        var rocks = directory.resolve("rocks-from-sqlite");
        var snapshot = StorageMigration.migrate(source, rocks, ROCKSDB);
        var rockFiles = filesAndDigests(rocks);
        var nativeStore = directory.resolve("native-from-rocks");
        assertEquals(snapshot, StorageMigration.migrate(rocks, nativeStore, NATIVE));
        var sqliteStore = directory.resolve("sqlite-from-rocks");
        assertEquals(snapshot, StorageMigration.migrate(rocks, sqliteStore, SQLITE));
        assertEquals(rockFiles, filesAndDigests(rocks));

        var rocksFromNative = directory.resolve("rocks-from-native");
        assertEquals(snapshot, StorageMigration.migrate(nativeStore, rocksFromNative, ROCKSDB));
        for (var target : List.of(rocks, nativeStore, sqliteStore, rocksFromNative)) {
            var raw = Files.readString(target.resolve(RuntimeBootstrap.CONFIG_FILENAME));
            assertFalse(JsonParser.parseString(raw).getAsJsonObject().getAsJsonObject("storage").has("allowExperimental"));
        }
        var catalog = RuntimeBootstrap.load(getClass().getClassLoader(), rocksFromNative.resolve(RuntimeBootstrap.CONFIG_FILENAME));
        assertEquals(ROCKSDB, catalog.snapshot().config().storage().provider());
        var ledger = RocksLedger.open(rocksFromNative.resolve(RocksLedger.DIRECTORY), id);
        try {
            assertEquals(original, ledger.commit(commit).join());
            assertEquals(payload, ledger.findNpc(npc).join().orElseThrow().payload());
            assertEquals(List.of(waiting), ledger.pending(10).join().stream().map(Pending::event).toList());
            var next = new Event(UUID.randomUUID(), kind, format, payload);
            ledger.commit(new Commit(new OperationKey(UUID.randomUUID(), WAL_OPERATION.actor(), kind, payload),
                    List.of(), List.of(next), payload, Map.of(key, new Version(0, 7)))).join();
            assertEquals(List.of(2L, 3L), ledger.pending(10).join().stream().map(Pending::sequence).toList());
        } finally { ledger.closeAsync().join(); }
    }

    private static Map<String, String> filesAndDigests(Path directory) throws IOException {
        var files = new java.util.HashMap<String, String>();
        try (var entries = Files.walk(directory)) {
            for (var entry : entries.filter(Files::isRegularFile).toList()) {
                files.put(directory.relativize(entry).toString(),
                        dev.ifelse.zirion.genesis.core.config.GameplayRules.digest(Files.readAllBytes(entry)));
            }
        }
        return files;
    }

    @Test void corruptSourceCannotPublishReadyDestinationOrChangeBackup() throws Exception {
        var source = source();
        var database = source.resolve(CONFIG.sqlite().file());
        Files.writeString(database, "corrupt");
        var output = directory.resolve("broken-output");
        assertThrows(Exception.class, () -> StorageMigration.migrate(source, output, NATIVE));
        assertEquals("corrupt", Files.readString(database));
        assertFalse(Files.exists(output));
        try (var files = Files.list(directory)) {
            assertEquals(List.of(source), files.toList());
        }
    }

    @Test void migratesCrashWalButRejectsLossOfConfirmedRocksCommit() throws Exception {
        var source = directory.resolve("rocks-source");
        var initialized = StorageMigration.migrate(source(), source, ROCKSDB);
        var worker = process(System.getProperty("genesis.testRuntimeClasspath"), RocksWalWriter.class.getName(),
                source.resolve(RocksLedger.DIRECTORY).toString(), initialized.storeId().toString());
        try {
            assertTrue(worker.waitFor(20, TimeUnit.SECONDS));
            assertEquals(73, worker.exitValue(), () -> readOutput(worker));
        } finally { if (worker.isAlive()) worker.destroyForcibly(); }
        var completeSource = filesAndDigests(source);
        var preserved = directory.resolve("preserved-native");
        var migrated = StorageMigration.migrate(source, preserved, NATIVE);
        assertTrue(migrated.operations().stream().anyMatch(receipt -> receipt.id().equals(WAL_OPERATION.id())));
        assertEquals(completeSource, filesAndDigests(source));
        var reference = snapshotDigest(runCli(packagedClasspath(), 0, "--inspect", preserved.toString()));
        try (var files = Files.list(source.resolve(RocksLedger.DIRECTORY))) {
            var logs = files.filter(path -> path.getFileName().toString().matches("[0-9]+\\.log")).toList();
            assertFalse(logs.isEmpty());
            for (var log : logs) Files.delete(log);
        }
        var before = filesAndDigests(source);
        var destination = directory.resolve("rejected-sqlite");
        var failure = assertThrows(IOException.class, () -> StorageMigration.migrate(source, destination, SQLITE));
        assertTrue(failure.getMessage().contains("commit marker does not match"), failure.toString());
        assertTrue(runCli(packagedClasspath(), 1, source.toString(), destination.toString(), "sqlite", "--expect-sha256", reference)
                .contains("commit marker does not match"));
        assertFalse(Files.exists(destination));
        assertEquals(before, filesAndDigests(source));
    }

    @Test void packagedCliMigratesCommittedWalAfterAbruptProcessExit() throws Exception {
        var source = source();
        var id = StorageRuntime.read(source.resolve(StorageRuntime.SELECTION)).id();
        var database = source.resolve(CONFIG.sqlite().file());
        var worker = process(System.getProperty("genesis.testRuntimeClasspath"), WalWriter.class.getName(),
                database.toString(), id.toString());
        assertTrue(worker.waitFor(20, TimeUnit.SECONDS));
        assertEquals(73, worker.exitValue(), () -> readOutput(worker));
        var wal = database.resolveSibling(database.getFileName() + "-wal");
        byte[] committedWal = Files.readAllBytes(wal);
        assertTrue(committedWal.length > 32);
        byte[] originalDatabase = Files.readAllBytes(database);

        String classpath = packagedClasspath();
        var inspected = runCli(classpath, 0, "--inspect", source.toString());
        assertTrue(inspected.contains("Source sqlite " + id));
        var digest = snapshotDigest(inspected);
        var stale = directory.resolve("stale-result");
        assertTrue(runCli(classpath, 1, source.toString(), stale.toString(), "native", "--expect-sha256", "0".repeat(64))
                .contains("Source snapshot SHA-256 mismatch"));
        assertFalse(Files.exists(stale));
        var destination = directory.resolve("cli-result");
        String output = runCli(classpath, 0, source.toString(), destination.toString(), "native", "--expect-sha256", digest);
        assertTrue(output.contains("Verified"), output);
        assertEquals(digest, snapshotDigest(output));
        assertEquals(digest, snapshotDigest(runCli(classpath, 0, "--inspect", destination.toString())));
        assertArrayEquals(originalDatabase, Files.readAllBytes(database));
        assertArrayEquals(committedWal, Files.readAllBytes(wal));
        var opened = HytaleLedger.open(destination.resolve(HytaleLedger.FILE), id);
        try { assertEquals(WAL_OPERATION.request(), opened.lookup(WAL_OPERATION).join().orElseThrow().result()); }
        finally { opened.closeAsync().join(); }
    }

    private static String packagedClasspath() throws Exception {
        var hytale = Path.of(com.hypixel.hytale.server.core.util.BsonUtil.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return System.getProperty("genesis.pluginJar") + File.pathSeparator + hytale;
    }

    private static String runCli(String classpath, int expectedExit, String... args) throws Exception {
        var migration = process(classpath, StorageMigration.class.getName(), args);
        try {
            assertTrue(migration.waitFor(20, TimeUnit.SECONDS));
            String output = readOutput(migration);
            assertEquals(expectedExit, migration.exitValue(), output);
            return output;
        } finally { if (migration.isAlive()) migration.destroyForcibly(); }
    }

    private static String snapshotDigest(String output) {
        var matcher = java.util.regex.Pattern.compile("(?m)^Snapshot SHA-256: ([0-9a-f]{64})$").matcher(output);
        assertTrue(matcher.find(), output);
        return matcher.group(1);
    }

    public static final class WalWriter {
        public static void main(String[] args) {
            var store = SqliteLedger.open(Path.of(args[0]), UUID.fromString(args[1]), CONFIG.sqlite(), TIMEOUT).join();
            store.commit(new Commit(WAL_OPERATION, List.of(), List.of(), WAL_OPERATION.request())).join();
            Runtime.getRuntime().halt(73);
        }
    }

    public static final class RocksWalWriter {
        public static void main(String[] args) throws IOException {
            var store = RocksLedger.open(Path.of(args[0]), UUID.fromString(args[1]));
            store.commit(new Commit(WAL_OPERATION, List.of(), List.of(), WAL_OPERATION.request())).join();
            Runtime.getRuntime().halt(73);
        }
    }

    private static Process process(String classpath, String main, String... arguments) throws IOException {
        var command = new java.util.ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "--enable-native-access=ALL-UNNAMED", "-Djava.util.logging.manager=com.hypixel.hytale.logger.backend.HytaleLogManager",
                "-cp", classpath, main));
        command.addAll(List.of(arguments));
        return new ProcessBuilder(command).redirectErrorStream(true).start();
    }

    private static String readOutput(Process process) {
        try { return new String(process.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8); }
        catch (IOException failure) { throw new java.io.UncheckedIOException(failure); }
    }

    private Path source() throws Exception {
        var path = Files.createDirectory(directory.resolve("source"));
        var sqlite = new ServerConfig.Storage(SQLITE, CONFIG.requiredConsistency(), CONFIG.failIfUnavailable(),
                CONFIG.nativeStorage(), CONFIG.sqlite(), CONFIG.postgresql(), CONFIG.backup(),
                CONFIG.migration());
        var runtime = StorageRuntime.start(path, sqlite, TIMEOUT);
        try { runtime.ready().join(); } finally { runtime.closeAsync().join(); }
        return path;
    }
}
