package dev.ifelse.zirion.genesis.persistence.rocksdb;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.LedgerSnapshot;
import dev.ifelse.zirion.genesis.persistence.LedgerSnapshot.*;
import dev.ifelse.zirion.genesis.persistence.PortableLedger;
import dev.ifelse.zirion.genesis.persistence.rocksdb.RocksCommitHead.Stamp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static dev.ifelse.zirion.genesis.core.persistence.LedgerConflict.Reason.*;
import static dev.ifelse.zirion.genesis.persistence.LedgerHashes.*;
import static dev.ifelse.zirion.genesis.persistence.LedgerJson.CODEC;

/** Genesis keyspace in the RocksDB engine bundled with Hytale. */
public final class RocksLedger implements PortableLedger {
    public static final String DIRECTORY = "genesis-rocksdb";
    private static final String META = "meta";
    private static final String SEQUENCE = "sequence";
    private static final String COMMIT = "commit";
    private static final String ROW = "row/", RECEIPT = "receipt/", EVENT = "event/", PENDING = "pending/", NPC = "npc/";
    enum Boundary { BEFORE_WRITE, AFTER_WRITE, HEAD_STAGED, HEAD_RENAMED, AFTER_HEAD }
    private final UUID identity;
    private final RocksStore store;
    private final RocksCommitHead head;
    private final Consumer<Boundary> boundary;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        var thread = new Thread(r, "genesis-rocksdb");
        thread.setDaemon(true);
        return thread;
    });
    private long outboxSequence;
    private Stamp committed;
    private boolean broken;
    private CompletableFuture<Void> closed;

    /** Check the game's native dependency before reserving paths for a new store. */
    public static void requireAvailable() throws IOException {
        RocksStore.checkAvailable();
    }

    public static RocksLedger create(Path directory, UUID identity) throws IOException {
        return new RocksLedger(directory, identity, true, point -> {});
    }

    public static RocksLedger open(Path directory, UUID identity) throws IOException {
        return open(directory, identity, point -> {});
    }

    /** Offline helper for the migrator. The caller verifies the old format against a known-good digest. */
    public static LedgerSnapshot migrationSnapshot(Path copy, UUID identity, boolean verifyLegacy) throws IOException {
        if (verifyLegacy && Files.notExists(copy.resolve(RocksCommitHead.FILE), LinkOption.NOFOLLOW_LINKS)) {
            try (var store = new RocksStore(copy, false)) {
                var meta = store.get(META);
                if (meta == null || !("genesis-rocksdb-v1/" + identity).equals(decode(meta, String.class)))
                    throw new IOException("Missing RocksDB commit marker for this store schema");
                return snapshot(store, identity);
            }
        }
        var ledger = open(copy, identity);
        try { return ledger.snapshot().join(); }
        finally { ledger.closeAsync().join(); }
    }

    static RocksLedger open(Path directory, UUID identity, Consumer<Boundary> boundary) throws IOException {
        return new RocksLedger(directory, identity, false, boundary);
    }

    private RocksLedger(Path directory, UUID identity, boolean create, Consumer<Boundary> boundary) throws IOException {
        this.identity = Objects.requireNonNull(identity);
        this.boundary = boundary;
        head = new RocksCommitHead(directory, identity);
        var acknowledged = create ? Stamp.first() : head.read();
        store = new RocksStore(directory, create);
        try {
            String metadata = "genesis-rocksdb-v2/" + identity;
            if (create) {
                store.write(batch -> {
                    put(batch, META, metadata);
                    put(batch, SEQUENCE, 0L);
                    put(batch, COMMIT, acknowledged);
                }, () -> {}, () -> {});
                head.publish(acknowledged, () -> {}, () -> {});
            }
            if (!metadata.equals(get(META, String.class))) throw new IOException("RocksDB store identity/schema mismatch");
            var recovered = get(COMMIT, Stamp.class);
            if (!acknowledged.equals(recovered)) {
                if (recovered == null || !recovered.follows(acknowledged))
                    throw new IOException("RocksDB commit marker does not match recovered state. Confirmed WAL data may be missing.");
                // The synchronous batch reached disk before its marker. Publish its stamp before accepting new work.
                head.publish(recovered, () -> {}, () -> {});
            }
            committed = recovered;
            var sequence = get(SEQUENCE, Long.class);
            if (sequence == null || sequence < 0) throw new IOException("Missing or invalid RocksDB outbox sequence");
            outboxSequence = sequence;
        } catch (IOException | RuntimeException | Error failure) {
            store.close();
            throw failure;
        }
    }

    @Override public UUID storeId() { return identity; }

    @Override public CompletableFuture<Optional<Row>> read(Key key) {
        return submit(() -> Optional.ofNullable(row(key)).map(SavedRow::row));
    }

    @Override public CompletableFuture<Optional<Row>> findNpc(NpcIdentity npc) {
        return submit(() -> {
            var key = get(npcKey(npc), Key.class);
            if (key == null) return Optional.empty();
            var row = row(key);
            if (row == null || !npc.equals(row.npc())) throw new IOException("RocksDB NPC index differs");
            return Optional.of(row.row());
        });
    }

    @Override public CompletableFuture<Optional<Receipt>> lookup(OperationKey operation) {
        return submit(() -> Optional.ofNullable(receipt(operation, null)).map(SavedReceipt::receipt));
    }

    private SavedReceipt receipt(OperationKey operation, ImmutableBytes hash) throws IOException {
        var saved = get(RECEIPT + operation.id(), SavedReceipt.class);
        if (saved == null) return null;
        if (!operation.id().equals(saved.id())) throw new IOException("RocksDB receipt key differs");
        if (!saved.identity().equals(new ImmutableBytes(identityHash(operation)))) throw new LedgerConflict(OPERATION_ID_COLLISION);
        if (hash != null && !saved.proposal().equals(hash)) throw new LedgerConflict(PROPOSAL_CHANGED);
        return saved;
    }

    @Override public CompletableFuture<Receipt> commit(Commit proposal) {
        return submit(() -> {
            var operation = proposal.operation();
            var hash = new ImmutableBytes(proposalHash(proposal));
            var previous = receipt(operation, hash);
            if (previous != null) return previous.receipt();

            for (var condition : proposal.preconditions().entrySet()) {
                var old = row(condition.getKey());
                if (old == null || !old.version().equals(condition.getValue())) throw new LedgerConflict(PRECONDITION_CHANGED);
            }
            var rows = new ArrayList<SavedRow>();
            var revisions = new ArrayList<Revision>();
            var claimed = new HashSet<NpcIdentity>();
            for (var change : proposal.changes()) {
                var old = row(change.key());
                if (!Optional.ofNullable(old).map(SavedRow::version).equals(change.expected()))
                    throw new LedgerConflict(STALE_VERSION);
                var npc = change.npc().orElse(null);
                if (old != null && !Objects.equals(old.npc(), npc)) throw new LedgerConflict(NPC_BINDING_CHANGED);
                if (old == null && npc != null && (!claimed.add(npc) || store.get(npcKey(npc)) != null))
                    throw new LedgerConflict(NPC_ALREADY_BOUND);
                var version = new Version(old == null ? 0 : Math.incrementExact(old.version().revision()), change.activationEpoch());
                rows.add(new SavedRow(change.key(), version, change.format(), change.payload(), npc));
                revisions.add(new Revision(change.key(), version));
            }

            var saved = new SavedReceipt(operation.id(), new ImmutableBytes(identityHash(operation)), hash, proposal.result(), revisions);
            long sequence = outboxSequence;
            var events = new ArrayList<SavedEvent>();
            for (var event : proposal.events()) {
                if (store.get(EVENT + event.id()) != null) throw new IllegalArgumentException("Outbox event ID already used");
                sequence = Math.incrementExact(sequence);
                events.add(new SavedEvent(new Pending(sequence, operation.id(), event), false));
            }
            long next = sequence;
            write(batch -> {
                rows.forEach(row -> putRow(batch, row));
                put(batch, RECEIPT + saved.id(), saved);
                events.forEach(event -> putEvent(batch, event));
                if (next != outboxSequence) put(batch, SEQUENCE, next);
            });
            outboxSequence = next;
            return saved.receipt();
        });
    }

    @Override public CompletableFuture<List<Pending>> pending(int limit) { return pendingAfter(0, Set.of(), limit); }

    @Override public CompletableFuture<List<Pending>> pendingAfter(long sequence, Set<ContentId> topics, int limit) {
        if (sequence < 0 || limit <= 0) throw new IllegalArgumentException("Invalid outbox page");
        var filter = Set.copyOf(topics);
        return submit(() -> {
            var values = new ArrayList<Pending>();
            if (sequence < outboxSequence) {
                store.scan(PENDING, pendingKey(sequence + 1), (key, value) -> {
                    var id = decode(value, UUID.class);
                    var saved = event(id);
                    if (saved == null || saved.delivered() || !key.equals(pendingKey(saved.pending().sequence())))
                        throw new IOException("RocksDB pending index differs");
                    var pending = saved.pending();
                    if (filter.isEmpty() || filter.contains(pending.event().topic())) values.add(pending);
                    return values.size() < limit;
                });
            }
            return List.copyOf(values);
        });
    }

    @Override public CompletableFuture<Boolean> acknowledge(UUID eventId) {
        return submit(() -> {
            var saved = event(eventId);
            if (saved == null) return false;
            if (!saved.delivered()) write(batch -> {
                putEvent(batch, new SavedEvent(saved.pending(), true));
                batch.delete(pendingKey(saved.pending().sequence()));
            });
            return true;
        });
    }

    @Override public CompletableFuture<LedgerSnapshot> snapshot() {
        return submit(() -> snapshot(store, identity));
    }

    private static LedgerSnapshot snapshot(RocksStore store, UUID identity) throws IOException {
        return new LedgerSnapshot(identity, collect(store, ROW, SavedRow.class),
                collect(store, RECEIPT, SavedReceipt.class), collect(store, EVENT, SavedEvent.class));
    }

    @Override public CompletableFuture<Void> restore(LedgerSnapshot snapshot) {
        return submit(() -> {
            if (!identity.equals(snapshot.storeId()) || outboxSequence != 0
                    || !collect(store, ROW, SavedRow.class).isEmpty() || !collect(store, RECEIPT, SavedReceipt.class).isEmpty())
                throw new IOException("Migration destination must be empty and match the source identity");
            LedgerSnapshot.index(snapshot.rows(), SavedRow::key);
            var receipts = LedgerSnapshot.index(snapshot.operations(), SavedReceipt::id);
            LedgerSnapshot.index(snapshot.events(), event -> event.pending().event().id());
            var bindings = new HashSet<NpcIdentity>();
            for (var row : snapshot.rows()) {
                row.row();
                if (row.npc() != null && !bindings.add(row.npc())) throw new IOException("Duplicate migrated NPC");
            }
            long sequence = 0;
            for (var saved : snapshot.events()) {
                if (saved.pending().sequence() <= sequence || !receipts.containsKey(saved.pending().operationId()))
                    throw new IOException("Invalid migrated event sequence");
                sequence = saved.pending().sequence();
            }
            long next = sequence;
            write(batch -> {
                snapshot.rows().forEach(row -> putRow(batch, row));
                snapshot.operations().forEach(receipt -> put(batch, RECEIPT + receipt.id(), receipt));
                snapshot.events().forEach(event -> putEvent(batch, event));
                put(batch, SEQUENCE, next);
            });
            outboxSequence = next;
            return null;
        });
    }

    private SavedRow row(Key key) throws IOException {
        var row = get(rowKey(key), SavedRow.class);
        if (row != null && !key.equals(row.key())) throw new IOException("RocksDB row key differs");
        return row;
    }

    private SavedEvent event(UUID id) throws IOException {
        var event = get(EVENT + id, SavedEvent.class);
        if (event != null && !id.equals(event.pending().event().id())) throw new IOException("RocksDB event key differs");
        return event;
    }

    private static <T> List<T> collect(RocksStore store, String prefix, Class<T> type) throws IOException {
        var values = new ArrayList<T>();
        store.scan(prefix, prefix, (key, value) -> values.add(decode(value, type)));
        return values;
    }

    private void write(RocksStore.Update update) throws IOException {
        try {
            if (!committed.equals(head.read())) throw new IOException("RocksDB commit marker changed during use");
            var next = committed.next();
            store.write(batch -> {
                update.prepare(batch);
                put(batch, COMMIT, next);
            }, () -> boundary.accept(Boundary.BEFORE_WRITE), () -> boundary.accept(Boundary.AFTER_WRITE));
            head.publish(next, () -> boundary.accept(Boundary.HEAD_STAGED), () -> boundary.accept(Boundary.HEAD_RENAMED));
            committed = next;
            boundary.accept(Boundary.AFTER_HEAD);
        } catch (IOException | RuntimeException failure) {
            broken = true;
            throw failure;
        }
    }

    private <T> T get(String key, Class<T> type) throws IOException {
        byte[] value = store.get(key);
        return value == null ? null : decode(value, type);
    }

    private static <T> T decode(byte[] value, Class<T> type) throws IOException {
        try {
            return Objects.requireNonNull(CODEC.fromJson(new String(value, StandardCharsets.UTF_8), type));
        } catch (RuntimeException failure) {
            throw new IOException("Invalid RocksDB ledger record", failure);
        }
    }

    private static void putRow(RocksStore.Batch batch, SavedRow row) {
        put(batch, rowKey(row.key()), row);
        if (row.npc() != null) put(batch, npcKey(row.npc()), row.key());
    }

    private static void putEvent(RocksStore.Batch batch, SavedEvent event) {
        var pending = event.pending();
        put(batch, EVENT + pending.event().id(), event);
        if (!event.delivered()) put(batch, pendingKey(pending.sequence()), pending.event().id());
    }

    private static String rowKey(Key key) { return ROW + key.id() + "/" + key.kind(); }
    private static String npcKey(NpcIdentity npc) { return NPC + npc.worldId() + "/" + npc.entityId() + "/" + npc.provider(); }
    private static String pendingKey(long sequence) { return PENDING + HexFormat.of().toHexDigits(sequence); }

    private static void put(RocksStore.Batch batch, String key, Object value) {
        batch.put(key, CODEC.toJson(value).getBytes(StandardCharsets.UTF_8));
    }

    @FunctionalInterface
    private interface Work<T> { T run() throws IOException; }

    private synchronized <T> CompletableFuture<T> submit(Work<T> work) {
        if (closed != null) return CompletableFuture.failedFuture(new IllegalStateException("Ledger closing"));
        var result = new CompletableFuture<T>();
        worker.execute(() -> {
            try {
                if (broken) throw new IOException("RocksDB storage requires explicit recovery");
                result.complete(work.run());
            } catch (Throwable failure) {
                if (failure instanceof IOException || failure instanceof Error) broken = true;
                result.completeExceptionally(failure);
            }
        });
        return result;
    }

    @Override public synchronized CompletableFuture<Void> closeAsync() {
        if (closed == null) {
            closed = new CompletableFuture<>();
            worker.execute(() -> {
                try { store.close(); closed.complete(null); }
                catch (Throwable failure) { closed.completeExceptionally(failure); }
            });
            worker.shutdown();
        }
        return closed.copy();
    }
}
