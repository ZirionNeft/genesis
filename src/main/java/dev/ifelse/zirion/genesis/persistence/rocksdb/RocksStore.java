package dev.ifelse.zirion.genesis.persistence.rocksdb;

import java.io.IOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;

import static com.hypixel.hytale.lib.rocksdb.RocksDbNative.*;

/** Calls the synchronous Hytale bindings. The owning ledger serializes access off the world thread. */
final class RocksStore implements AutoCloseable {
    private static final int TOLERATE_TORN_WAL_TAIL = 0;
    private final MemorySegment db;
    private final MemorySegment reads;
    private final MemorySegment writes;

    static void checkAvailable() throws IOException {
        optionsDestroy(nativeOptions());
    }

    private static MemorySegment nativeOptions() throws IOException {
        try {
            return optionsCreate();
        } catch (LinkageError unavailable) {
            throw new IOException("Hytale RocksDB native library is unavailable on this system", unavailable);
        }
    }

    RocksStore(Path path, boolean create) throws IOException {
        if (create) {
            Files.createDirectory(path);
        } else if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(path.resolve("CURRENT"), LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Existing Genesis RocksDB directory required");
        }
        try (var files = Files.list(path)) {
            if (files.anyMatch(file -> !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)))
                throw new IOException("Invalid RocksDB directory entry");
        }
        try (var arena = Arena.ofConfined()) {
            var options = nativeOptions();
            try {
                optionsSetCreateIfMissing(options, create);
                optionsSetErrorIfExists(options, create);
                optionsSetParanoidChecks(options, true);
                optionsSetTrackAndVerifyWalsInManifest(options, true);
                optionsSetWalRecoveryMode(options, TOLERATE_TORN_WAL_TAIL);
                var error = arena.allocate(C_POINTER);
                db = open(options, arena.allocateFrom(path.toAbsolutePath().toString()), error);
                check(error);
            } finally {
                optionsDestroy(options);
            }
        }
        reads = readoptionsCreate();
        readoptionsSetVerifyChecksums(reads, true);
        writes = writeoptionsCreate();
        writeoptionsSetSync(writes, true);
        writeoptionsDisableWal(writes, 0);
    }

    byte[] get(String key) throws IOException {
        try (var arena = Arena.ofConfined()) {
            var error = arena.allocate(C_POINTER);
            var length = arena.allocate(C_SIZE_T);
            byte[] encoded = key.getBytes(StandardCharsets.UTF_8);
            var value = com.hypixel.hytale.lib.rocksdb.RocksDbNative.get(db, reads, arena.allocateFrom(ValueLayout.JAVA_BYTE, encoded),
                    encoded.length, length, error);
            check(error);
            if (value.equals(MemorySegment.NULL)) return null;
            try { return copy(value, length); }
            finally { free(value); }
        }
    }

    @FunctionalInterface
    interface Visitor { boolean visit(String key, byte[] value) throws IOException; }

    void scan(String prefix, String start, Visitor visitor) throws IOException {
        try (var arena = Arena.ofConfined()) {
            var length = arena.allocate(C_SIZE_T);
            var error = arena.allocate(C_POINTER);
            byte[] seek = start.getBytes(StandardCharsets.UTF_8);
            var iterator = createIterator(db, reads);
            try {
                iterSeek(iterator, arena.allocateFrom(ValueLayout.JAVA_BYTE, seek), seek.length);
                while (iterValid(iterator)) {
                    String key = new String(copy(iterKey(iterator, length), length), StandardCharsets.UTF_8);
                    if (!key.startsWith(prefix) || !visitor.visit(key, copy(iterValue(iterator, length), length))) break;
                    iterNext(iterator);
                }
                iterGetError(iterator, error);
                check(error);
            } finally {
                iterDestroy(iterator);
            }
        }
    }

    @FunctionalInterface
    interface Update { void prepare(Batch batch) throws IOException; }

    class Batch {
        private final Arena arena;
        private final MemorySegment handle;

        private Batch(Arena arena, MemorySegment handle) { this.arena = arena; this.handle = handle; }

        void put(String key, byte[] value) {
            byte[] encoded = key.getBytes(StandardCharsets.UTF_8);
            writebatchPut(handle, bytes(encoded), encoded.length, bytes(value), value.length);
        }

        void delete(String key) {
            byte[] encoded = key.getBytes(StandardCharsets.UTF_8);
            writebatchDelete(handle, bytes(encoded), encoded.length);
        }

        private MemorySegment bytes(byte[] value) { return arena.allocateFrom(ValueLayout.JAVA_BYTE, value); }
    }

    void write(Update batch, Runnable before, Runnable after) throws IOException {
        try (var arena = Arena.ofConfined()) {
            var handle = writebatchCreate();
            try {
                batch.prepare(new Batch(arena, handle));
                var error = arena.allocate(C_POINTER);
                before.run();
                com.hypixel.hytale.lib.rocksdb.RocksDbNative.write(db, writes, handle, error);
                check(error);
                after.run();
            } finally {
                writebatchDestroy(handle);
            }
        }
    }

    private static byte[] copy(MemorySegment value, MemorySegment length) {
        return value.reinterpret(getSizeT(length, 0)).toArray(ValueLayout.JAVA_BYTE);
    }

    private static void check(MemorySegment error) throws IOException {
        String message = consumeError(error);
        if (message != null) {
            error.set(C_POINTER, 0, MemorySegment.NULL);
            throw new IOException("RocksDB: " + message);
        }
    }

    @Override public void close() {
        writeoptionsDestroy(writes);
        readoptionsDestroy(reads);
        com.hypixel.hytale.lib.rocksdb.RocksDbNative.close(db);
    }
}
