package dev.ifelse.zirion.genesis.persistence.sqlite;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.config.ServerConfig;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.persistence.PortableLedger;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.LedgerSnapshot;
import dev.ifelse.zirion.genesis.persistence.LedgerSnapshot.*;
import org.sqlite.SQLiteConfig;
import org.sqlite.SQLiteOpenMode;

import java.io.*;
import java.nio.file.*;
import java.sql.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static dev.ifelse.zirion.genesis.core.persistence.LedgerConflict.Reason.*;
import static dev.ifelse.zirion.genesis.persistence.LedgerHashes.*;

/** Explicit SQLite backend only. No provider auto-selection, domain decoding, permissions, RNG or ECS calls. */
public final class SqliteLedger implements PortableLedger {
    private static final int SCHEMA = 1, APPLICATION = 0x47454e53;
    enum Boundary { AFTER_STATE, AFTER_OUTBOX, AFTER_COMMIT }
    private final UUID identity;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        var thread = new Thread(r, "genesis-sqlite"); thread.setDaemon(true); return thread;
    });
    private final Consumer<Boundary> boundary;
    private Connection connection;
    private boolean broken, closing;
    private CompletableFuture<Void> closeFuture;

    private SqliteLedger(UUID identity, Consumer<Boundary> boundary) { this.identity = Objects.requireNonNull(identity); this.boundary = boundary; }
    public static CompletableFuture<SqliteLedger> create(Path file, UUID newIdentity, ServerConfig.Sqlite config, Duration busyTimeout) {
        return start(file, newIdentity, config, busyTimeout, true, point -> {});
    }
    public static CompletableFuture<SqliteLedger> open(Path file, UUID expectedIdentity, ServerConfig.Sqlite config, Duration busyTimeout) {
        return start(file, expectedIdentity, config, busyTimeout, false, point -> {});
    }
    // Package-private fault seam for process termination tests, absent from configuration/public runtime hooks.
    static CompletableFuture<SqliteLedger> open(Path file, UUID identity, ServerConfig.Sqlite config, Duration busyTimeout, Consumer<Boundary> boundary) {
        return start(file, identity, config, busyTimeout, false, boundary);
    }
    private static CompletableFuture<SqliteLedger> start(Path file, UUID id, ServerConfig.Sqlite config, Duration timeout,
                                                         boolean create, Consumer<Boundary> boundary) {
        Objects.requireNonNull(file); Objects.requireNonNull(config); Objects.requireNonNull(timeout); Objects.requireNonNull(boundary);
        var ledger = new SqliteLedger(id, boundary);
        var result = new CompletableFuture<SqliteLedger>();
        ledger.submit(() -> { ledger.initialize(file, config, timeout, create); return ledger; }).whenComplete((opened, failure) -> {
            if (failure != null) { ledger.closeAsync().whenComplete((ignored, closeError) -> { if (closeError != null) failure.addSuppressed(closeError); result.completeExceptionally(failure); }); }
            else if (!result.complete(opened)) {
                ledger.closeAsync(); // Cancelled open must not orphan a connection/worker.
            }
        });
        return result;
    }
    private void initialize(Path file, ServerConfig.Sqlite config, Duration timeout, boolean create) throws Exception {
        long millis = timeout.toMillis();
        if (millis <= 0 || millis > Integer.MAX_VALUE) throw new IllegalArgumentException("Invalid SQLite busy timeout");
        if (!config.journalMode().name().equals("WAL") || !config.synchronous().name().equals("FULL")) throw new IllegalArgumentException("Durable WAL/FULL required");
        file = file.toAbsolutePath().normalize();
        if (create) {
            Files.createFile(file); // Never overwrite/reinitialize an existing store, even an empty one.
        } else if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) == 0) {
            throw new IOException("Existing database required");
        }
        if (Files.isSymbolicLink(file)) throw new IOException("Database symlink denied");
        var options = new SQLiteConfig(); options.resetOpenMode(SQLiteOpenMode.CREATE); options.setBusyTimeout((int)millis);
        connection = new org.sqlite.JDBC().connect("jdbc:sqlite:" + file.toUri().toASCIIString(), options.toProperties());
        if (!create) verifyIdentity(); // Validate BEFORE any configuration writes or schema initialization.
        execute("PRAGMA foreign_keys=ON"); execute("PRAGMA busy_timeout=" + millis);
        execute("PRAGMA journal_mode=" + config.journalMode().name()); execute("PRAGMA synchronous=" + config.synchronous().name());
        if (!scalar("PRAGMA journal_mode").equalsIgnoreCase("wal") || !scalar("PRAGMA synchronous").equals("2")
                || !scalar("PRAGMA foreign_keys").equals("1")) throw new SQLException("SQLite durability settings unavailable");
        if (create) transaction(() -> {
            execute("CREATE TABLE genesis_meta (singleton INTEGER PRIMARY KEY CHECK(singleton=1), store_id TEXT NOT NULL UNIQUE, schema_version INTEGER NOT NULL)");
            execute("CREATE TABLE state_records (kind TEXT NOT NULL, id TEXT NOT NULL, revision INTEGER NOT NULL CHECK(revision>=0), activation_epoch INTEGER NOT NULL CHECK(activation_epoch>=0), format_id TEXT NOT NULL, format_version INTEGER NOT NULL CHECK(format_version>0), payload BLOB NOT NULL, npc_provider TEXT, npc_world TEXT, npc_entity TEXT, PRIMARY KEY(kind,id), UNIQUE(npc_provider,npc_world,npc_entity), CHECK((npc_provider IS NULL AND npc_world IS NULL AND npc_entity IS NULL) OR (npc_provider IS NOT NULL AND npc_world IS NOT NULL AND npc_entity IS NOT NULL)))");
            execute("CREATE TABLE operations (id TEXT PRIMARY KEY NOT NULL, identity_hash BLOB NOT NULL, proposal_hash BLOB NOT NULL, result BLOB NOT NULL)");
            execute("CREATE TABLE operation_versions (operation_id TEXT NOT NULL REFERENCES operations(id), kind TEXT NOT NULL, id TEXT NOT NULL, revision INTEGER NOT NULL CHECK(revision>=0), activation_epoch INTEGER NOT NULL CHECK(activation_epoch>=0), PRIMARY KEY(operation_id,kind,id))");
            execute("CREATE TABLE outbox (sequence INTEGER PRIMARY KEY AUTOINCREMENT, event_id TEXT NOT NULL UNIQUE, operation_id TEXT NOT NULL REFERENCES operations(id), topic TEXT NOT NULL, format_id TEXT NOT NULL, format_version INTEGER NOT NULL CHECK(format_version>0), payload BLOB NOT NULL, delivered INTEGER NOT NULL DEFAULT 0 CHECK(delivered IN (0,1)))");
            execute("CREATE INDEX outbox_pending ON outbox(delivered,sequence)");
            try (var statement = connection.prepareStatement("INSERT INTO genesis_meta VALUES (1,?,?)")) {
                statement.setString(1, identity.toString()); statement.setInt(2, SCHEMA); statement.executeUpdate();
            }
            execute("PRAGMA application_id=" + APPLICATION); execute("PRAGMA user_version=" + SCHEMA); return null;
        });
        verifyIdentity();
        if (!scalar("PRAGMA quick_check").equals("ok")) throw new SQLException("SQLite integrity check failed");
    }
    private void verifyIdentity() throws SQLException {
        if (!scalar("PRAGMA application_id").equals(Integer.toString(APPLICATION)) || !scalar("PRAGMA user_version").equals(Integer.toString(SCHEMA)))
            throw new SQLException("Unknown database/application/schema; explicit migration required");
        try (var statement = connection.createStatement(); var result = statement.executeQuery("SELECT store_id,schema_version FROM genesis_meta WHERE singleton=1")) {
            if (!result.next() || !identity.toString().equals(result.getString(1)) || result.getInt(2) != SCHEMA || result.next()) throw new SQLException("Store identity/schema mismatch");
        }
    }
    @Override public UUID storeId() { return identity; }
    @Override public CompletableFuture<Optional<Row>> read(Key key) { Objects.requireNonNull(key); return submit(() -> readRow(key)); }
    @Override public CompletableFuture<Optional<Row>> findNpc(NpcIdentity npc) {
        Objects.requireNonNull(npc);
        return submit(() -> {
            Key found;
            try (var statement = connection.prepareStatement("SELECT kind,id FROM state_records WHERE npc_provider=? AND npc_world=? AND npc_entity=?")) {
                statement.setString(1, npc.provider().toString()); statement.setString(2, npc.worldId().toString()); statement.setString(3, npc.entityId().toString());
                try (var result = statement.executeQuery()) {
                    if (!result.next()) return Optional.empty();
                    found = new Key(ContentId.parse(result.getString(1)), UUID.fromString(result.getString(2)));
                }
            }
            return readRow(found);
        });
    }
    private Optional<Row> readRow(Key key) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT revision,activation_epoch,format_id,format_version,payload,npc_provider,npc_world,npc_entity FROM state_records WHERE kind=? AND id=?")) {
            key(statement, 1, key);
            try (var result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                String provider = result.getString(6);
                var npc = provider == null ? Optional.<NpcIdentity>empty() : Optional.of(new NpcIdentity(ContentId.parse(provider), UUID.fromString(result.getString(7)), UUID.fromString(result.getString(8))));
                return Optional.of(new Row(key, new Version(result.getLong(1), result.getLong(2)),
                        new RulesetVersion(ContentId.parse(result.getString(3)), result.getInt(4)), new ImmutableBytes(result.getBytes(5)), npc));
            }
        }
    }
    @Override public CompletableFuture<Optional<Receipt>> lookup(OperationKey operation) {
        Objects.requireNonNull(operation); return submit(() -> lookupReceipt(operation, identityHash(operation), null));
    }
    private Optional<Receipt> lookupReceipt(OperationKey operation, byte[] identityHash, byte[] proposalHash) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT identity_hash,proposal_hash,result FROM operations WHERE id=?")) {
            statement.setString(1, operation.id().toString());
            try (var result = statement.executeQuery()) {
                if (!result.next()) return Optional.empty();
                if (!Arrays.equals(identityHash, result.getBytes(1))) throw new LedgerConflict(OPERATION_ID_COLLISION);
                if (proposalHash != null && !Arrays.equals(proposalHash, result.getBytes(2))) throw new LedgerConflict(PROPOSAL_CHANGED);
                var versions = new TreeMap<Key, Version>();
                try (var rows = connection.prepareStatement("SELECT kind,id,revision,activation_epoch FROM operation_versions WHERE operation_id=?")) {
                    rows.setString(1, operation.id().toString());
                    try (var data = rows.executeQuery()) { while (data.next()) versions.put(new Key(ContentId.parse(data.getString(1)), UUID.fromString(data.getString(2))), new Version(data.getLong(3), data.getLong(4))); }
                }
                return Optional.of(new Receipt(operation.id(), new ImmutableBytes(result.getBytes(3)), versions));
            }
        }
    }
    @Override public CompletableFuture<Receipt> commit(Commit proposal) {
        Objects.requireNonNull(proposal);
        return submit(() -> {
            byte[] identityHash = identityHash(proposal.operation()), proposalHash = proposalHash(proposal);
            Receipt receipt = transaction(() -> {
                var prior = lookupReceipt(proposal.operation(), identityHash, proposalHash);
                if (prior.isPresent()) return prior.get(); // Check retry BEFORE current-record CAS: later operations may have advanced it.
                for (var condition : proposal.preconditions().entrySet()) {
                    if (!readRow(condition.getKey()).map(Row::version).equals(Optional.of(condition.getValue())))
                        throw new LedgerConflict(PRECONDITION_CHANGED);
                }
                try (var statement = connection.prepareStatement("INSERT INTO operations VALUES (?,?,?,?)")) {
                    statement.setString(1, proposal.operation().id().toString()); statement.setBytes(2, identityHash); statement.setBytes(3, proposalHash);
                    statement.setBytes(4, proposal.result().copy()); statement.executeUpdate();
                }
                var versions = new TreeMap<Key, Version>();
                for (Change change : proposal.changes()) {
                    var old = readRow(change.key());
                    if (!old.map(Row::version).equals(change.expected())) throw new LedgerConflict(STALE_VERSION);
                    if (old.isPresent() && !old.get().npc().equals(change.npc())) throw new LedgerConflict(NPC_BINDING_CHANGED);
                    if (old.isEmpty() && change.npc().isPresent() && bindingExists(change.npc().get())) throw new LedgerConflict(NPC_ALREADY_BOUND);
                    var next = new Version(old.isEmpty() ? 0 : Math.incrementExact(old.get().version().revision()), change.activationEpoch());
                    write(change, next, old.isPresent()); versions.put(change.key(), next);
                    try (var statement = connection.prepareStatement("INSERT INTO operation_versions VALUES (?,?,?,?,?)")) {
                        statement.setString(1, proposal.operation().id().toString()); key(statement, 2, change.key());
                        statement.setLong(4, next.revision()); statement.setLong(5, next.activationEpoch()); statement.executeUpdate();
                    }
                }
                boundary.accept(Boundary.AFTER_STATE);
                for (Event event : proposal.events()) {
                    try (var statement = connection.prepareStatement("INSERT INTO outbox(event_id,operation_id,topic,format_id,format_version,payload) VALUES (?,?,?,?,?,?)")) {
                        statement.setString(1, event.id().toString()); statement.setString(2, proposal.operation().id().toString()); statement.setString(3, event.topic().toString());
                        statement.setString(4, event.format().id().toString()); statement.setInt(5, event.format().version()); statement.setBytes(6, event.payload().copy()); statement.executeUpdate();
                    }
                }
                boundary.accept(Boundary.AFTER_OUTBOX);
                return new Receipt(proposal.operation().id(), proposal.result(), versions);
            });
            boundary.accept(Boundary.AFTER_COMMIT); // An interrupted acknowledgement is recovered by lookup, never by repeating RNG.
            return receipt;
        });
    }
    private boolean bindingExists(NpcIdentity npc) throws SQLException {
        try (var statement = connection.prepareStatement("SELECT 1 FROM state_records WHERE npc_provider=? AND npc_world=? AND npc_entity=?")) {
            statement.setString(1, npc.provider().toString()); statement.setString(2, npc.worldId().toString()); statement.setString(3, npc.entityId().toString());
            try (var result = statement.executeQuery()) { return result.next(); }
        }
    }
    private void write(Change change, Version next, boolean update) throws SQLException {
        String sql = update ? "UPDATE state_records SET revision=?,activation_epoch=?,format_id=?,format_version=?,payload=?,npc_provider=?,npc_world=?,npc_entity=? WHERE kind=? AND id=? AND revision=? AND activation_epoch=?"
                : "INSERT INTO state_records(revision,activation_epoch,format_id,format_version,payload,npc_provider,npc_world,npc_entity,kind,id) VALUES (?,?,?,?,?,?,?,?,?,?)";
        try (var statement = connection.prepareStatement(sql)) {
            statement.setLong(1, next.revision()); statement.setLong(2, next.activationEpoch()); statement.setString(3, change.format().id().toString());
            statement.setInt(4, change.format().version()); statement.setBytes(5, change.payload().copy());
            if (change.npc().isPresent()) {
                var npc = change.npc().get(); statement.setString(6, npc.provider().toString()); statement.setString(7, npc.worldId().toString()); statement.setString(8, npc.entityId().toString());
            } else { statement.setNull(6, Types.VARCHAR); statement.setNull(7, Types.VARCHAR); statement.setNull(8, Types.VARCHAR); }
            key(statement, 9, change.key());
            if (update) { statement.setLong(11, change.expected().orElseThrow().revision()); statement.setLong(12, change.expected().orElseThrow().activationEpoch()); }
            if (statement.executeUpdate() != 1) throw new LedgerConflict(STALE_VERSION);
        }
    }
    public CompletableFuture<LedgerSnapshot> snapshot() {
        return submit(() -> transaction(() -> {
            var keys = new ArrayList<Key>();
            try (var statement = connection.createStatement(); var records = statement.executeQuery("SELECT kind,id FROM state_records")) {
                while (records.next()) keys.add(new Key(ContentId.parse(records.getString(1)), UUID.fromString(records.getString(2))));
            }
            var rows = new ArrayList<SavedRow>();
            for (var key : keys) {
                var row = readRow(key).orElseThrow();
                rows.add(new SavedRow(key, row.version(), row.format(), row.payload(), row.npc().orElse(null)));
            }
            var versions = new HashMap<UUID, List<Revision>>();
            try (var statement = connection.createStatement(); var records = statement.executeQuery(
                    "SELECT operation_id,kind,id,revision,activation_epoch FROM operation_versions")) {
                while (records.next()) {
                    var operation = UUID.fromString(records.getString(1));
                    var key = new Key(ContentId.parse(records.getString(2)), UUID.fromString(records.getString(3)));
                    versions.computeIfAbsent(operation, ignored -> new ArrayList<>()).add(
                            new Revision(key, new Version(records.getLong(4), records.getLong(5))));
                }
            }
            var operations = new ArrayList<SavedReceipt>();
            try (var statement = connection.createStatement(); var records = statement.executeQuery(
                    "SELECT id,identity_hash,proposal_hash,result FROM operations")) {
                while (records.next()) {
                    var id = UUID.fromString(records.getString(1));
                    var revisions = versions.remove(id);
                    operations.add(new SavedReceipt(id, new ImmutableBytes(records.getBytes(2)), new ImmutableBytes(records.getBytes(3)),
                            new ImmutableBytes(records.getBytes(4)), revisions == null ? List.of() : revisions));
                }
            }
            if (!versions.isEmpty()) throw new SQLException("Orphaned operation versions");
            var events = new ArrayList<SavedEvent>();
            try (var statement = connection.createStatement(); var records = statement.executeQuery(
                    "SELECT sequence,operation_id,event_id,topic,format_id,format_version,payload,delivered FROM outbox")) {
                while (records.next()) {
                    var event = new Event(UUID.fromString(records.getString(3)), ContentId.parse(records.getString(4)),
                            new RulesetVersion(ContentId.parse(records.getString(5)), records.getInt(6)), new ImmutableBytes(records.getBytes(7)));
                    events.add(new SavedEvent(new Pending(records.getLong(1), UUID.fromString(records.getString(2)), event),
                            records.getInt(8) != 0));
                }
            }
            return new LedgerSnapshot(identity, rows, operations, events);
        }));
    }

    /** Used only on a newly created staging store by the offline migration command. */
    public CompletableFuture<Void> restore(LedgerSnapshot snapshot) {
        return submit(() -> transaction(() -> {
            if (!identity.equals(snapshot.storeId()) || !scalar(
                    "SELECT EXISTS(SELECT 1 FROM state_records) OR EXISTS(SELECT 1 FROM operations) OR EXISTS(SELECT 1 FROM outbox)").equals("0"))
                throw new SQLException("Migration destination must be empty and match the source identity");
            for (var row : snapshot.rows()) {
                var change = new Change(row.key(), Optional.empty(), row.version().activationEpoch(), row.format(),
                        row.payload(), Optional.ofNullable(row.npc()));
                write(change, row.version(), false);
            }
            try (var operation = connection.prepareStatement("INSERT INTO operations VALUES (?,?,?,?)");
                 var version = connection.prepareStatement("INSERT INTO operation_versions VALUES (?,?,?,?,?)")) {
                for (var receipt : snapshot.operations()) {
                    operation.setString(1, receipt.id().toString());
                    operation.setBytes(2, receipt.identity().copy());
                    operation.setBytes(3, receipt.proposal().copy());
                    operation.setBytes(4, receipt.result().copy());
                    operation.executeUpdate();
                    for (var revision : receipt.versions()) {
                        version.setString(1, receipt.id().toString());
                        key(version, 2, revision.key());
                        version.setLong(4, revision.version().revision());
                        version.setLong(5, revision.version().activationEpoch());
                        version.executeUpdate();
                    }
                }
            }
            try (var statement = connection.prepareStatement(
                    "INSERT INTO outbox(sequence,event_id,operation_id,topic,format_id,format_version,payload,delivered) VALUES (?,?,?,?,?,?,?,?)")) {
                for (var entry : snapshot.events()) {
                    var pending = entry.pending();
                    var event = pending.event();
                    statement.setLong(1, pending.sequence());
                    statement.setString(2, event.id().toString());
                    statement.setString(3, pending.operationId().toString());
                    statement.setString(4, event.topic().toString());
                    statement.setString(5, event.format().id().toString());
                    statement.setInt(6, event.format().version());
                    statement.setBytes(7, event.payload().copy());
                    statement.setInt(8, entry.delivered() ? 1 : 0);
                    statement.executeUpdate();
                }
            }
            return null;
        }));
    }

    @Override public CompletableFuture<List<Pending>> pending(int limit) {
        return pendingAfter(0, Set.of(), limit);
    }

    @Override public CompletableFuture<List<Pending>> pendingAfter(long sequence, Set<ContentId> topics, int limit) {
        if (sequence < 0 || limit <= 0) throw new IllegalArgumentException("Invalid outbox page");
        var filter = List.copyOf(topics);
        return submit(() -> {
            var events = new ArrayList<Pending>();
            String sql = "SELECT sequence,operation_id,event_id,topic,format_id,format_version,payload FROM outbox WHERE delivered=0 AND sequence>?";
            if (!filter.isEmpty()) sql += " AND topic IN (" + String.join(",", Collections.nCopies(filter.size(), "?")) + ")";
            try (var statement = connection.prepareStatement(sql + " ORDER BY sequence LIMIT ?")) {
                statement.setLong(1, sequence);
                for (int i = 0; i < filter.size(); i++) statement.setString(i + 2, filter.get(i).toString());
                statement.setInt(filter.size() + 2, limit);
                try (var result = statement.executeQuery()) {
                    while (result.next()) {
                        events.add(
                                new Pending(
                                        result.getLong(1),
                                        UUID.fromString(result.getString(2)),
                                        new Event(
                                                UUID.fromString(result.getString(3)),
                                                ContentId.parse(result.getString(4)),
                                                new RulesetVersion(ContentId.parse(result.getString(5)), result.getInt(6)),
                                                new ImmutableBytes(result.getBytes(7)))));
                    }
                }
            }
            return List.copyOf(events);
        });
    }
    @Override public CompletableFuture<Boolean> acknowledge(UUID eventId) {
        Objects.requireNonNull(eventId);
        return submit(() -> transaction(() -> {
            try (var statement = connection.prepareStatement("UPDATE outbox SET delivered=1 WHERE event_id=?")) {
                statement.setString(1, eventId.toString()); return statement.executeUpdate() == 1;
            }
        }));
    }
    private static void key(PreparedStatement statement, int index, Key key) throws SQLException { statement.setString(index, key.kind().toString()); statement.setString(index + 1, key.id().toString()); }
    private void execute(String sql) throws SQLException { try (var statement = connection.createStatement()) { statement.execute(sql); } }
    private String scalar(String sql) throws SQLException {
        try (var statement = connection.createStatement(); var result = statement.executeQuery(sql)) {
            if (!result.next()) throw new SQLException("Missing SQLite metadata"); return result.getString(1);
        }
    }
    @FunctionalInterface private interface Work<T> { T run() throws Exception; }
    private <T> T transaction(Work<T> work) throws Exception {
        execute("BEGIN IMMEDIATE");
        try { T result = work.run(); execute("COMMIT"); return result; }
        catch (Exception | Error failure) {
            try { execute("ROLLBACK"); } catch (SQLException rollback) { broken = true; failure.addSuppressed(rollback); }
            throw failure;
        }
    }
    private synchronized <T> CompletableFuture<T> submit(Work<T> work) {
        if (closing) return CompletableFuture.failedFuture(new IllegalStateException("Ledger closing"));
        var result = new CompletableFuture<T>();
        worker.execute(() -> {
            try { if (broken) throw new SQLException("Ledger requires explicit recovery"); result.complete(work.run()); }
            catch (Throwable failure) { result.completeExceptionally(failure); }
        });
        return result;
    }
    @Override public synchronized CompletableFuture<Void> closeAsync() {
        if (closeFuture != null) return closeFuture;
        closing = true; closeFuture = new CompletableFuture<>();
        worker.execute(() -> {
            try { if (connection != null) connection.close(); closeFuture.complete(null); }
            catch (SQLException failure) { closeFuture.completeExceptionally(failure); }
        });
        worker.shutdown(); return closeFuture;
    }
}
