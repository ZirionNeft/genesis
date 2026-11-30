package dev.ifelse.zirion.genesis.persistence;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import dev.ifelse.zirion.genesis.config.ConfigLoader;
import dev.ifelse.zirion.genesis.config.ConfigurationRuntime;
import dev.ifelse.zirion.genesis.config.RuntimeBootstrap;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.persistence.hytale.HytaleLedger;
import dev.ifelse.zirion.genesis.persistence.rocksdb.RocksLedger;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Locale;
import java.util.UUID;

/** Offline copy and verify. The source remains the backup and the operator controls cutover. */
public final class StorageMigration {
    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private static final String CONFIG = RuntimeBootstrap.CONFIG_FILENAME;

    private StorageMigration() {}

    public static void main(String[] args) {
        if (args.length == 1 && args[0].equals("--help")) {
            usage(System.out);
            return;
        }
        boolean inspect = args.length == 2 && args[0].equals("--inspect");
        boolean migrate = args.length == 3 && !args[0].equals("--inspect");
        boolean compare = args.length == 5 && args[3].equals("--expect-sha256") && !args[0].equals("--inspect");
        if (!inspect && !migrate && !compare) {
            usage(System.err);
            System.exit(2);
            return;
        }
        try {
            // The standalone JVM has no Hytale server bootstrap to install its logger.
            if (System.getProperty("java.util.logging.manager") == null)
                System.setProperty("java.util.logging.manager", "com.hypixel.hytale.logger.backend.HytaleLogManager");
            if (inspect) {
                withSource(Path.of(args[1]), source -> {
                    var snapshot = readSource(source, null, false);
                    System.out.printf("Source %s %s: %d records, %d receipts, %d outbox events.%n",
                            source.pin().provider().name().toLowerCase(Locale.ROOT), snapshot.storeId(),
                            snapshot.rows().size(), snapshot.operations().size(), snapshot.events().size());
                    printDigest(snapshot);
                    return null;
                });
                return;
            }
            var destination = Path.of(args[1]).toAbsolutePath().normalize();
            var snapshot = migrate(Path.of(args[0]), destination, target(args[2]), compare ? args[4] : null);
            System.out.printf("Verified %s: %d records, %d receipts, %d outbox events.%n",
                    destination, snapshot.rows().size(), snapshot.operations().size(), snapshot.events().size());
            printDigest(snapshot);
            System.out.println("Keep the source directory as a backup. Activate the destination with the server stopped.");
        } catch (Exception | LinkageError failure) {
            Throwable reason = failure instanceof java.util.concurrent.CompletionException && failure.getCause() != null
                    ? failure.getCause() : failure;
            System.err.println("Migration failed: " + reason.getMessage());
            System.exit(1);
        }
    }

    private static void usage(java.io.PrintStream output) {
        output.println("Usage: StorageMigration <source-data-directory> <new-data-directory> <native|sqlite|rocksdb> [--expect-sha256 <hex>]");
        output.println("       StorageMigration --inspect <source-data-directory>");
        output.println("Stop the server before inspecting or migrating. Save the SHA-256 from a known-good source to verify a later copy.");
    }

    private static ServerConfig.Provider target(String value) {
        return switch (value) {
            case "native" -> ServerConfig.Provider.NATIVE;
            case "sqlite" -> ServerConfig.Provider.SQLITE;
            case "rocksdb" -> ServerConfig.Provider.ROCKSDB;
            default -> throw new IllegalArgumentException("Destination provider must be native, sqlite or rocksdb");
        };
    }

    public static LedgerSnapshot migrate(Path source, Path destination, ServerConfig.Provider provider) throws IOException {
        return migrate(source, destination, provider, null);
    }

