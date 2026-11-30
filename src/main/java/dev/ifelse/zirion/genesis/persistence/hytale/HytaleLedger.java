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
import org.bson.BsonInt64;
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

/** The durable head publishes journal entries. StorageRuntime owns the file lock. */
public final class HytaleLedger implements StateLedger {
    private static final int CHECKPOINT_SCHEMA = 2, JOURNAL_SCHEMA = 3, HEAD_SCHEMA = 4;
    private static final int CHECKPOINT_EVERY = 128;
    public static final String JOURNAL = "genesis-native.journal";
    public static final String HEAD = "genesis-native.head.json";
    enum Boundary { JOURNAL_STAGED, JOURNAL_PUBLISHED, HEAD_STAGED, HEAD_PUBLISHED, CHECKPOINT_PUBLISHED }
    private final java.util.function.Consumer<Boundary> boundary;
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
    private record Entry(UUID storeId, List<SavedRow> rows, SavedReceipt receipt, List<SavedEvent> events, UUID acknowledged) {}
    private State state;
    private long applied;
    private long checkpoint;
    private long outboxSequence;
    private final Map<NpcIdentity, Key> bindings = new HashMap<>();
    private boolean uncommittedTail;
    private boolean broken;
    private CompletableFuture<Void> closed;

    public static HytaleLedger create(Path file, UUID id) throws IOException { return new HytaleLedger(file, id, true, point -> {}); }
    public static HytaleLedger open(Path file, UUID id) throws IOException { return new HytaleLedger(file, id, false, point -> {}); }

    static HytaleLedger open(Path file, UUID id, java.util.function.Consumer<Boundary> boundary) throws IOException {
        return new HytaleLedger(file, id, false, boundary);
    }

    private HytaleLedger(Path file, UUID id, boolean create, java.util.function.Consumer<Boundary> boundary) throws IOException {
        this.boundary = boundary;
        this.file = file;
        this.identity = id;
        if (create) {
            if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) || Files.exists(staging(file), LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(journal(), LinkOption.NOFOLLOW_LINKS) || Files.exists(head(), LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(staging(head()), LinkOption.NOFOLLOW_LINKS))
                throw new IOException("Existing Hytale storage");
            Files.createDirectory(journal());
            syncDirectory(file.getParent());
            state = new State(new LinkedHashMap<>(), new LinkedHashMap<>(), new LinkedHashMap<>());
            publishCheckpoint();
            publishHead(0);
        } else {
            var document = readDocument(file);
            applied = checkpoint = readSequence(document);
            String payload = verify(document, CHECKPOINT_SCHEMA, checkpoint);
            var marker = readDocument(head());
            long committed = readSequence(marker);
            if (committed < checkpoint || !id.toString().equals(verify(marker, HEAD_SCHEMA, committed)))
                throw new IOException("Hytale commit marker does not match the checkpoint or store identity");
            var snapshot = JSON.fromJson(payload, LedgerSnapshot.class);
            if (!id.equals(snapshot.storeId()) || !JSON.toJson(JsonParser.parseString(payload)).equals(payload))
                throw new IOException("Hytale storage identity or encoding differs");
            var rows = index(snapshot.rows(), SavedRow::key);
            var operations = index(snapshot.operations(), SavedReceipt::id);
            var events = index(snapshot.events(), event -> event.pending().event().id());
            for (var row : rows.values()) {
                row.row();
                if (row.npc() != null && bindings.putIfAbsent(row.npc(), row.key()) != null) throw new IOException("Duplicate NPC binding");
            }
            long sequence = 0;
            for (var event : events.values()) {
                if (event.pending().sequence() <= sequence || !operations.containsKey(event.pending().operationId()))
                    throw new IOException("Invalid Hytale outbox sequence");
                sequence = event.pending().sequence();
            }
            state = new State(rows, operations, events);
            outboxSequence = sequence;
            for (var segment : segments()) {
                if (segment.getKey() <= checkpoint) continue;
                if (segment.getKey() > committed) {
                    if (segment.getKey() - committed != 1) throw new IOException("Unexpected Hytale journal tail");
                    uncommittedTail = true;
                    continue;
                }
                if (segment.getKey() != Math.incrementExact(applied)) throw new IOException("Gap in Hytale journal");
                var entry = JSON.fromJson(verify(readDocument(segment.getValue()), JOURNAL_SCHEMA, segment.getKey()), Entry.class);
                validateReplay(entry);
                apply(entry);
                applied = segment.getKey();
            }
            if (applied != committed) throw new IOException("Committed Hytale journal tail is missing");
        }
    }

