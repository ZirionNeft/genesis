package dev.ifelse.zirion.genesis.persistence.knowledge;

import dev.ifelse.zirion.genesis.core.knowledge.*;
import dev.ifelse.zirion.genesis.core.persistence.LedgerConflict;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.code.v2.GenesisBlueprint;
import dev.ifelse.zirion.genesis.core.genetics.AllelePair;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.*;
import java.time.Instant;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import static dev.ifelse.zirion.genesis.persistence.knowledge.KnowledgeCrashWorker.*;
import static org.junit.jupiter.api.Assertions.*;

class KnowledgeRepositoryTest {
    @TempDir Path directory;

    @Test void familyCountsCompleteDistinctWildGenotypesAcrossSubjectsAndRestarts() {
        var family = WOLF.genome().familyId();
        var pairs = new TreeMap<>(WOLF.genome().genes());
        var alternative = new AllelePair(ContentId.parse("genesis:plain"), ContentId.parse("genesis:spotted"));
        if (alternative.equals(pairs.get(PATTERN)))
            alternative = new AllelePair(ContentId.parse("genesis:plain"), ContentId.parse("genesis:plain"));
        pairs.put(PATTERN, alternative);
        var variant = new GenesisBlueprint(WOLF.references(), WOLF.historicalForm(),
                BUNDLE.families().get(family).createGenome(pairs), WOLF.visualSeed(), List.of());
        var sameGenotype = new GenesisBlueprint(WOLF.references(), WOLF.historicalForm(), WOLF.genome(),
                WOLF.visualSeed() + 1, List.of());
        var otherWild = access(VIEWER, new KnowledgeSubject(KnowledgeSubject.Kind.WILD_CANDIDATE, UUID.randomUUID()));
        var variantWild = access(VIEWER, new KnowledgeSubject(KnowledgeSubject.Kind.WILD_CANDIDATE, UUID.randomUUID()));
        var owned = access(VIEWER, new KnowledgeSubject(KnowledgeSubject.Kind.CREATURE, UUID.randomUUID()));
        var runtime = open(directory);
        try {
            var start = Instant.parse("2026-11-20T12:00:00Z");
            var end = start.plus(POLICY.geneticScan().duration());
            runtime.useKnowledge(POLICY, repo -> repo.completeScan(UUID.randomUUID(), WOLF, ACCESS, start, end)).join();
            assertEquals(0L, runtime.useKnowledge(POLICY, repo -> repo.wildProfiles(VIEWER, family)).join());

            var operation = UUID.randomUUID();
            var almostAll = new TreeSet<>(WOLF.genome().genes().keySet());
            almostAll.pollLast();
            runtime.useKnowledge(POLICY, repo -> repo.analyze(UUID.randomUUID(), WOLF, ACCESS, almostAll)).join();
            var next = end.plus(POLICY.geneticScan().cooldown());
            var finish = next.plus(POLICY.geneticScan().duration());
            var missingCandidate = new Key(ContentId.parse("test:candidate"), UUID.randomUUID());
            assertThrows(CompletionException.class, () -> runtime.useKnowledge(POLICY, repo ->
                    repo.completeScan(operation, WOLF, ACCESS, next, finish, Map.of(missingCandidate, new Version(0, 0)))).join());
            assertEquals(0L, runtime.useKnowledge(POLICY, repo -> repo.wildProfiles(VIEWER, family)).join());
            assertEquals(next, runtime.useKnowledge(POLICY, repo -> repo.nextScanStart(VIEWER)).join());
            var first = runtime.useKnowledge(POLICY, repo -> repo.completeScan(operation, WOLF, ACCESS, next, finish));
            var replay = runtime.useKnowledge(POLICY, repo -> repo.completeScan(operation, WOLF, ACCESS, next, finish));
            var duplicate = runtime.useKnowledge(POLICY, repo -> repo.analyze(UUID.randomUUID(), sameGenotype, otherWild,
                    sameGenotype.genome().genes().keySet()));
            var distinct = runtime.useKnowledge(POLICY, repo -> repo.analyze(UUID.randomUUID(), variant, variantWild,
                    variant.genome().genes().keySet()));
            CompletableFuture.allOf(first, replay, duplicate, distinct).orTimeout(20, TimeUnit.SECONDS).join();
            assertEquals(first.join(), replay.join());
            runtime.useKnowledge(POLICY, repo -> repo.analyze(UUID.randomUUID(), variant, owned, variant.genome().genes().keySet())).join();
            assertEquals(2L, runtime.useKnowledge(POLICY, repo -> repo.wildProfiles(VIEWER, family)).join());
        } finally { runtime.closeAsync().join(); }

        var restarted = open(directory);
        try {
            assertEquals(2L, restarted.useKnowledge(POLICY, repo -> repo.wildProfiles(VIEWER, family)).join());
            assertEquals(0L, restarted.useKnowledge(POLICY, repo -> repo.wildProfiles(UUID.randomUUID(), family)).join());
            assertEquals(0L, restarted.useKnowledge(POLICY, repo -> repo.wildProfiles(VIEWER, ContentId.parse("test:other"))).join());
        } finally { restarted.closeAsync().join(); }
    }

