package dev.ifelse.zirion.genesis.persistence.knowledge;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.code.v2.GenesisBlueprint;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.knowledge.*;
import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;

import java.nio.ByteBuffer;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

/** Internal server actions. Access and observed/analyzed facts come from the trusted action handler. */
public final class KnowledgeRepository {
    private static final ContentId OBSERVE = ContentId.parse("genesis:record_observation");
    private static final ContentId ANALYZE = ContentId.parse("genesis:record_analysis");
    private static final ContentId SCAN = ContentId.parse("genesis:complete_genetic_scan");
    private final StateLedger ledger;
    private final KnowledgeService service;
    private final Executor codecs;

    public KnowledgeRepository(StateLedger ledger, KnowledgeService service, Executor codecs) {
        this.ledger = Objects.requireNonNull(ledger);
        this.service = Objects.requireNonNull(service);
        this.codecs = Objects.requireNonNull(codecs);
    }

    public CompletableFuture<Long> observe(UUID operation, GenesisBlueprint blueprint, DisclosureAccess access, Set<String> visible) {
        var slots = Set.copyOf(visible);
        return record(operation, OBSERVE, blueprint, access, current -> service.recordObservation(blueprint, current, access, slots));
    }

    public CompletableFuture<Long> analyze(UUID operation, GenesisBlueprint blueprint, DisclosureAccess access, Set<ContentId> genes) {
        var learned = Set.copyOf(genes);
        return record(operation, ANALYZE, blueprint, access, current -> service.recordAnalysis(blueprint, current, access, learned));
    }

    /** Trusted server completion only. Caller must establish continuous eligibility and supply both timestamps. */
    public CompletableFuture<Long> completeScan(UUID id, GenesisBlueprint blueprint, DisclosureAccess access,
                                                  Instant startedAt, Instant completedAt) {
        return completeScan(id, blueprint, access, startedAt, completedAt, Map.of());
    }

    public CompletableFuture<Instant> nextScanStart(UUID viewer) {
        var key = KnowledgeRecords.scanKey(viewer);
        return ledger.read(key).thenApplyAsync(row -> row.map(value -> KnowledgeRecords.readDeadline(value, key))
                .orElse(Instant.MIN), codecs);
    }

    public CompletableFuture<Long> completeScan(UUID id, GenesisBlueprint blueprint, DisclosureAccess access,
                                                 Instant startedAt, Instant completedAt, Map<Key, Version> preconditions) {
        var rules = service.geneticScan();
        if (completedAt.isBefore(startedAt.plus(rules.duration())))
            throw new IllegalArgumentException("Genetic scan is incomplete");
        var scope = service.unknown(access.viewerId(), access.subject(), blueprint);
        Function<KnowledgeSnapshot, KnowledgeService.Update> apply = current -> service.scan(blueprint, current, access);
        apply.apply(scope); // Authorize before journal replay.
        var operation = KnowledgeRecords.scanOperation(id, SCAN, scope, startedAt);
        return merge(operation, scope, apply,
                Optional.of(new ScanTiming(startedAt, completedAt.plus(rules.cooldown()), Map.copyOf(preconditions))));
    }

    private record ScanTiming(Instant startedAt, Instant nextStart, Map<Key, Version> preconditions) {}
    private static final class ScanCoolingDown extends IllegalStateException {
        ScanCoolingDown() { super("Genetic scan cooldown"); }
    }

    private CompletableFuture<Long> record(UUID id, ContentId action, GenesisBlueprint blueprint, DisclosureAccess access,
                                            Function<KnowledgeSnapshot, KnowledgeService.Update> apply) {
        var scope = service.unknown(access.viewerId(), access.subject(), blueprint);
        // Check access even for a journal replay. The identity describes this action independent of the previous facts.
        var delta = apply.apply(scope).next();
        var operation = KnowledgeRecords.operation(id, action, delta);
        return merge(operation, scope, apply, Optional.empty());
    }