    public CompletableFuture<LedgerSnapshot> snapshot() {
        return submit(this::currentSnapshot);
    }

    /** Used only on a newly created staging store by the offline migration command. */
    public CompletableFuture<Void> restore(LedgerSnapshot snapshot) {
        return submit(() -> {
            if (!identity.equals(snapshot.storeId()) || !state.rows().isEmpty()
                    || !state.operations().isEmpty() || !state.events().isEmpty())
                throw new IOException("Migration destination must be empty and match the source identity");
            if (applied != 0) throw new IOException("Migration destination has journal history");
            var restored = new State(index(snapshot.rows(), SavedRow::key), index(snapshot.operations(), SavedReceipt::id),
                    index(snapshot.events(), event -> event.pending().event().id()));
            requireJournal();
            publish(file, CHECKPOINT_SCHEMA, applied, JSON.toJson(snapshot));
            state = restored;
            snapshot.rows().forEach(row -> { if (row.npc() != null) bindings.put(row.npc(), row.key()); });
            outboxSequence = snapshot.events().isEmpty() ? 0 : snapshot.events().getLast().pending().sequence();
            return null;
        });
    }

    private Path journal() { return file.resolveSibling(JOURNAL); }
    private Path head() { return file.resolveSibling(HEAD); }
    private static Path staging(Path target) { return target.resolveSibling(target.getFileName() + ".pending"); }

    private LedgerSnapshot currentSnapshot() {
        return new LedgerSnapshot(identity, List.copyOf(state.rows().values()),
                List.copyOf(state.operations().values()), List.copyOf(state.events().values()));
    }

    private List<Map.Entry<Long, Path>> segments() throws IOException {
        requireJournal();
        var entries = new TreeMap<Long, Path>();
        try (var files = Files.newDirectoryStream(journal(), "*.json")) {
            for (var path : files) {
                String name = path.getFileName().toString();
                if (!name.matches("[0-9]{19}\\.json")) throw new IOException("Unknown Hytale journal segment");
                long number = Long.parseLong(name.substring(0, 19));
                if (number == 0 || entries.putIfAbsent(number, path) != null) throw new IOException("Invalid Hytale journal sequence");
            }
        }
        return List.copyOf(entries.entrySet());
    }