    @Test void staleOwnershipPreconditionCannotPublishScanOrStartCooldown() {
        var options = BUNDLE.defaults().storage().sqlite();
        var ledger = SqliteLedger.create(directory.resolve("fenced.db"), UUID.randomUUID(), options, Duration.ofSeconds(3)).join();
        try {
            var key = new Key(ContentId.parse("test:ownership"), SUBJECT.id());
            var format = new RulesetVersion(key.kind(), 1);
            var bytes = new ImmutableBytes(new byte[] {1});
            var claim = ledger.commit(new Commit(new OperationKey(UUID.randomUUID(), VIEWER, key.kind(), bytes),
                    List.of(new Change(key, Optional.empty(), 0, format, bytes, Optional.empty())), List.of(), bytes)).join();
            var previous = claim.versions().get(key);
            var released = ledger.commit(new Commit(new OperationKey(UUID.randomUUID(), VIEWER, key.kind(), bytes),
                    List.of(new Change(key, Optional.of(previous), 0, format, bytes, Optional.empty())), List.of(), bytes)).join();
            var repo = new KnowledgeRepository(ledger, POLICY, ForkJoinPool.commonPool());
            var start = Instant.parse("2026-11-20T12:00:00Z");
            var completed = start.plus(POLICY.geneticScan().duration());
            var id = UUID.randomUUID();
            var denied = assertThrows(CompletionException.class,
                    () -> repo.completeScan(id, WOLF, ACCESS, start, completed, Map.of(key, previous)).join());
            assertEquals(LedgerConflict.Reason.PRECONDITION_CHANGED, assertInstanceOf(LedgerConflict.class, denied.getCause()).reason());
            assertTrue(repo.analysis(WOLF, ACCESS).join().knownGenes().isEmpty());
            assertEquals(Instant.MIN, repo.nextScanStart(VIEWER).join());
            var current = released.versions().get(key);
            assertEquals(1L, repo.completeScan(id, WOLF, ACCESS, start, completed, Map.of(key, current)).join());
            assertEquals(current, ledger.read(key).join().orElseThrow().version());
        } finally { ledger.closeAsync().join(); }
    }

    @Test void overlappingScansForDifferentSubjectsShareOneViewerCooldown() {
        var first = ACCESS;
        var second = access(VIEWER, new KnowledgeSubject(KnowledgeSubject.Kind.CREATURE, UUID.randomUUID()));
        var otherViewer = access(UUID.randomUUID(), SUBJECT);
        var start = Instant.parse("2026-11-20T12:00:00Z");
        var finish = start.plus(POLICY.geneticScan().duration());
        var runtime = open(directory);
        try {
            var results = List.of(first, second).stream().map(request -> runtime.useKnowledge(POLICY,
                    repo -> repo.completeScan(UUID.randomUUID(), WOLF, request, start, finish))).toList();
            CompletableFuture.allOf(results.toArray(CompletableFuture[]::new)).handle((unused, failure) -> null).join();
            assertEquals(1, results.stream().filter(CompletableFuture::isCompletedExceptionally).count());
            int revealed = runtime.useKnowledge(POLICY, repo -> repo.analysis(WOLF, first)).join().knownGenes().size()
                    + runtime.useKnowledge(POLICY, repo -> repo.analysis(WOLF, second)).join().knownGenes().size();
            assertEquals(POLICY.geneticScan().pairsPerScan(), revealed);
            assertEquals(1L, runtime.useKnowledge(POLICY,
                    repo -> repo.completeScan(UUID.randomUUID(), WOLF, otherViewer, start, finish)).join());
        } finally { runtime.closeAsync().join(); }
    }

