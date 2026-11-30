package dev.ifelse.zirion.genesis.persistence.hytale;

import com.google.gson.*;
import com.hypixel.hytale.server.core.util.BsonUtil;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.GameplayRules;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import org.bson.BsonDocument;
import org.bson.BsonInt32;
import org.bson.BsonString;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

import static dev.ifelse.zirion.genesis.core.persistence.LedgerConflict.Reason.*;
import static dev.ifelse.zirion.genesis.persistence.LedgerHashes.*;
import dev.ifelse.zirion.genesis.persistence.LedgerSnapshot;
import dev.ifelse.zirion.genesis.persistence.LedgerSnapshot.*;
import static dev.ifelse.zirion.genesis.persistence.LedgerSnapshot.index;

/** One Hytale document is the publication boundary for state, receipts and outbox. Owned by StorageRuntime's file lock. */
public final class HytaleLedger implements StateLedger {
    private static final int SCHEMA = 1;
    private static final long MAX_DOCUMENT_BYTES = 64L * 1024 * 1024;
    public static final String FILE = "genesis-native.json";
    private static final Gson JSON = new GsonBuilder()
            .registerTypeAdapter(ImmutableBytes.class, (JsonSerializer<ImmutableBytes>) (bytes, type, context) ->
                    new JsonPrimitive(Base64.getEncoder().encodeToString(bytes.copy())))
            .registerTypeAdapter(ImmutableBytes.class, (JsonDeserializer<ImmutableBytes>) (value, type, context) ->
                    new ImmutableBytes(Base64.getDecoder().decode(value.getAsString())))
            .create();

    private record State(Map<Key, SavedRow> rows, Map<UUID, SavedReceipt> operations, Map<UUID, SavedEvent> events) {}