    private void append(Entry entry) throws IOException {
        requireJournal();
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            broken = true;
            throw new IOException("Hytale checkpoint is no longer available");
        }
        if (!Files.isRegularFile(head(), LinkOption.NOFOLLOW_LINKS)) {
            broken = true;
            throw new IOException("Hytale commit marker is no longer available");
        }
        if (applied > checkpoint && !Files.isRegularFile(segmentPath(applied), LinkOption.NOFOLLOW_LINKS)) {
            broken = true;
            throw new IOException("Last committed Hytale journal segment is no longer available");
        }
        if (applied - checkpoint >= CHECKPOINT_EVERY) {
            publishCheckpoint();
            boundary.accept(Boundary.CHECKPOINT_PUBLISHED);
            for (var segment : segments())
                if (segment.getKey() <= checkpoint) Files.delete(segment.getValue());
            syncDirectory(journal());
        }
        long next = Math.incrementExact(applied);
        var path = segmentPath(next);
        if (Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            if (!uncommittedTail) throw new IOException("Hytale journal sequence already exists");
            requireRegularOrAbsent(path);
        }
        publish(path, JOURNAL_SCHEMA, next, JSON.toJson(entry));
        publishHead(next);
        apply(entry);
        applied = next;
        uncommittedTail = false;
    }

    private void publishHead(long sequence) throws IOException {
        publish(head(), HEAD_SCHEMA, sequence, identity.toString());
    }

    private Path segmentPath(long sequence) {
        return journal().resolve(String.format(Locale.ROOT, "%019d.json", sequence));
    }

    private void publishCheckpoint() throws IOException {
        requireJournal();
        publish(file, CHECKPOINT_SCHEMA, applied, JSON.toJson(currentSnapshot()));
        checkpoint = applied;
    }

    private void requireJournal() throws IOException {
        if (!Files.isDirectory(journal(), LinkOption.NOFOLLOW_LINKS)) {
            broken = true;
            throw new IOException("Missing or invalid Hytale journal directory");
        }
    }

    private void apply(Entry entry) {
        if (entry.acknowledged() != null) {
            var event = state.events().get(entry.acknowledged());
            state.events().put(entry.acknowledged(), new SavedEvent(event.pending(), true));
            return;
        }
        for (var row : entry.rows()) {
            state.rows().put(row.key(), row);
            if (row.npc() != null) bindings.put(row.npc(), row.key());
        }
        state.operations().put(entry.receipt().id(), entry.receipt());
        for (var event : entry.events()) {
            state.events().put(event.pending().event().id(), event);
            outboxSequence = event.pending().sequence();
        }
    }

    private void validateReplay(Entry entry) throws IOException {
        if (entry == null || !identity.equals(entry.storeId()) || entry.rows() == null || entry.events() == null)
            throw new IOException("Invalid Hytale journal entry");
        if (entry.acknowledged() != null) {
            var old = state.events().get(entry.acknowledged());
            if (old == null || old.delivered() || entry.receipt() != null || !entry.rows().isEmpty() || !entry.events().isEmpty())
                throw new IOException("Invalid Hytale acknowledgement");
            return;
        }
        var receipt = entry.receipt();
        if (receipt == null || state.operations().containsKey(receipt.id())
                || !receipt.receipt().versions().equals(index(entry.rows(), SavedRow::key).values().stream()
                    .collect(java.util.stream.Collectors.toMap(SavedRow::key, SavedRow::version))))
            throw new IOException("Invalid Hytale journal receipt");
        var added = new HashSet<NpcIdentity>();
        for (var row : entry.rows()) {
            row.row();
            var old = state.rows().get(row.key());
            if (row.version().revision() != (old == null ? 0 : Math.incrementExact(old.version().revision()))
                    || (old != null && (!Objects.equals(row.npc(), old.npc()) || row.version().activationEpoch() < old.version().activationEpoch()))
                    || (old == null && row.npc() != null && (bindings.containsKey(row.npc()) || !added.add(row.npc()))))
                throw new IOException("Invalid Hytale journal row");
        }
        long sequence = outboxSequence;
        var known = new HashSet<UUID>();
        for (var event : entry.events()) {
            var pending = event.pending();
            if (event.delivered() || pending.sequence() != ++sequence || !receipt.id().equals(pending.operationId())
                    || state.events().containsKey(pending.event().id()) || !known.add(pending.event().id()))
                throw new IOException("Invalid Hytale journal event");
        }
    }

    private static BsonDocument readDocument(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) > MAX_DOCUMENT_BYTES)
            throw new IOException("Missing or oversized Hytale document");
        var document = BsonUtil.readDocument(path, false).join();
        if (document == null) throw new IOException("Missing Hytale document");
        return document;
    }

    private static long readSequence(BsonDocument document) throws IOException {
        var value = document.get("Sequence");
        if (value == null || !(value.isInt32() || value.isInt64()))
            throw new IOException("Invalid or unsupported Hytale sequence");
        return value.asNumber().longValue();
    }

    private static String verify(BsonDocument document, int schema, long sequence) throws IOException {
        if (!document.keySet().equals(Set.of("Schema", "Sequence", "Payload", "SHA256"))
                || !document.get("Schema").isInt32() || document.getInt32("Schema").getValue() != schema
                || sequence < 0 || readSequence(document) != sequence
                || !document.get("Payload").isString() || !document.get("SHA256").isString())
            throw new IOException("Invalid Hytale storage envelope");
        String payload = document.getString("Payload").getValue();
        if (!digest(schema + ":" + sequence + ":" + payload).equals(document.getString("SHA256").getValue()))
            throw new IOException("Hytale storage digest differs");
        return payload;
    }

    private void publish(Path target, int schema, long sequence, String payload) throws IOException {
        var document = new BsonDocument("Schema", new BsonInt32(schema)).append("Sequence", new BsonInt64(sequence))
                .append("Payload", new BsonString(payload)).append("SHA256", new BsonString(digest(schema + ":" + sequence + ":" + payload)));
        var staging = staging(target);
        try {
            requireRegularOrAbsent(staging);
            requireRegularOrAbsent(staging.resolveSibling(staging.getFileName() + ".tmp"));
            BsonUtil.writeDocument(staging, document, false).join();
            if (Files.size(staging) > MAX_DOCUMENT_BYTES) throw new IOException("Hytale storage document size limit");
            try (var channel = FileChannel.open(staging, StandardOpenOption.WRITE)) { channel.force(true); }
            if (schema == JOURNAL_SCHEMA) boundary.accept(Boundary.JOURNAL_STAGED);
            if (schema == HEAD_SCHEMA) boundary.accept(Boundary.HEAD_STAGED);
            Files.move(staging, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            syncDirectory(target.getParent());
            if (schema == JOURNAL_SCHEMA) boundary.accept(Boundary.JOURNAL_PUBLISHED);
            if (schema == HEAD_SCHEMA) boundary.accept(Boundary.HEAD_PUBLISHED);
        } catch (IOException | RuntimeException failure) {
            broken = true;
            throw failure;
        }
    }

    private static void requireRegularOrAbsent(Path file) throws IOException {
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
            throw new IOException("Invalid Hytale staging path");
    }

    private static void syncDirectory(Path directory) throws IOException {
        try (var channel = FileChannel.open(directory, StandardOpenOption.READ)) { channel.force(true); }
    }

    @Override public UUID storeId() { return identity; }

    @Override public CompletableFuture<Optional<Row>> read(Key key) {
        return submit(() -> Optional.ofNullable(state.rows().get(key)).map(SavedRow::row));
    }

    @Override public CompletableFuture<Optional<Row>> findNpc(NpcIdentity npc) {
        return submit(() -> Optional.ofNullable(bindings.get(npc)).map(state.rows()::get).map(SavedRow::row));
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

            var rows = new ArrayList<SavedRow>();
            var added = new HashSet<NpcIdentity>();
            var revisions = new ArrayList<Revision>();
            for (var change : proposal.changes()) {
                var old = Optional.ofNullable(state.rows().get(change.key()));
                if (!old.map(SavedRow::version).equals(change.expected())) throw new LedgerConflict(STALE_VERSION);
                var npc = change.npc().orElse(null);
                if (old.isPresent() && !Objects.equals(old.orElseThrow().npc(), npc)) throw new LedgerConflict(NPC_BINDING_CHANGED);
                if (old.isEmpty() && npc != null && (bindings.containsKey(npc) || !added.add(npc))) throw new LedgerConflict(NPC_ALREADY_BOUND);
                var version = new Version(old.map(row -> Math.incrementExact(row.version().revision())).orElse(0L), change.activationEpoch());
                rows.add(new SavedRow(change.key(), version, change.format(), change.payload(), npc));
                revisions.add(new Revision(change.key(), version));
            }

            var operation = proposal.operation();
            var saved = new SavedReceipt(operation.id(), new ImmutableBytes(identityHash(operation)), hash, proposal.result(), revisions);
            var events = new ArrayList<SavedEvent>();
            long sequence = outboxSequence;
            for (var event : proposal.events()) {
                if (state.events().containsKey(event.id())) throw new IllegalArgumentException("Outbox event ID already used");
                sequence = Math.incrementExact(sequence);
                events.add(new SavedEvent(new Pending(sequence, operation.id(), event), false));
            }
            append(new Entry(identity, rows, saved, events, null));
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
                append(new Entry(identity, List.of(), null, List.of(), eventId));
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