    private CompletableFuture<Long> merge(OperationKey operation, KnowledgeSnapshot scope,
                                           Function<KnowledgeSnapshot, KnowledgeService.Update> apply, Optional<ScanTiming> timing) {
        return ledger.lookup(operation).thenComposeAsync(prior -> {
            if (prior.isPresent()) return CompletableFuture.completedFuture(revision(prior.orElseThrow()));
            var key = KnowledgeRecords.key(scope);
            var scanKey = KnowledgeRecords.scanKey(scope.viewerId());
            var cooldown = timing.isPresent() ? ledger.read(scanKey) : CompletableFuture.<Optional<Row>>completedFuture(Optional.empty());
            return ledger.read(key).thenCombineAsync(cooldown, (row, scan) -> {
                if (scan.isPresent() && timing.orElseThrow().startedAt().isBefore(KnowledgeRecords.readDeadline(scan.orElseThrow(), scanKey)))
                    throw new ScanCoolingDown();
                var current = row.map(r -> KnowledgeRecords.read(r, scope)).orElse(scope);
                var update = apply.apply(current);
                var changes = new ArrayList<Change>(2);
                if (update.changed()) {
                    changes.add(new Change(key, row.map(Row::version), 0,
                            KnowledgeRecords.FORMAT, KnowledgeRecords.encode(update.next()), Optional.empty()));
                    timing.ifPresent(value -> changes.add(new Change(scanKey, scan.map(Row::version), 0,
                            KnowledgeRecords.SCAN_COOLDOWN, KnowledgeRecords.encodeDeadline(value.nextStart()), Optional.empty())));
                }
                var result = new ImmutableBytes(ByteBuffer.allocate(Long.BYTES).putLong(update.next().revision()).array());
                return new Commit(operation, changes, List.of(), result, timing.map(ScanTiming::preconditions).orElse(Map.of()));
            }, codecs).thenCompose(ledger::commit).thenApply(KnowledgeRepository::revision)
                    .exceptionallyComposeAsync(error -> {
                        var cause = error instanceof CompletionException ? error.getCause() : error;
                        if (cause instanceof LedgerConflict conflict && (conflict.reason() == LedgerConflict.Reason.STALE_VERSION
                                || conflict.reason() == LedgerConflict.Reason.PROPOSAL_CHANGED)) return merge(operation, scope, apply, timing);
                        if (cause instanceof ScanCoolingDown) return ledger.lookup(operation).thenCompose(receipt -> receipt.isPresent()
                                ? CompletableFuture.completedFuture(revision(receipt.orElseThrow())) : CompletableFuture.failedFuture(cause));
                        return CompletableFuture.failedFuture(cause);
                    }, codecs);
        }, codecs);
    }

    private static long revision(Receipt receipt) {
        if (receipt.result().size() != Long.BYTES) throw new IllegalArgumentException("Malformed knowledge receipt");
        long value = ByteBuffer.wrap(receipt.result().copy()).getLong();
        if (value < 0) throw new IllegalArgumentException("Invalid knowledge revision");
        return value;
    }

    private <T> CompletableFuture<T> project(GenesisBlueprint blueprint, DisclosureAccess access, Function<KnowledgeSnapshot,T> view) {
        var scope = service.unknown(access.viewerId(), access.subject(), blueprint);
        return ledger.read(KnowledgeRecords.key(scope)).thenApplyAsync(row ->
                view.apply(row.map(value -> KnowledgeRecords.read(value, scope)).orElse(scope)), codecs);
    }

    public CompletableFuture<PublicPassport> passport(GenesisBlueprint blueprint, DisclosureAccess access) {
        return project(blueprint, access, current -> service.passport(blueprint, current, access));
    }

    public CompletableFuture<KnowledgeService.AnalysisView> analysis(GenesisBlueprint blueprint, DisclosureAccess access) {
        return project(blueprint, access, current -> service.analysis(blueprint, current, access));
    }

    public CompletableFuture<String> fullCode(GenesisBlueprint blueprint, DisclosureAccess access) {
        return project(blueprint, access, current -> service.fullCode(blueprint, current, access));
    }

    public CompletableFuture<String> exportOwnCode(GenesisBlueprint blueprint, DisclosureAccess access) {
        return project(blueprint, access, current -> service.exportOwnCode(blueprint, current, access));
    }
}
