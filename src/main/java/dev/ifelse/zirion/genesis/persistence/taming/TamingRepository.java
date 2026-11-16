package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.genetics.*;
import dev.ifelse.zirion.genesis.core.persistence.*;
import dev.ifelse.zirion.genesis.core.taming.TamingResolver;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

import static dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;

/** Private typed storage, not a contact/action endpoint. Caller still owns admission, items and ECS reconciliation. */
public final class TamingRepository {
    public record StoredCandidate(Version version, CandidateSnapshot snapshot) {}
    public record StoredSession(Version version, TamingSessionSnapshot snapshot) {
        public boolean requiresFreshAdmission() { return true; }
    }
    private record CandidateRow(Row row, CandidateSnapshot snapshot) { StoredCandidate stored() { return new StoredCandidate(row.version(), snapshot); } }
    private static final ContentId CANDIDATES = id("wild_candidate"), SESSIONS = id("taming_session"), SLOTS = id("taming_session_slot");
    private final StateLedger ledger;
    private final Executor codecExecutor;
    public TamingRepository(StateLedger ledger, Executor codecExecutor) {
        this.ledger = Objects.requireNonNull(ledger); this.codecExecutor = Objects.requireNonNull(codecExecutor);
    }
    private static ContentId id(String value) { return ContentId.parse("genesis:" + value); }
    private static Key candidateKey(UUID value) { return new Key(CANDIDATES, value); }
    private static Key sessionKey(UUID value) { return new Key(SESSIONS, value); }
    private static Key slotKey(UUID value) { return new Key(SLOTS, value); }
    private static void format(Row row, RulesetVersion format, boolean bound) {
        if (!row.format().equals(format) || row.version().activationEpoch() != 0 || row.npc().isPresent() != bound) throw new IllegalArgumentException("Unsupported typed record envelope");
    }
    private CandidateRow candidate(Row row) {
        format(row, TamingSnapshots.CANDIDATE, true); var snapshot = TamingSnapshots.candidate(row.payload()); var value = snapshot.candidate();
        if (!row.key().equals(candidateKey(value.candidateId())) || !row.npc().orElseThrow().equals(value.npc())) throw new IllegalArgumentException("Candidate row identity differs");
        return new CandidateRow(row, snapshot);
    }
    private CompletableFuture<CandidateRow> requiredCandidate(UUID id) {
        return ledger.read(candidateKey(id)).thenApplyAsync(row -> candidate(row.orElseThrow(() -> new IllegalArgumentException("Candidate missing"))), codecExecutor);
    }
    public CompletableFuture<Optional<StoredCandidate>> findCandidate(NpcIdentity npc) {
        return ledger.findNpc(npc).thenApplyAsync(row -> row.map(value -> candidate(value).stored()), codecExecutor);
    }
    public CompletableFuture<Optional<StoredCandidate>> loadCandidate(UUID candidateId) {
        return ledger.read(candidateKey(candidateId)).thenApplyAsync(row -> row.map(value -> candidate(value).stored()), codecExecutor);
    }
    /** Supplier runs only for a missing candidate, off tick. Existing persisted identity wins over new seeds/IDs/policies. */
    public CompletableFuture<StoredCandidate> observe(UUID operationId, UUID actor, NpcIdentity npc, ContentId founder,
                                                        Supplier<CandidateSnapshot> proposal) {
        var request = SnapshotBinary.encode(0x4f425356, out -> { out.npc(npc); out.id(founder); });
        var operation = new OperationKey(operationId, actor, id("observe_candidate"), request);
        return ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return observedReceipt(prior.get(), npc, founder);
            return ledger.findNpc(npc).thenComposeAsync(found -> {
                if (found.isPresent()) return rememberObservation(operation, candidate(found.get()), npc, founder);
                var snapshot = Objects.requireNonNull(proposal.get()); var value = snapshot.candidate();
                if (!value.npc().equals(npc) || !value.founder().equals(founder)) throw new IllegalArgumentException("Observation proposal identity differs");
                var bytes = TamingSnapshots.candidate(snapshot);
                var change = new Change(candidateKey(value.candidateId()), Optional.empty(), 0, TamingSnapshots.CANDIDATE, bytes, Optional.of(npc));
                return commit(new Commit(operation, List.of(change), List.of(), bytes))
                        .thenComposeAsync(receipt -> observedReceipt(receipt, npc, founder), codecExecutor)
                        .exceptionallyComposeAsync(failure -> {
                            if (!(cause(failure) instanceof LedgerConflict conflict) || conflict.reason() != LedgerConflict.Reason.NPC_ALREADY_BOUND
                                    && conflict.reason() != LedgerConflict.Reason.STALE_VERSION) return CompletableFuture.failedFuture(cause(failure));
                            // Another first observation may have won; never generate another candidate or overwrite its bytes.
                            return ledger.lookup(operation).thenComposeAsync(done -> {
                                if (done.isPresent()) return observedReceipt(done.get(), npc, founder);
                                return ledger.findNpc(npc).thenComposeAsync(winner -> {
                                    if (winner.isEmpty()) return CompletableFuture.failedFuture(cause(failure));
                                    return rememberObservation(operation, candidate(winner.get()), npc, founder);
                                }, codecExecutor);
                            }, codecExecutor);
                        }, codecExecutor);
            }, codecExecutor);
        }, codecExecutor);
    }
    private CompletableFuture<StoredCandidate> rememberObservation(OperationKey operation, CandidateRow row, NpcIdentity npc, ContentId founder) {
        sameNpc(row.snapshot(), npc, founder);
        return commit(new Commit(operation, List.of(), List.of(), row.row().payload()))
                .thenComposeAsync(receipt -> observedReceipt(receipt, npc, founder), codecExecutor);
    }
    private CompletableFuture<StoredCandidate> observedReceipt(Receipt receipt, NpcIdentity npc, ContentId founder) {
        var snapshot = TamingSnapshots.candidate(receipt.result()); sameNpc(snapshot, npc, founder);
        return requiredCandidate(snapshot.candidate().candidateId()).thenApplyAsync(current -> {
            if (!current.row().payload().equals(receipt.result())) throw new IllegalArgumentException("Immutable candidate changed"); return current.stored();
        }, codecExecutor);
    }
    private static void sameNpc(CandidateSnapshot snapshot, NpcIdentity npc, ContentId founder) {
        if (!snapshot.candidate().npc().equals(npc) || !snapshot.candidate().founder().equals(founder)) throw new IllegalArgumentException("Existing candidate identity/species differs");
    }
    private static void known(CandidateSnapshot candidate, TamingSessionSnapshot session) {
        if (!candidate.extensions().isEmpty() || !session.extensions().isEmpty()) throw new IllegalArgumentException("Dependent operation requires unsupported extensions");
    }
    public CompletableFuture<StoredSession> begin(UUID operationId, TamingSessionSnapshot initial) {
        var request = SnapshotBinary.encode(0x53544152, out -> { out.uuid(initial.candidateId()); out.uuid(initial.sessionId()); });
        var operation = new OperationKey(operationId, initial.actorId(), id("begin_taming_session"), request);
        return ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return sessionReceipt(prior.get(), initial.candidateId(), initial.sessionId(), initial.actorId());
            return requiredCandidate(initial.candidateId()).thenComposeAsync(candidate -> {
                known(candidate.snapshot(), initial);
                if (!new TamingResolver(initial.state().context()).start().equals(initial.state())) throw new IllegalArgumentException("Session must start at its retained initial state");
                var payload = TamingSnapshots.session(initial, candidate.snapshot());
                var changes = List.of(candidateFence(candidate), new Change(slotKey(initial.candidateId()), Optional.empty(), 0, TamingSnapshots.SLOT,
                                TamingSnapshots.slot(initial.candidateId(), initial.sessionId()), Optional.empty()),
                        new Change(sessionKey(initial.sessionId()), Optional.empty(), 0, TamingSnapshots.SESSION, payload, Optional.empty()));
                return commit(new Commit(operation, changes, List.of(), payload))
                        .thenComposeAsync(receipt -> sessionReceipt(receipt, initial.candidateId(), initial.sessionId(), initial.actorId()), codecExecutor);
            }, codecExecutor);
        }, codecExecutor);
    }
    public CompletableFuture<Optional<StoredSession>> loadSession(UUID sessionId) {
        return ledger.read(sessionKey(sessionId)).thenComposeAsync(row -> {
            if (row.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
            return decodeSession(row.get()).thenApply(Optional::of);
        }, codecExecutor);
    }
    public CompletableFuture<Optional<StoredSession>> currentSession(UUID candidateId) {
        return ledger.read(slotKey(candidateId)).thenComposeAsync(slot -> {
            if (slot.isEmpty()) return CompletableFuture.completedFuture(Optional.empty());
            format(slot.get(), TamingSnapshots.SLOT, false); var sessionId = TamingSnapshots.slot(slot.get().payload(), candidateId);
            return loadSession(sessionId).thenApplyAsync(found -> {
                if (found.isEmpty() || !found.get().snapshot().candidateId().equals(candidateId)) throw new IllegalArgumentException("Broken session slot"); return found;
            }, codecExecutor);
        }, codecExecutor);
    }
    private CompletableFuture<StoredSession> decodeSession(Row row) {
        format(row, TamingSnapshots.SESSION, false);
        // The candidate UUID is part of the closed header; full decoding below verifies its context and row linkage.
        var candidateId = sessionCandidate(row.payload());
        return requiredCandidate(candidateId).thenApplyAsync(candidate -> {
            var snapshot = TamingSnapshots.session(row.payload(), candidate.snapshot());
            if (!row.key().equals(sessionKey(snapshot.sessionId()))) throw new IllegalArgumentException("Session row identity differs");
            return new StoredSession(row.version(), snapshot);
        }, codecExecutor);
    }
    private static UUID sessionCandidate(ImmutableBytes payload) { return TamingSnapshots.sessionCandidate(payload); }
    private CompletableFuture<StoredSession> sessionReceipt(Receipt receipt, UUID candidate, UUID session, UUID actor) {
        return requiredCandidate(candidate).thenApplyAsync(found -> {
            var snapshot = TamingSnapshots.session(receipt.result(), found.snapshot());
            if (!snapshot.sessionId().equals(session) || !snapshot.actorId().equals(actor) || !snapshot.candidateId().equals(candidate)) throw new IllegalArgumentException("Receipt scope differs");
            var version = receipt.versions().get(sessionKey(session)); if (version == null) throw new IllegalArgumentException("Receipt version missing");
            return new StoredSession(version, snapshot);
        }, codecExecutor);
    }
    /** Store a trusted server snapshot only. Food reservation/debit and live permissions must be coordinated separately. */
    public CompletableFuture<StoredSession> save(UUID operationId, UUID actor, Version expected, TamingSessionSnapshot next) {
        if (!next.actorId().equals(actor)) return CompletableFuture.failedFuture(new IllegalArgumentException("Session actor differs"));
        var request = SnapshotBinary.encode(0x53415645, out -> {
            out.writeLong(expected.revision()); out.writeLong(expected.activationEpoch()); out.blob(TamingSnapshots.sessionIntent(next));
        });
        var operation = new OperationKey(operationId, actor, id("save_taming_session"), request);
        return ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return sessionReceipt(prior.get(), next.candidateId(), next.sessionId(), actor);
            return requiredCandidate(next.candidateId()).thenComposeAsync(candidate -> {
                known(candidate.snapshot(), next);
                return ledger.read(sessionKey(next.sessionId())).thenComposeAsync(raw -> {
                    var row = raw.orElseThrow(() -> new IllegalArgumentException("Session missing")); format(row, TamingSnapshots.SESSION, false);
                    if (!row.version().equals(expected)) throw new LedgerConflict(LedgerConflict.Reason.STALE_VERSION);
                    var before = TamingSnapshots.session(row.payload(), candidate.snapshot()); progress(before, next);
                    return ledger.read(slotKey(next.candidateId())).thenComposeAsync(found -> {
                        var slot = found.orElseThrow(() -> new IllegalArgumentException("Session slot missing")); format(slot, TamingSnapshots.SLOT, false);
                        if (!TamingSnapshots.slot(slot.payload(), next.candidateId()).equals(next.sessionId())) throw new IllegalArgumentException("Session superseded");
                        var payload = TamingSnapshots.session(next, candidate.snapshot());
                        var changes = List.of(candidateFence(candidate), new Change(slot.key(), Optional.of(slot.version()), 0, slot.format(), slot.payload(), Optional.empty()),
                                new Change(row.key(), Optional.of(expected), 0, TamingSnapshots.SESSION, payload, Optional.empty()));
                        return commit(new Commit(operation, changes, List.of(), payload))
                                .thenComposeAsync(receipt -> sessionReceipt(receipt, next.candidateId(), next.sessionId(), actor), codecExecutor);
                    }, codecExecutor);
                }, codecExecutor);
            }, codecExecutor);
        }, codecExecutor);
    }
    private static Change candidateFence(CandidateRow candidate) {
        var row = candidate.row(); return new Change(row.key(), Optional.of(row.version()), 0, row.format(), row.payload(), row.npc());
    }
    private static void progress(TamingSessionSnapshot before, TamingSessionSnapshot after) {
        if (!before.extensions().isEmpty() || !before.sessionId().equals(after.sessionId()) || !before.candidateId().equals(after.candidateId())
                || !before.actorId().equals(after.actorId()) || !before.state().context().equals(after.state().context())
                || after.updatedAt().isBefore(before.updatedAt()) || before.state().outcome() != TamingResolver.Outcome.ACTIVE) throw new IllegalArgumentException("Immutable/terminal session changed");
        if (after.state().outcome() == TamingResolver.Outcome.INTERRUPTED) {
            var expected = ((TamingResolver.Interrupted)new TamingResolver(before.state().context()).interrupt(before.state())).after();
            if (!expected.equals(after.state())) throw new IllegalArgumentException("Interrupted state differs");
        } else {
            if (after.state().turns() != before.state().turns() + 1) throw new IllegalArgumentException("Invalid turn progression");
            int increases = 0;
            for (var action : dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId.values()) {
                int delta = after.state().uses().getOrDefault(action, 0) - before.state().uses().getOrDefault(action, 0);
                if (delta == 1) increases++; else if (delta != 0) throw new IllegalArgumentException("Invalid action counters");
            }
            if (increases != 1) throw new IllegalArgumentException("Invalid action counters");
        }
    }
    private CompletableFuture<Receipt> commit(Commit proposal) {
        return ledger.commit(proposal).exceptionallyComposeAsync(failure ->
                ledger.lookup(proposal.operation()).thenComposeAsync(prior -> prior.isPresent()
                        ? CompletableFuture.completedFuture(prior.get()) : CompletableFuture.failedFuture(cause(failure)), codecExecutor), codecExecutor);
    }
    private static Throwable cause(Throwable value) {
        while ((value instanceof CompletionException || value instanceof ExecutionException) && value.getCause() != null) value = value.getCause(); return value;
    }
}
