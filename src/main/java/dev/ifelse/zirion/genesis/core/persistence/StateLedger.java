package dev.ifelse.zirion.genesis.core.persistence;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.util.*;
import java.util.concurrent.CompletableFuture;

/** Internal storage boundary. Opaque bytes are not validated game state, provenance, authorization or a spawn permit. */
public interface StateLedger extends AutoCloseable {
    record Key(ContentId kind, UUID id) implements Comparable<Key> {
        public Key { Objects.requireNonNull(kind); Objects.requireNonNull(id); }
        @Override public int compareTo(Key other) {
            int result = kind.compareTo(other.kind); return result == 0 ? id.compareTo(other.id) : result;
        }
    }
    record Version(long revision, long activationEpoch) {
        public Version { if (revision < 0 || activationEpoch < 0) throw new IllegalArgumentException("Negative record version"); }
    }
    record Row(Key key, Version version, RulesetVersion format, ImmutableBytes payload, Optional<NpcIdentity> npc) {
        public Row { Objects.requireNonNull(key); Objects.requireNonNull(version); Objects.requireNonNull(format); Objects.requireNonNull(payload); Objects.requireNonNull(npc); }
    }
    /** Empty expected version means create only. Epoch never decreases. There is no physical record deletion/ABA reset. */
    record Change(Key key, Optional<Version> expected, long activationEpoch, RulesetVersion format,
                  ImmutableBytes payload, Optional<NpcIdentity> npc) {
        public Change {
            Objects.requireNonNull(key); Objects.requireNonNull(expected); Objects.requireNonNull(format); Objects.requireNonNull(payload); Objects.requireNonNull(npc);
            if (activationEpoch < 0 || expected.map(v -> activationEpoch < v.activationEpoch()).orElse(false)) throw new IllegalArgumentException("Activation epoch decreased");
        }
    }
    /** Server-derived canonical request bytes, including subject/intent; never a caller permission flag. */
    record OperationKey(UUID id, UUID actor, ContentId action, ImmutableBytes request) {
        public OperationKey { Objects.requireNonNull(id); Objects.requireNonNull(actor); Objects.requireNonNull(action); Objects.requireNonNull(request); }
    }
    record Event(UUID id, ContentId topic, RulesetVersion format, ImmutableBytes payload) {
        public Event { Objects.requireNonNull(id); Objects.requireNonNull(topic); Objects.requireNonNull(format); Objects.requireNonNull(payload); }
    }
    record Commit(OperationKey operation, List<Change> changes, List<Event> events, ImmutableBytes result,
                  Map<Key, Version> preconditions) {
        public Commit(OperationKey operation, List<Change> changes, List<Event> events, ImmutableBytes result) {
            this(operation, changes, events, result, Map.of());
        }
        public Commit {
            Objects.requireNonNull(operation); changes = List.copyOf(changes); events = List.copyOf(events); Objects.requireNonNull(result);
            preconditions = Map.copyOf(preconditions);
            if (changes.stream().map(Change::key).distinct().count() != changes.size()
                    || events.stream().map(Event::id).distinct().count() != events.size()) throw new IllegalArgumentException("Duplicate transaction keys");
        }
    }
    record Receipt(UUID operationId, ImmutableBytes result, Map<Key, Version> versions) {
        public Receipt { Objects.requireNonNull(operationId); Objects.requireNonNull(result); versions = Map.copyOf(versions); }
    }
    record Pending(long sequence, UUID operationId, Event event) {
        public Pending { if (sequence <= 0) throw new IllegalArgumentException("Invalid outbox sequence"); Objects.requireNonNull(operationId); Objects.requireNonNull(event); }
    }
    UUID storeId();
    CompletableFuture<Optional<Row>> read(Key key);
    /** Resolve the existing canonical subject after a competing first observation won. */
    CompletableFuture<Optional<Row>> findNpc(NpcIdentity npc);
    /** Use before calculating RNG/results on a retry. Identity collisions are errors, never another actor's receipt. */
    CompletableFuture<Optional<Receipt>> lookup(OperationKey operation);
    CompletableFuture<Receipt> commit(Commit proposal);
    /** At-least-once delivery: consumer must fence/deduplicate eventId and current revision/activationEpoch. */
    CompletableFuture<List<Pending>> pending(int limit);
    CompletableFuture<List<Pending>> pendingAfter(long sequence, Set<ContentId> topics, int limit);
    CompletableFuture<Boolean> acknowledge(UUID eventId);
    /** Stops new submissions, drains accepted work, then closes resources without blocking the caller. */
    CompletableFuture<Void> closeAsync();
    @Override default void close() { closeAsync(); }
}
