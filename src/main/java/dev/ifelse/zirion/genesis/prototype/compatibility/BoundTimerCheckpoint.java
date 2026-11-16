package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.components.Timers;
import org.bson.*;

import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.Set;

/** Timer memory plus a structural consumer map. Both must match before the first native write. */
record BoundTimerCheckpoint(NativeTimerLayout layout, NativeTimerCheckpoint memory) {
    static final int MAX_BYTES = 262_144;
    BoundTimerCheckpoint {
        Objects.requireNonNull(layout); Objects.requireNonNull(memory);
        if (layout.consumersBySlot().size() != memory.slotCount()) throw new IllegalArgumentException("Layout/memory slot count mismatch");
    }

    void restore(NativeTimerCheckpoint.Scope scope, NativeTimerLayout current, Timers timers) {
        prepareRestore(scope, current, timers).run();
    }
    Runnable prepareRestore(NativeTimerCheckpoint.Scope scope, NativeTimerLayout current, Timers timers) {
        if (!layout.equals(current)) throw new IllegalArgumentException("Timer consumer layout changed");
        return memory.prepareRestore(scope, timers);
    }

    String encode() {
        var json = new BsonDocument("Schema", new BsonInt32(1)).append("Layout", layout.bson())
                .append("Memory", BsonDocument.parse(memory.encode())).toJson();
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Oversized bound timer checkpoint");
        return json;
    }

    static BoundTimerCheckpoint decode(NativeTimerCheckpoint.VerifiedArtifact artifact, String json) {
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Missing or oversized bound timer checkpoint");
        try {
            var doc = BsonDocument.parse(json);
            if (!doc.keySet().equals(Set.of("Schema", "Layout", "Memory")) || doc.getInt32("Schema").getValue() != 1) {
                throw new IllegalArgumentException("Bound timer checkpoint schema mismatch");
            }
            return new BoundTimerCheckpoint(NativeTimerLayout.decode(doc.getDocument("Layout")),
                    NativeTimerCheckpoint.decode(artifact, doc.getDocument("Memory").toJson()));
        } catch (RuntimeException failure) { throw new IllegalArgumentException("Invalid bound timer checkpoint", failure); }
    }
}