    private static LedgerSnapshot migrate(Path source, Path destination, ServerConfig.Provider provider, String expected) throws IOException {
        if (provider != ServerConfig.Provider.NATIVE && provider != ServerConfig.Provider.SQLITE
                && provider != ServerConfig.Provider.ROCKSDB)
            throw new IllegalArgumentException("Destination provider must be native, sqlite or rocksdb");
        if (expected != null && !expected.matches("[0-9a-fA-F]{64}"))
            throw new IllegalArgumentException("Expected SHA-256 must contain 64 hexadecimal digits");
        var requested = destination.toAbsolutePath().normalize();
        if (requested.getParent() == null) throw new IOException("Destination must be a new data directory");
        var targetParent = requested.getParent().toRealPath();
        var targetDirectory = targetParent.resolve(requested.getFileName());

        return withSource(source, opened -> {
            if (targetDirectory.startsWith(opened.directory()))
                throw new IOException("Destination must be outside the source directory");
            if (Files.exists(targetDirectory, LinkOption.NOFOLLOW_LINKS))
                throw new FileAlreadyExistsException(targetDirectory.toString());
            var pin = opened.pin();
            if (pin.provider() == provider) throw new IOException("Source must use a different provider");
            var storage = opened.config().config().storage();
            String targetLocator = StorageRuntime.locator(storage, provider);
            if (provider == ServerConfig.Provider.SQLITE && java.util.Set.of(CONFIG, StorageRuntime.LOCK, StorageRuntime.SELECTION,
                    HytaleLedger.FILE, HytaleLedger.JOURNAL, HytaleLedger.FILE + ".pending", HytaleLedger.FILE + ".pending.tmp",
                    HytaleLedger.HEAD, HytaleLedger.HEAD + ".pending", HytaleLedger.HEAD + ".pending.tmp", RocksLedger.DIRECTORY).contains(targetLocator))
                throw new IOException("Reserved SQLite filename");
            byte[] configBytes = targetConfig(opened.config(), opened.configFile(), provider);
            var snapshot = readSource(opened, targetParent, expected != null);
            if (expected != null) {
                var actual = fingerprint(snapshot);
                if (!expected.equalsIgnoreCase(actual))
                    throw new IOException("Source snapshot SHA-256 mismatch (expected " + expected + ", got " + actual + ")");
            }

            if (provider == ServerConfig.Provider.ROCKSDB) RocksLedger.requireAvailable();
            Files.createDirectory(targetDirectory);
            Files.createFile(targetDirectory.resolve(StorageRuntime.LOCK));
            var ledger = StorageRuntime.openLedger(targetDirectory, storage, provider, pin.id(), TIMEOUT, true);
            try { ledger.restore(snapshot).join(); } finally { ledger.closeAsync().join(); }
            verify(snapshot, snapshotOf(targetDirectory, storage, provider, pin.id()));
            if (provider == ServerConfig.Provider.SQLITE) forceFile(targetDirectory.resolve(targetLocator));
            var configPath = targetDirectory.resolve(CONFIG);
            try (var output = FileChannel.open(configPath, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                var bytes = ByteBuffer.wrap(configBytes);
                while (bytes.hasRemaining()) output.write(bytes);
                output.force(true);
            }
            StorageRuntime.syncDirectory(targetDirectory);
            var ready = targetDirectory.resolve(StorageRuntime.SELECTION + ".migration");
            StorageRuntime.write(ready, new StorageRuntime.Selection(pin.id(), provider, targetLocator, "READY"));
            Files.move(ready, targetDirectory.resolve(StorageRuntime.SELECTION), StandardCopyOption.ATOMIC_MOVE);
            StorageRuntime.syncDirectory(targetDirectory);
            StorageRuntime.syncDirectory(targetDirectory.getParent());
            return snapshot;
        });
    }

    private record Source(Path directory, StorageRuntime.Selection pin, Path configFile, ConfigurationRuntime.Snapshot config) {}

    @FunctionalInterface
    private interface SourceWork<T> { T run(Source source) throws IOException; }

    private static <T> T withSource(Path source, SourceWork<T> work) throws IOException {
        var directory = source.toRealPath();
        var sourceLock = directory.resolve(StorageRuntime.LOCK);
        if (!Files.isRegularFile(sourceLock, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing initialized source lock");
        try (var channel = FileChannel.open(sourceLock, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = channel.tryLock()) {
            if (lock == null) throw new IOException("Source store is in use. Stop the server first.");
            var pin = StorageRuntime.read(directory.resolve(StorageRuntime.SELECTION));
            if (!pin.phase().equals("READY")) throw new IOException("Source must be READY");
            var configFile = directory.resolve(CONFIG);
            if (Files.exists(configFile, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(configFile, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Invalid source config file");
            var config = RuntimeBootstrap.load(StorageMigration.class.getClassLoader(), configFile).snapshot();
            var storage = config.config().storage();
            if (storage.provider() != ServerConfig.Provider.AUTO && storage.provider() != pin.provider())
                throw new IOException("Source config and pinned provider differ");
            if (!pin.file().equals(StorageRuntime.locator(storage, pin.provider())))
                throw new IOException("Source config and pinned path differ");
            return work.run(new Source(directory, pin, configFile, config));
        } catch (OverlappingFileLockException overlapping) {
            throw new IOException("Source store is in use. Stop the server first.", overlapping);
        }
    }

    private static LedgerSnapshot readSource(Source source, Path scratchParent, boolean hasTrustedDigest) throws IOException {
        var pin = source.pin();
        var settings = source.config().config().storage();
        if (pin.provider() == ServerConfig.Provider.NATIVE)
            return snapshotOf(source.directory(), settings, pin.provider(), pin.id());

        // Replay can change both engines' files. Clone under the source lock and discard the clone after reading.
        try (var scratch = new SourceCopy(scratchParent)) {
            var copy = scratch.directory;
            if (pin.provider() == ServerConfig.Provider.SQLITE) {
                var name = settings.sqlite().file();
                copyFile(source.directory().resolve(name), copy.resolve(name));
                var wal = source.directory().resolve(name + "-wal");
                if (Files.exists(wal, LinkOption.NOFOLLOW_LINKS)) copyFile(wal, copy.resolve(wal.getFileName()));
            } else {
                var directory = source.directory().resolve(RocksLedger.DIRECTORY);
                if (!Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing RocksDB source directory");
                var target = Files.createDirectory(copy.resolve(RocksLedger.DIRECTORY));
                try (var files = Files.list(directory)) {
                    for (var file : files.toList()) copyFile(file, target.resolve(file.getFileName()));
                }
                return RocksLedger.migrationSnapshot(target, pin.id(), hasTrustedDigest);
            }
            return snapshotOf(copy, settings, pin.provider(), pin.id());
        }
    }

    private static final class SourceCopy implements AutoCloseable {
        private final Path directory;

        private SourceCopy(Path parent) throws IOException {
            directory = parent == null ? Files.createTempDirectory("genesis-migration-")
                    : Files.createTempDirectory(parent, ".genesis-migration-");
        }

        @Override public void close() throws IOException {
            try (var paths = Files.walk(directory)) {
                for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
            }
        }
    }

    private static LedgerSnapshot snapshotOf(Path directory, ServerConfig.Storage settings, ServerConfig.Provider provider,
                                             UUID identity) throws IOException {
        var ledger = StorageRuntime.openLedger(directory, settings, provider, identity, TIMEOUT, false);
        try { return ledger.snapshot().join(); } finally { ledger.closeAsync().join(); }
    }

    private static void copyFile(Path source, Path destination) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing or invalid source file " + source.getFileName());
        Files.copy(source, destination);
    }

    private static byte[] targetConfig(ConfigurationRuntime.Snapshot source,
                                       Path config, ServerConfig.Provider provider) throws IOException {
        String original = Files.exists(config) ? Files.readString(config)
                : new String(source.catalogs().documents().get("Genesis_GDD_v0.8_Server_Config.json").copy(), StandardCharsets.UTF_8);
        var document = JsonParser.parseString(original).getAsJsonObject();
        var storage = document.getAsJsonObject("storage");
        storage.addProperty("provider", provider.name().toLowerCase(Locale.ROOT));
        storage.remove("allowExperimental");
        var bytes = new GsonBuilder().serializeNulls().setPrettyPrinting().create().toJson(document).getBytes(StandardCharsets.UTF_8);
        new ConfigLoader().load(new ByteArrayInputStream(bytes), CONFIG);
        return bytes;
    }

    private static void printDigest(LedgerSnapshot snapshot) throws IOException {
        System.out.println("Snapshot SHA-256: " + fingerprint(snapshot));
    }

    private static String fingerprint(LedgerSnapshot snapshot) throws IOException {
        MessageDigest digest;
        try { digest = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
        try (var output = new OutputStreamWriter(new DigestOutputStream(OutputStream.nullOutputStream(), digest), StandardCharsets.UTF_8)) {
            output.write("genesis-ledger-snapshot-v1\n");
            LedgerJson.CODEC.toJson(snapshot, output);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static void forceFile(Path file) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) { channel.force(true); }
    }

    private static void verify(LedgerSnapshot source, LedgerSnapshot actual) throws IOException {
        if (!source.equals(actual)) throw new IOException("Round-trip verification of destination data failed");
    }
}
