package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.statetransition.StateTransitionController;
import org.bson.*;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Independent queue cursors only: action-local state, StateSupport and elapsed time are NOT restored. */
record NativeTransitionCheckpoint(NativeTimerCheckpoint.Scope scope, NativeTransitionGraph.Shape shape,
                                  NativeTransitionGraph.Cursors cursors) {
    static final int MAX_BYTES = 262_144;
    NativeTransitionCheckpoint {
        Objects.requireNonNull(scope); Objects.requireNonNull(shape); Objects.requireNonNull(cursors); cursors.validate(shape);
    }
    static NativeTransitionCheckpoint capture(NativeTimerCheckpoint.VerifiedArtifact artifact, NativeTimerCheckpoint.Scope scope,
                                              StateTransitionController controller) {
        var view = NativeTransitionGraph.read(artifact, controller);
        return new NativeTransitionCheckpoint(scope, view.shape(), view.cursors());
    }
    void restore(NativeTimerCheckpoint.VerifiedArtifact artifact, NativeTimerCheckpoint.Scope expected, StateTransitionController controller) {
        prepareRestore(artifact, expected, controller).run();
    }
    Runnable prepareRestore(NativeTimerCheckpoint.VerifiedArtifact artifact, NativeTimerCheckpoint.Scope expected, StateTransitionController controller) {
        if (!scope.equals(expected)) throw new IllegalArgumentException("Transition checkpoint scope mismatch");
        var target = NativeTransitionGraph.read(artifact, controller);
        if (!shape.equals(target.shape())) throw new IllegalArgumentException("Transition shape/alias mismatch");
        // Every field, pointer and cursor is validated before the first write; caller must stay in the same world callback.
        return () -> target.write(cursors);
    }
    String encode() {
        var running = cursors.runningEdge().<BsonValue>map(BsonInt32::new).orElse(BsonNull.VALUE);
        var json = new BsonDocument("Schema", new BsonInt32(1)).append("ServerSha256", new BsonString(NativeTimerCheckpoint.SERVER_SHA256))
                .append("World", new BsonString(scope.world().toString())).append("Entity", new BsonString(scope.entity().toString()))
                .append("Operation", new BsonString(scope.operation().toString())).append("SourceRole", new BsonString(scope.profile().sourceRole()))
                .append("Shape", shape.bson()).append("RunningEdge", running)
                .append("HolderIndices", new BsonArray(cursors.holderIndices().stream().map(BsonInt32::new).toList()))
                .append("ActionIndices", new BsonArray(cursors.actionIndices().stream().map(BsonInt32::new).toList())).toJson();
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Oversized transition checkpoint");
        return json;
    }
    static NativeTransitionCheckpoint decode(NativeTimerCheckpoint.VerifiedArtifact artifact, String json) {
        Objects.requireNonNull(artifact);
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Missing/oversized transition checkpoint");
        try {
            var doc = BsonDocument.parse(json);
            NativeTransitionGraph.keys(doc, "Schema", "ServerSha256", "World", "Entity", "Operation", "SourceRole", "Shape", "RunningEdge", "HolderIndices", "ActionIndices");
            if (doc.getInt32("Schema").getValue() != 1 || !NativeTimerCheckpoint.SERVER_SHA256.equals(doc.getString("ServerSha256").getValue())) {
                throw new IllegalArgumentException("Transition checkpoint contract mismatch");
            }
            var scope = new NativeTimerCheckpoint.Scope(uuid(doc, "World"), uuid(doc, "Entity"), uuid(doc, "Operation"),
                    RoleProbeProfile.fromSourceRole(doc.getString("SourceRole").getValue()));
            var running = doc.isNull("RunningEdge") ? Optional.<Integer>empty() : Optional.of(doc.getInt32("RunningEdge").getValue());
            return new NativeTransitionCheckpoint(scope, NativeTransitionGraph.Shape.decode(doc.getDocument("Shape")),
                    new NativeTransitionGraph.Cursors(running, ints(doc, "HolderIndices"), ints(doc, "ActionIndices")));
        } catch (RuntimeException error) { throw new IllegalArgumentException("Invalid transition checkpoint", error); }
    }
    private static List<Integer> ints(BsonDocument doc, String key) {
        return doc.getArray(key).stream().map(BsonValue::asInt32).map(BsonInt32::getValue).toList();
    }
    private static UUID uuid(BsonDocument doc, String key) {
        var value = doc.getString(key).getValue(); var id = UUID.fromString(value);
        if (!id.toString().equals(value)) throw new IllegalArgumentException("Noncanonical transition scope UUID");
        return id;
    }
}
