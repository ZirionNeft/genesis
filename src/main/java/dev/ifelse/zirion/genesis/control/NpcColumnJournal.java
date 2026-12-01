package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.util.BsonUtil;
import com.hypixel.hytale.storage.IndexedStorageFile;
import org.bson.BsonArray;
import org.bson.BsonBinary;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardOpenOption.*;

/** Redo for the native column writes that form one Genesis transition. */
final class NpcColumnJournal {
    record Column(int x, int z, byte[] bytes) {}

    private final Path directory;
    private final Path worlds;

    NpcColumnJournal(Path dataDirectory) throws IOException {
        worlds = Universe.get().getWorldsPath().toAbsolutePath().normalize();
        directory = dataDirectory.resolve("npc-column-redo-v1");
        Files.createDirectories(directory);
        forceDirectory(directory.getParent());
        try (var files = Files.list(directory)) {
            for (var entry : files.filter(path -> path.getFileName().toString().endsWith(".bson")).sorted().toList()) {
                replay(entry);
            }
        }
    }

    Path prepare(UUID world, Path savePath, List<Column> columns) throws IOException {
        var path = savePath.toAbsolutePath().normalize();
        if (!worlds.equals(path.getParent())) throw new IOException("NPC redo requires a native world directory");
        var data = new BsonDocument("World", new BsonString(path.getFileName().toString()))
                .append("UUID", new BsonString(world.toString()))
                .append("Columns", new BsonArray(columns.stream().map(column ->
                        new BsonDocument("X", new BsonInt32(column.x()))
                                .append("Z", new BsonInt32(column.z()))
                                .append("Data", new BsonBinary(column.bytes()))).toList()));
        var entry = directory.resolve(world + ".bson");
        if (Files.exists(entry)) throw new IOException("Incomplete NPC redo remains for world " + world);
        var temporary = Files.createTempFile(directory, world + "-", ".tmp");
        try {
            try (var output = FileChannel.open(temporary, WRITE)) {
                var bytes = ByteBuffer.wrap(BsonUtil.writeToBytes(data));
                while (bytes.hasRemaining()) output.write(bytes);
                output.force(true);
            }
            Files.move(temporary, entry, ATOMIC_MOVE);
            forceDirectory(directory);
            return entry;
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    void complete(Path entry) throws IOException {
        Files.delete(entry);
        forceDirectory(directory);
    }

    private void replay(Path entry) throws IOException {
        var batch = BsonUtil.readFromBytes(Files.readAllBytes(entry));
        var world = UUID.fromString(batch.getString("UUID").getValue());
        var path = worlds.resolve(batch.getString("World").getValue()).normalize();
        if (!entry.getFileName().toString().equals(world + ".bson") || !worlds.equals(path.getParent())) {
            throw new IOException("NPC redo world identity differs");
        }
        var config = BsonDocument.parse(Files.readString(path.resolve("config.json")));
        var provider = config.getDocument("ChunkStorage", new BsonDocument()).getString("Type", new BsonString("Hytale"));
        if (!world.equals(config.getBinary("UUID").asUuid()) || !provider.getValue().equals("Hytale")) {
            throw new IOException("NPC redo world or chunk provider changed");
        }
        var chunks = path.resolve("chunks");
        Files.createDirectories(chunks);
        for (var value : batch.getArray("Columns")) {
            var column = value.asDocument();
            int x = column.getInt32("X").getValue();
            int z = column.getInt32("Z").getValue();
            var region = chunks.resolve((x >> 5) + "." + (z >> 5) + ".region.bin");
            try (var file = IndexedStorageFile.open(region, CREATE, READ, WRITE)) {
                file.writeBlob(ChunkUtil.indexColumn(x & 31, z & 31),
                        ByteBuffer.wrap(column.getBinary("Data").getData()));
                file.force(true);
            }
        }
        forceDirectory(chunks);
        complete(entry);
    }

    private static void forceDirectory(Path path) throws IOException {
        try (var directory = FileChannel.open(path, READ)) { directory.force(true); }
    }
}
