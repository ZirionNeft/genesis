package dev.ifelse.zirion.genesis.persistence;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import dev.ifelse.zirion.genesis.config.ConfigLoader;
import dev.ifelse.zirion.genesis.config.RuntimeBootstrap;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.persistence.hytale.HytaleLedger;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.Comparator;
import java.util.Locale;
import java.nio.channels.OverlappingFileLockException;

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
        if (args.length != 3) {
            usage(System.err);
            System.exit(2);
        }
        try {
            // The standalone JVM has no Hytale server bootstrap to install its logger.
            if (System.getProperty("java.util.logging.manager") == null)
                System.setProperty("java.util.logging.manager", "com.hypixel.hytale.logger.backend.HytaleLogManager");
            var destination = Path.of(args[1]).toAbsolutePath().normalize();
            var snapshot = migrate(Path.of(args[0]), destination, target(args[2]));
            System.out.printf("Verified %s: %d records, %d receipts, %d outbox events.%n",
                    destination, snapshot.rows().size(), snapshot.operations().size(), snapshot.events().size());
            System.out.println("Keep the source directory as a backup. Activate the destination with the server stopped.");
        } catch (Exception | LinkageError failure) {
            Throwable reason = failure instanceof java.util.concurrent.CompletionException && failure.getCause() != null
                    ? failure.getCause() : failure;
            System.err.println("Migration failed: " + reason.getMessage());
            System.exit(1);
        }
    }

    private static void usage(java.io.PrintStream output) {
        output.println("Usage: StorageMigration <source-data-directory> <new-data-directory> <native|sqlite>");
    }

    private static ServerConfig.Provider target(String value) {
        return switch (value) {
            case "native" -> ServerConfig.Provider.NATIVE;
            case "sqlite" -> ServerConfig.Provider.SQLITE;
            default -> throw new IllegalArgumentException("Destination provider must be native or sqlite");
        };
    }

    public static LedgerSnapshot migrate(Path source, Path destination, ServerConfig.Provider provider) throws IOException {
        if (provider != ServerConfig.Provider.NATIVE && provider != ServerConfig.Provider.SQLITE)
            throw new IllegalArgumentException("Destination provider must be native or sqlite");
        var sourceDirectory = source.toRealPath();
        var requested = destination.toAbsolutePath().normalize();
        var targetDirectory = requested.getParent().toRealPath().resolve(requested.getFileName());
        if (targetDirectory.startsWith(sourceDirectory))
            throw new IOException("Destination must be outside the source directory");

        var sourceLock = sourceDirectory.resolve(StorageRuntime.LOCK);
        if (!Files.isRegularFile(sourceLock, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing initialized source lock");
        try (var channel = FileChannel.open(sourceLock, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             var lock = channel.tryLock()) {
            if (lock == null) throw new IOException("Source store is in use. Stop the server first.");
            var pin = StorageRuntime.read(sourceDirectory.resolve(StorageRuntime.SELECTION));
            if (!pin.phase().equals("READY") || pin.provider() == provider)
                throw new IOException("Source must be READY and use the other provider");
            var configFile = sourceDirectory.resolve(CONFIG);
            if (Files.exists(configFile, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(configFile, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Invalid source config file");
            var config = RuntimeBootstrap.load(StorageMigration.class.getClassLoader(), configFile).snapshot();
            var storage = config.config().storage();
            if (storage.provider() != ServerConfig.Provider.AUTO && storage.provider() != pin.provider())
                throw new IOException("Source config and pinned provider differ");
            String sourceLocator = pin.provider() == ServerConfig.Provider.SQLITE ? storage.sqlite().file() : storage.nativeStorage().resourceId().toString();
            if (!pin.file().equals(sourceLocator)) throw new IOException("Source config and pinned path differ");
            String targetLocator = provider == ServerConfig.Provider.SQLITE ? storage.sqlite().file() : storage.nativeStorage().resourceId().toString();
            if (provider == ServerConfig.Provider.SQLITE && java.util.Set.of(CONFIG, StorageRuntime.LOCK, StorageRuntime.SELECTION,
                    HytaleLedger.FILE, HytaleLedger.JOURNAL, HytaleLedger.FILE + ".pending", HytaleLedger.FILE + ".pending.tmp",
                    HytaleLedger.HEAD, HytaleLedger.HEAD + ".pending", HytaleLedger.HEAD + ".pending.tmp").contains(targetLocator))
                throw new IOException("Reserved SQLite filename");
            byte[] configBytes = targetConfig(config, configFile, provider);

            Files.createDirectory(targetDirectory);
            Files.createFile(targetDirectory.resolve(StorageRuntime.LOCK));
            var snapshot = readSource(sourceDirectory, targetDirectory, pin, storage.sqlite());
            if (provider == ServerConfig.Provider.NATIVE) {
                var file = targetDirectory.resolve(HytaleLedger.FILE);
                var ledger = HytaleLedger.create(file, pin.id());
                try { ledger.restore(snapshot).join(); } finally { ledger.closeAsync().join(); }
                ledger = HytaleLedger.open(file, pin.id());
                try { verify(snapshot, ledger.snapshot().join()); } finally { ledger.closeAsync().join(); }
            } else {
                var file = targetDirectory.resolve(targetLocator);
                var ledger = SqliteLedger.create(file, pin.id(), storage.sqlite(), TIMEOUT).join();
                try { ledger.restore(snapshot).join(); } finally { ledger.closeAsync().join(); }
                ledger = SqliteLedger.open(file, pin.id(), storage.sqlite(), TIMEOUT).join();
                try { verify(snapshot, ledger.snapshot().join()); } finally { ledger.closeAsync().join(); }
                forceFile(file);
            }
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
        } catch (OverlappingFileLockException overlapping) {
            throw new IOException("Source store is in use. Stop the server first.", overlapping);
        }
    }

    private static LedgerSnapshot readSource(Path source, Path work, StorageRuntime.Selection pin, ServerConfig.Sqlite settings)
            throws IOException {
        if (pin.provider() == ServerConfig.Provider.NATIVE) {
            var ledger = HytaleLedger.open(source.resolve(HytaleLedger.FILE), pin.id());
            try { return ledger.snapshot().join(); } finally { ledger.closeAsync().join(); }
        }
        // Opening SQLite may change its WAL/SHM, so operate on a clone under the source lock.
        var copy = Files.createDirectory(work.resolve(".sqlite-source"));
        var file = copy.resolve(settings.file());
        copyFile(source.resolve(settings.file()), file);
        var wal = source.resolve(settings.file() + "-wal");
        if (Files.exists(wal, LinkOption.NOFOLLOW_LINKS)) copyFile(wal, copy.resolve(wal.getFileName()));
        var ledger = SqliteLedger.open(file, pin.id(), settings, TIMEOUT).join();
        LedgerSnapshot snapshot;
        try { snapshot = ledger.snapshot().join(); } finally { ledger.closeAsync().join(); }
        try (var paths = Files.walk(copy)) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList()) Files.delete(path);
        }
        return snapshot;
    }

    private static void copyFile(Path source, Path destination) throws IOException {
        if (!Files.isRegularFile(source, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Missing or invalid source file " + source.getFileName());
        Files.copy(source, destination);
    }

    private static byte[] targetConfig(dev.ifelse.zirion.genesis.config.ConfigurationRuntime.Snapshot source,
                                       Path config, ServerConfig.Provider provider) throws IOException {
        String original = Files.exists(config) ? Files.readString(config)
                : new String(source.catalogs().documents().get("Genesis_GDD_v0.8_Server_Config.json").copy(), StandardCharsets.UTF_8);
        var document = JsonParser.parseString(original).getAsJsonObject();
        document.getAsJsonObject("storage").addProperty("provider", provider.name().toLowerCase(Locale.ROOT));
        var bytes = new GsonBuilder().serializeNulls().setPrettyPrinting().create().toJson(document).getBytes(StandardCharsets.UTF_8);
        new ConfigLoader().load(new ByteArrayInputStream(bytes), CONFIG);
        return bytes;
    }

    private static void forceFile(Path file) throws IOException {
        try (var channel = FileChannel.open(file, StandardOpenOption.WRITE)) { channel.force(true); }
    }

    private static void verify(LedgerSnapshot source, LedgerSnapshot actual) throws IOException {
        if (!source.equals(actual)) throw new IOException("Round-trip verification of destination data failed");
    }
}