    @Test void timedScansAreDeterministicFencedAndDurableAcrossSubjects() {
        var rules = POLICY.geneticScan();
        var start = Instant.parse("2026-11-20T12:00:00Z");
        var completed = start.plus(rules.duration());
        var duplicateId = UUID.randomUUID();
        var secondSubject = access(VIEWER, new KnowledgeSubject(KnowledgeSubject.Kind.CREATURE, UUID.randomUUID()));
        var runtime = open(directory);
        try {
            assertThrows(CompletionException.class, () -> runtime.useKnowledge(POLICY,
                    repo -> repo.completeScan(duplicateId, WOLF, ACCESS, start, completed.minusNanos(1))).join());
            var winner = runtime.useKnowledge(POLICY, repo -> repo.completeScan(duplicateId, WOLF, ACCESS, start, completed));
            var duplicate = runtime.useKnowledge(POLICY, repo -> repo.completeScan(duplicateId, WOLF, ACCESS, start, completed));
            assertEquals(1L, winner.join());
            assertEquals(winner.join(), duplicate.join());
            var sorted = WOLF.genome().genes().keySet().stream().sorted().limit(rules.pairsPerScan()).toList();
            var view = runtime.useKnowledge(POLICY, repo -> repo.analysis(WOLF, ACCESS)).join();
            assertEquals(sorted, List.copyOf(view.knownGenes().keySet()));
            view.knownGenes().forEach((id, pair) -> assertEquals(WOLF.genome().genes().get(id), pair));
            assertThrows(CompletionException.class, () -> runtime.useKnowledge(POLICY, repo -> repo.fullCode(WOLF, ACCESS)).join());
        } finally { runtime.closeAsync().join(); }

        var restarted = open(directory);
        try {
            assertEquals(1L, restarted.useKnowledge(POLICY,
                    repo -> repo.completeScan(duplicateId, WOLF, ACCESS, start, completed.plusSeconds(1))).join());
            var revoked = new DisclosureAccess(VIEWER, SUBJECT, 1, Set.of());
            assertThrows(CompletionException.class, () -> restarted.useKnowledge(POLICY,
                    repo -> repo.completeScan(duplicateId, WOLF, revoked, start, completed)).join());
            var tooEarly = completed.plus(rules.cooldown()).minusNanos(1);
            assertThrows(CompletionException.class, () -> restarted.useKnowledge(POLICY,
                    repo -> repo.completeScan(UUID.randomUUID(), WOLF, secondSubject, tooEarly, tooEarly.plus(rules.duration()))).join());
            assertTrue(restarted.useKnowledge(POLICY, repo -> repo.analysis(WOLF, secondSubject)).join().knownGenes().isEmpty());
            for (int i = 1; i < rules.maxScans(); i++) {
                var next = start.plus(rules.duration().plus(rules.cooldown()).multipliedBy(i));
                restarted.useKnowledge(POLICY, repo -> repo.completeScan(UUID.randomUUID(), WOLF, ACCESS,
                        next, next.plus(rules.duration()))).join();
            }
            assertTrue(restarted.useKnowledge(POLICY, repo -> repo.analysis(WOLF, ACCESS)).join().complete());
            assertFalse(restarted.useKnowledge(POLICY, repo -> repo.fullCode(WOLF, ACCESS)).join().isEmpty());
            assertTrue(restarted.useKnowledge(POLICY, repo -> repo.passport(WOLF, ACCESS)).join().observedVisualTraits().isEmpty());
        } finally { restarted.closeAsync().join(); }
    }

