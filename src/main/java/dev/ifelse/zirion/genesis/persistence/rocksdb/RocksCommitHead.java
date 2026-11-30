package dev.ifelse.zirion.genesis.persistence.rocksdb;

import dev.ifelse.zirion.genesis.core.config.GameplayRules;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.UUID;

/** Acknowledged batch watermark outside RocksDB's WAL and SST files. */
final class RocksCommitHead {
    static final String FILE = "GENESIS-COMMIT";
    private static final String FORMAT = "genesis-rocksdb-head-v1";
    private final Path file;
    private final UUID identity;

    record Stamp(long sequence, UUID token, UUID previous) {
        Stamp {
            if (sequence < 0 || token == null || (sequence == 0) != (previous == null))
                throw new IllegalArgumentException("Invalid RocksDB commit stamp");
        }

        static Stamp first() { return new Stamp(0, UUID.randomUUID(), null); }
        Stamp next() { return new Stamp(Math.incrementExact(sequence), UUID.randomUUID(), token); }
        boolean follows(Stamp head) {
            return sequence > head.sequence && sequence - head.sequence == 1 && head.token.equals(previous);
        }
    }

    RocksCommitHead(Path directory, UUID identity) {
        file = directory.resolve(FILE);
        this.identity = identity;
    }

    Stamp read() throws IOException {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 512)
            throw new IOException("Missing or invalid RocksDB commit marker");
        try {
            var text = Files.readString(file, StandardCharsets.UTF_8);
            var fields = text.split("\n", -1);
            if (fields.length == 7) {
                var stamp = new Stamp(Long.parseLong(fields[2]), UUID.fromString(fields[3]),
                        fields[4].isEmpty() ? null : UUID.fromString(fields[4]));
                if (encode(stamp).equals(text)) return stamp;
            }
        } catch (IllegalArgumentException corrupt) {
            throw new IOException("Invalid RocksDB commit marker", corrupt);
        }
        throw new IOException("Invalid RocksDB commit marker or store identity");
    }

    void publish(Stamp stamp, Runnable staged, Runnable renamed) throws IOException {
        var next = file.resolveSibling(FILE + ".next");
        if (Files.exists(next, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(next, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid RocksDB commit marker staging file");
        var bytes = ByteBuffer.wrap(encode(stamp).getBytes(StandardCharsets.UTF_8));
        try (var channel = FileChannel.open(next, StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
            while (bytes.hasRemaining()) channel.write(bytes);
            channel.force(true);
        }
        staged.run();
        Files.move(next, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        renamed.run();
        try (var channel = FileChannel.open(file.getParent(), StandardOpenOption.READ)) {
            channel.force(true);
        }
    }

    private String encode(Stamp stamp) {
        String body = FORMAT + "\n" + identity + "\n" + stamp.sequence + "\n" + stamp.token + "\n"
                + (stamp.previous == null ? "" : stamp.previous) + "\n";
        return body + GameplayRules.digest(body.getBytes(StandardCharsets.UTF_8)) + "\n";
    }
}