    private final Path file;
    private final UUID identity;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        var thread = new Thread(r, "genesis-hytale-storage");
        thread.setDaemon(true);
        return thread;
    });
    private State state;
    private boolean broken;
    private CompletableFuture<Void> closed;

    public static HytaleLedger create(Path file, UUID id) throws IOException { return new HytaleLedger(file, id, true); }
    public static HytaleLedger open(Path file, UUID id) throws IOException { return new HytaleLedger(file, id, false); }

    private HytaleLedger(Path file, UUID id, boolean create) throws IOException {
        this.file = file;
        this.identity = id;
        if (create) {
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) || Files.exists(staging(), LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Existing Hytale storage");
            publish(new State(Map.of(), Map.of(), Map.of()));
        } else {
            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > MAX_DOCUMENT_BYTES)
                throw new IOException("Missing or oversized Hytale storage");
            var document = BsonUtil.readDocument(file, false).join();
            if (document == null || !document.keySet().equals(Set.of("Schema", "Payload", "SHA256"))
                    || document.getNumber("Schema").intValue() != SCHEMA)
                throw new IOException("Invalid Hytale storage envelope");
            String payload = document.getString("Payload").getValue();
            if (!digest(payload).equals(document.getString("SHA256").getValue()))
                throw new IOException("Hytale storage digest differs");
            var snapshot = JSON.fromJson(payload, LedgerSnapshot.class);
            if (!id.equals(snapshot.storeId()) || !JSON.toJson(JsonParser.parseString(payload)).equals(payload))
                throw new IOException("Hytale storage identity or encoding differs");
            var rows = index(snapshot.rows(), SavedRow::key);
            var operations = index(snapshot.operations(), SavedReceipt::id);
            var events = index(snapshot.events(), event -> event.pending().event().id());
            var bindings = new HashSet<NpcIdentity>();
            for (var row : rows.values()) {
                row.row();
                if (row.npc() != null && !bindings.add(row.npc())) throw new IOException("Duplicate NPC binding");
            }
            long sequence = 0;
            for (var event : events.values()) {
                if (event.pending().sequence() <= sequence || !operations.containsKey(event.pending().operationId()))
                    throw new IOException("Invalid Hytale outbox sequence");
                sequence = event.pending().sequence();
            }
            state = new State(rows, operations, events);
        }
    }

    public CompletableFuture<LedgerSnapshot> snapshot() {
        return submit(() -> new LedgerSnapshot(identity, List.copyOf(state.rows().values()),
                List.copyOf(state.operations().values()), List.copyOf(state.events().values())));
    }

    /** Used only on a newly created staging store by the offline migration command. */
    public CompletableFuture<Void> restore(LedgerSnapshot snapshot) {
        return submit(() -> {
            if (!identity.equals(snapshot.storeId()) || !state.rows().isEmpty()
                    || !state.operations().isEmpty() || !state.events().isEmpty())
                throw new IOException("Migration destination must be empty and match the source identity");
            publish(new State(index(snapshot.rows(), SavedRow::key), index(snapshot.operations(), SavedReceipt::id),
                    index(snapshot.events(), event -> event.pending().event().id())));
            return null;
        });
    }

    private Path staging() { return file.resolveSibling(file.getFileName() + ".pending"); }

    private void publish(State next) throws IOException {
        String payload = JSON.toJson(new LedgerSnapshot(identity, List.copyOf(next.rows().values()),
                List.copyOf(next.operations().values()), List.copyOf(next.events().values())));
        var document = new BsonDocument("Schema", new BsonInt32(SCHEMA))
                .append("Payload", new BsonString(payload)).append("SHA256", new BsonString(digest(payload)));
        var staging = staging();
        try {
            if (Files.exists(staging, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(staging, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Invalid Hytale staging path");
            var temporary = staging.resolveSibling(staging.getFileName() + ".tmp");
            if (Files.exists(temporary, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(temporary, LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Invalid Hytale temporary path");
            BsonUtil.writeDocument(staging, document, false).join();
            if (Files.size(staging) > MAX_DOCUMENT_BYTES) throw new IOException("Hytale storage document size limit");
            try (var channel = FileChannel.open(staging, StandardOpenOption.WRITE)) { channel.force(true); }
            Files.move(staging, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            try (var channel = FileChannel.open(file.getParent(), StandardOpenOption.READ)) { channel.force(true); }
            state = next;
        } catch (IOException | RuntimeException failure) {
            broken = true;
            throw failure;
        }
    }

    @Override public UUID storeId() { return identity; }

    @Override public CompletableFuture<Optional<Row>> read(Key key) {
        return submit(() -> Optional.ofNullable(state.rows().get(key)).map(SavedRow::row));
    }

    @Override public CompletableFuture<Optional<Row>> findNpc(NpcIdentity npc) {
        return submit(() -> state.rows().values().stream().filter(row -> npc.equals(row.npc())).findFirst().map(SavedRow::row));
    }

    @Override public CompletableFuture<Optional<Receipt>> lookup(OperationKey operation) {
        return submit(() -> lookup(operation, null));
    }

    private Optional<Receipt> lookup(OperationKey operation, ImmutableBytes proposed) throws IOException {
        var saved = state.operations().get(operation.id());
        if (saved == null) return Optional.empty();
        if (!saved.identity().equals(new ImmutableBytes(identityHash(operation)))) throw new LedgerConflict(OPERATION_ID_COLLISION);
        if (proposed != null && !saved.proposal().equals(proposed)) throw new LedgerConflict(PROPOSAL_CHANGED);
        return Optional.of(saved.receipt());
    }

    @Override public CompletableFuture<Receipt> commit(Commit proposal) {
        return submit(() -> {
            var hash = new ImmutableBytes(proposalHash(proposal));
            var previous = lookup(proposal.operation(), hash);
            if (previous.isPresent()) return previous.orElseThrow();
            for (var condition : proposal.preconditions().entrySet()) {
                var row = state.rows().get(condition.getKey());
                if (row == null || !row.version().equals(condition.getValue())) throw new LedgerConflict(PRECONDITION_CHANGED);
            }

            var rows = new LinkedHashMap<>(state.rows());
            var bindings = new HashSet<NpcIdentity>();
            rows.values().forEach(row -> { if (row.npc() != null) bindings.add(row.npc()); });
            var revisions = new ArrayList<Revision>();
            for (var change : proposal.changes()) {
                var old = Optional.ofNullable(rows.get(change.key()));
                if (!old.map(SavedRow::version).equals(change.expected())) throw new LedgerConflict(STALE_VERSION);
                var npc = change.npc().orElse(null);
                if (old.isPresent() && !Objects.equals(old.orElseThrow().npc(), npc)) throw new LedgerConflict(NPC_BINDING_CHANGED);
                if (old.isEmpty() && npc != null && !bindings.add(npc)) throw new LedgerConflict(NPC_ALREADY_BOUND);
                var version = new Version(old.map(row -> Math.incrementExact(row.version().revision())).orElse(0L), change.activationEpoch());
                rows.put(change.key(), new SavedRow(change.key(), version, change.format(), change.payload(), npc));
                revisions.add(new Revision(change.key(), version));
            }

            var operation = proposal.operation();
            var saved = new SavedReceipt(operation.id(), new ImmutableBytes(identityHash(operation)), hash, proposal.result(), revisions);
            var operations = new LinkedHashMap<>(state.operations());
            operations.put(operation.id(), saved);
            var events = new LinkedHashMap<>(state.events());
            long sequence = events.isEmpty() ? 0 : events.lastEntry().getValue().pending().sequence();
            for (var event : proposal.events()) {
                sequence = Math.incrementExact(sequence);
                var pending = new Pending(sequence, operation.id(), event);
                if (events.putIfAbsent(event.id(), new SavedEvent(pending, false)) != null)
                    throw new IllegalArgumentException("Outbox event ID already used");
            }
            publish(new State(rows, operations, events));
            return saved.receipt();
        });
    }

    @Override public CompletableFuture<List<Pending>> pending(int limit) { return pendingAfter(0, Set.of(), limit); }

    @Override public CompletableFuture<List<Pending>> pendingAfter(long sequence, Set<ContentId> topics, int limit) {
        if (sequence < 0 || limit <= 0) throw new IllegalArgumentException("Invalid outbox page");
        var filter = Set.copyOf(topics);
        return submit(() -> state.events().values().stream().filter(event -> !event.delivered()).map(SavedEvent::pending)
                .filter(event -> event.sequence() > sequence && (filter.isEmpty() || filter.contains(event.event().topic())))
                .limit(limit).toList());
    }

    @Override public CompletableFuture<Boolean> acknowledge(UUID eventId) {
        return submit(() -> {
            var event = state.events().get(eventId);
            if (event == null) return false;
            if (!event.delivered()) {
                var events = new LinkedHashMap<>(state.events());
                events.put(eventId, new SavedEvent(event.pending(), true));
                publish(new State(state.rows(), state.operations(), events));
            }
            return true;
        });
    }

    private static String digest(String payload) {
        return GameplayRules.digest(payload.getBytes(StandardCharsets.UTF_8));
    }

    private interface Work<T> { T run() throws IOException; }

    private synchronized <T> CompletableFuture<T> submit(Work<T> work) {
        if (closed != null) return CompletableFuture.failedFuture(new IllegalStateException("Ledger closing"));
        var future = new CompletableFuture<T>();
        worker.execute(() -> {
            try {
                if (broken) throw new IOException("Hytale storage requires explicit recovery");
                future.complete(work.run());
            } catch (Throwable failure) { future.completeExceptionally(failure); }
        });
        return future;
    }

    @Override public synchronized CompletableFuture<Void> closeAsync() {
        if (closed == null) {
            closed = new CompletableFuture<>();
            worker.execute(() -> closed.complete(null));
            worker.shutdown();
        }
        return closed.copy();
    }
}