    @Test void competingFactsAndDuplicateRequestsConverge() {
        var runtime = open(directory);
        try {
            var writes = new ArrayList<CompletableFuture<Long>>();
            var genes = WOLF.genome().genes().keySet().stream().limit(8).toList();
            for (var gene : genes) {
                var id = UUID.randomUUID();
                for (int i = 0; i < 2; i++) {
                    writes.add(runtime.useKnowledge(POLICY, repo -> repo.analyze(id, WOLF, ACCESS, Set.of(gene))));
                }
            }
            writes.add(runtime.useKnowledge(POLICY, repo -> repo.observe(OPERATION, WOLF, ACCESS, Set.of("pattern"))));
            CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).orTimeout(30, TimeUnit.SECONDS).join();
            for (int i = 0; i < genes.size() * 2; i += 2) assertEquals(writes.get(i).join(), writes.get(i+1).join());
            assertEquals(Set.copyOf(genes), runtime.useKnowledge(POLICY, repo -> repo.analysis(WOLF, ACCESS)).join().knownGenes().keySet());
            assertEquals(Set.of("pattern"), runtime.useKnowledge(POLICY, repo -> repo.passport(WOLF, ACCESS)).join().observedVisualTraits().keySet());
            assertEquals(genes.size() + 1L, runtime.useKnowledge(POLICY, repo -> repo.analyze(UUID.randomUUID(), WOLF, ACCESS, Set.copyOf(genes))).join());
            var collision = assertThrows(CompletionException.class, () -> runtime.useKnowledge(POLICY, repo ->
                    repo.analyze(OPERATION, WOLF, ACCESS, Set.of(PATTERN))).join());
            assertEquals(LedgerConflict.Reason.OPERATION_ID_COLLISION, assertInstanceOf(LedgerConflict.class, collision.getCause()).reason());
        } finally { runtime.closeAsync().join(); }
    }

    @Test void disclosureIsScopedByViewerSubjectKindBlueprintAndCurrentAccess() {
        var runtime = open(directory);
        try {
            runtime.useKnowledge(POLICY, repo -> repo.analyze(OPERATION, WOLF, ACCESS, WOLF.genome().genes().keySet())).join();
            assertFalse(runtime.useKnowledge(POLICY, repo -> repo.fullCode(WOLF, ACCESS)).join().isEmpty());
            for (var other : List.of(access(UUID.randomUUID(), SUBJECT),
                    access(VIEWER, new KnowledgeSubject(KnowledgeSubject.Kind.CREATURE, SUBJECT.id())))) {
                assertTrue(runtime.useKnowledge(POLICY, repo -> repo.analysis(WOLF, other)).join().knownGenes().isEmpty());
                assertThrows(CompletionException.class, () -> runtime.useKnowledge(POLICY, repo -> repo.fullCode(WOLF, other)).join());
            }
            var revoked = new DisclosureAccess(VIEWER, SUBJECT, 1, Set.of());
            assertThrows(CompletionException.class, () -> runtime.useKnowledge(POLICY, repo ->
                    repo.analyze(OPERATION, WOLF, revoked, WOLF.genome().genes().keySet())).join());
            assertThrows(CompletionException.class, () -> runtime.useKnowledge(POLICY, repo -> repo.exportOwnCode(WOLF, revoked)).join());
            var otherBlueprint = blueprint(1);
            assertThrows(CompletionException.class, () -> runtime.useKnowledge(POLICY, repo -> repo.passport(otherBlueprint, ACCESS)).join());
        } finally { runtime.closeAsync().join(); }
    }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void incompatibleRecordIsNeitherDisclosedNorReplaced(boolean damagedPayload) throws Exception {
        var original = open(directory);
        try {
            original.useKnowledge(POLICY, repo -> repo.observe(OPERATION, WOLF, ACCESS, Set.of("pattern"))).join();
        } finally { original.closeAsync().join(); }

        var database = directory.resolve(BUNDLE.defaults().storage().sqlite().file());
        var url = "jdbc:sqlite:" + database.toUri().toASCIIString();
        byte[] retained;
        try (var db = java.sql.DriverManager.getConnection(url); var statement = db.createStatement()) {
            var change = damagedPayload ? "payload=x'5B5D'" : "format_version=2";
            assertEquals(1, statement.executeUpdate("UPDATE state_records SET " + change + " WHERE kind='genesis:knowledge_record'"));
            try (var row = statement.executeQuery("SELECT payload FROM state_records WHERE kind='genesis:knowledge_record'")) {
                assertTrue(row.next());
                retained = row.getBytes(1);
            }
        }
        var restarted = open(directory);
        try {
            assertThrows(CompletionException.class, () -> restarted.useKnowledge(POLICY, repo -> repo.passport(WOLF, ACCESS)).join());
            assertThrows(CompletionException.class, () -> restarted.useKnowledge(POLICY, repo ->
                    repo.analyze(UUID.randomUUID(), WOLF, ACCESS, Set.of(PATTERN))).join());
        } finally { restarted.closeAsync().join(); }
        try (var db = java.sql.DriverManager.getConnection(url); var statement = db.createStatement();
             var row = statement.executeQuery("SELECT format_version,revision,payload FROM state_records WHERE kind='genesis:knowledge_record'")) {
            assertTrue(row.next());
            assertEquals(damagedPayload ? 1 : 2, row.getInt(1));
            assertEquals(0, row.getLong(2));
            assertArrayEquals(retained, row.getBytes(3));
            assertFalse(row.next());
        }
    }

    @Test void committedKnowledgeAndHistoricalReceiptSurviveAbruptProcessExit() throws Exception {
        for (String phase : List.of("crash", "recover")) {
            var log = directory.resolve(phase + ".log");
            var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("genesis.testRuntimeClasspath"),
                    KnowledgeCrashWorker.class.getName(), directory.toString(), phase)
                    .redirectErrorStream(true).redirectOutput(log.toFile()).start();
            try {
                assertTrue(process.waitFor(30, TimeUnit.SECONDS));
                assertEquals(phase.equals("crash") ? 73 : 0, process.exitValue(), () -> {
                    try { return Files.readString(log); } catch (Exception failure) { return failure.toString(); }
                });
            } finally { if (process.isAlive()) process.destroyForcibly(); }
        }
    }
}
