package dev.ifelse.zirion.genesis.persistence.knowledge;

import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.code.v2.GenesisBlueprint;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.v2.Genome;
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
        return merge(operation, scope, blueprint.genome(), apply,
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
        return merge(operation, scope, blueprint.genome(), apply, Optional.empty());
    }

    public CompletableFuture<Long> wildProfiles(UUID viewer, ContentId family) {
        return ledger.read(KnowledgeRecords.familyKey(viewer, family)).thenApplyAsync(row ->
                row.map(value -> KnowledgeRecords.readFamily(value, viewer, family)).orElse(0L), codecs);
    }

    private CompletableFuture<List<Change>> creditWildProfile(KnowledgeSnapshot knowledge, Genome genome) {
        if (knowledge.subject().kind() != KnowledgeSubject.Kind.WILD_CANDIDATE
                || !knowledge.analyzedGenes().equals(genome.genes().keySet()))
            return CompletableFuture.completedFuture(List.of());
        var viewer = knowledge.viewerId();
        var family = genome.familyId();
        var profile = KnowledgeRecords.profile(viewer, genome);
        var profileKey = new Key(KnowledgeRecords.WILD_PROFILE.id(), UUID.nameUUIDFromBytes(profile.copy()));
        var familyKey = KnowledgeRecords.familyKey(viewer, family);
        return ledger.read(profileKey).thenCompose(found -> {
            if (found.isPresent()) {
                var marker = found.orElseThrow();
                if (!marker.format().equals(KnowledgeRecords.WILD_PROFILE) || !marker.payload().equals(profile)
                        || marker.version().revision() != 0 || marker.version().activationEpoch() != 0 || marker.npc().isPresent())
                    throw new IllegalArgumentException("Invalid wild profile marker");
                return CompletableFuture.completedFuture(List.of());
            }
            return ledger.read(familyKey).thenApply(current -> {
                long total = current.map(row -> KnowledgeRecords.readFamily(row, viewer, family)).orElse(0L);
                return List.of(new Change(profileKey, Optional.empty(), 0, KnowledgeRecords.WILD_PROFILE, profile, Optional.empty()),
                        new Change(familyKey, current.map(Row::version), 0, KnowledgeRecords.FAMILY_PROGRESS,
                                KnowledgeRecords.familyCount(viewer, family, Math.incrementExact(total)), Optional.empty()));
            });
        });
    }

    private CompletableFuture<Long> merge(OperationKey operation, KnowledgeSnapshot scope, Genome genome,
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
                var discovery = operation.action().equals(OBSERVE) ? CompletableFuture.<List<Change>>completedFuture(List.of())
                        : creditWildProfile(update.next(), genome);
                return discovery.thenApply(credit -> {
                    changes.addAll(credit);
                    return new Commit(operation, changes, List.of(), result, timing.map(ScanTiming::preconditions).orElse(Map.of()));
                });
            }, codecs).thenCompose(commit -> commit).thenCompose(ledger::commit).thenApply(KnowledgeRepository::revision)
                    .exceptionallyComposeAsync(error -> {
                        var cause = error instanceof CompletionException ? error.getCause() : error;
                        if (cause instanceof LedgerConflict conflict && (conflict.reason() == LedgerConflict.Reason.STALE_VERSION
                                || conflict.reason() == LedgerConflict.Reason.PROPOSAL_CHANGED)) return merge(operation, scope, genome, apply, timing);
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
