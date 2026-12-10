package dev.ifelse.zirion.genesis.persistence.taming;

import com.google.gson.JsonParser;
import dev.ifelse.zirion.genesis.config.ConfigurationRuntime;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.code.v2.GenesisBlueprint;
import dev.ifelse.zirion.genesis.core.knowledge.DisclosureAccess;
import dev.ifelse.zirion.genesis.core.knowledge.KnowledgeSubject;
import dev.ifelse.zirion.genesis.persistence.knowledge.KnowledgeRepository;
import dev.ifelse.zirion.genesis.core.genetics.*;
import dev.ifelse.zirion.genesis.core.persistence.*;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.*;
import dev.ifelse.zirion.genesis.core.taming.*;
import dev.ifelse.zirion.genesis.core.wild.BlackWolfWildPolicy;
import dev.ifelse.zirion.genesis.core.wild.ObservableCanid;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.core.wild.WildGenomeGenerator;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class TamingRepositoryTest {
    @TempDir Path directory;
    SqliteLedger create() throws Exception { return await(SqliteLedger.create(directory.resolve("taming.db"), STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT)); }
    SqliteLedger reopen() throws Exception { return await(SqliteLedger.open(directory.resolve("taming.db"), STORE, BUNDLE.defaults().storage().sqlite(), TIMEOUT)); }
    static TamingRepository repo(StateLedger ledger) { return new TamingRepository(ledger, ForkJoinPool.commonPool()); }
    static UUID operation() { return UUID.randomUUID(); }
    static TamingRepository.StoredCandidate observe(TamingRepository repository) throws Exception { return await(repository.observe(operation(), ACTOR, NPC, WOLF, TamingStoreFixtures::candidate)); }
    static Throwable failed(CompletableFuture<?> future) { return assertThrows(ExecutionException.class, () -> future.get(20, TimeUnit.SECONDS)).getCause(); }
    static void close(SqliteLedger ledger) throws Exception { await(ledger.closeAsync()); }

    @Test void reusesDecodedCandidateOnlyWhileLedgerPayloadMatches() throws Exception {
        var ledger = create();
        try {
            var repository = repo(ledger);
            var original = observe(repository);
            var row = await(ledger.findNpc(NPC)).orElseThrow();
            var operation = new OperationKey(operation(), ACTOR, ContentId.parse("test:advance_candidate"), row.payload());
            await(ledger.commit(new Commit(operation, List.of(new Change(row.key(), Optional.of(row.version()), 0,
                    row.format(), row.payload(), row.npc())), List.of(), row.payload())));
            var fresh = await(repository.loadCandidate(CANDIDATE)).orElseThrow();
            assertNotEquals(original.version(), fresh.version());
            assertSame(original.snapshot(), fresh.snapshot());

            var bytes = row.payload().copy();
            bytes[0] = 0;
            var damaged = new ImmutableBytes(bytes);
            var damage = new OperationKey(operation(), ACTOR, ContentId.parse("test:damage_candidate"), damaged);
            await(ledger.commit(new Commit(damage, List.of(new Change(row.key(), Optional.of(fresh.version()), 0,
                    row.format(), damaged, row.npc())), List.of(), damaged)));
            assertInstanceOf(IllegalArgumentException.class, failed(repository.loadCandidate(CANDIDATE)));
        } finally {
            close(ledger);
        }
    }

    @Test void blackWolfPolicyAndAffinitySurviveRepeatedObservationAndReopen() throws Exception {
        var policy = BlackWolfWildPolicy.create(BUNDLE);
        policy.validate(BUNDLE);
        assertEquals(22, policy.founders().get(WOLF).genes().size());
        var rules = BUNDLE.gameplayRules().observation();
        assertEquals(java.time.Duration.ofSeconds(8), rules.duration());
        assertEquals(16, rules.rangeBlocks());
        var ordinary = new NpcIdentity(NPC.provider(), new UUID(0, 1), new UUID(0, 1));
        var tagged = new NpcIdentity(NPC.provider(), new UUID(0, 1), new UUID(0, 6));
        assertEquals(WildGenomeGenerator.Affinity.ORDINARY, BlackWolfWildPolicy.affinity(ordinary));
        assertEquals(WildGenomeGenerator.Affinity.AFFINITY_TAGGED, BlackWolfWildPolicy.affinity(tagged));

        var config = new ConfigurationRuntime(BUNDLE, BUNDLE.defaults()).snapshot();
        var generator = new WildGenomeGenerator(config.wildContext(policy));
        var request = new WildGenomeGenerator.Request(tagged, CANDIDATE, WOLF, BlackWolfWildPolicy.affinity(tagged), 954);
        var ledger = create();
        var first = await(repo(ledger).observe(operation(), ACTOR, tagged, WOLF,
                () -> new CandidateSnapshot(generator.observe(request, Optional.empty()), Map.of())));
        close(ledger);
        ledger = reopen();
        try {
            var repository = repo(ledger);
            var other = UUID.randomUUID();
            assertTrue(await(repository.hasObserved(ACTOR, CANDIDATE)));
            assertFalse(await(repository.hasObserved(other, CANDIDATE)));
            assertFalse(await(repository.hasObserved(ACTOR, UUID.randomUUID())));
            assertEquals(CANDIDATE, await(repository.observedWildCandidate(tagged, ACTOR)).orElseThrow().snapshot().candidate().candidateId());
            assertTrue(await(repository.observedWildCandidate(tagged, other)).isEmpty());
            var repeated = await(repository.observe(operation(), other, tagged, WOLF,
                    () -> { throw new AssertionError("Existing wolf was rolled again"); }));
            assertTrue(await(repository.hasObserved(other, CANDIDATE)));
            assertEquals(CANDIDATE, await(repository.observedWildCandidate(tagged, other)).orElseThrow().snapshot().candidate().candidateId());
            assertEquals(request, repeated.snapshot().candidate().replay().request());
            assertEquals(policy.reference(), repeated.snapshot().candidate().replay().context().policy().reference());
            assertEquals(first.version(), repeated.version());
            assertEquals(TamingSnapshots.candidate(first.snapshot()), TamingSnapshots.candidate(repeated.snapshot()));
            assertTrue(await(ledger.pending(10)).isEmpty());
        } finally {
            close(ledger);
        }
    }
    @Test void foxObservationPersistsItsOwnFounderAndDistribution() throws Exception {
        var fox = ObservableCanid.forRole("Fox").orElseThrow();
        var distribution = fox.distribution(BUNDLE);
        var config = new ConfigurationRuntime(BUNDLE, BUNDLE.defaults()).snapshot();
        var generator = new WildGenomeGenerator(config.wildContext(distribution));
        var request = new WildGenomeGenerator.Request(NPC, CANDIDATE, fox.founder(), fox.affinity(NPC), 954);
        var ledger = create();
        try {
            await(repo(ledger).observe(operation(), ACTOR, NPC, fox.founder(),
                    () -> new CandidateSnapshot(generator.observe(request, Optional.empty()), Map.of())));
        } finally {
            close(ledger);
        }

        ledger = reopen();
        try {
            var repeated = await(repo(ledger).observe(operation(), UUID.randomUUID(), NPC, fox.founder(),
                    () -> { throw new AssertionError("Existing fox was rolled again"); }));
            var candidate = repeated.snapshot().candidate();
            assertEquals(request, candidate.replay().request());
            assertEquals(fox.founder(), candidate.form().historicalForm());
            assertEquals(distribution.reference(), candidate.replay().context().policy().reference());
        } finally {
            close(ledger);
        }
    }

    @Test void firstWildContactRequiresObservationAndRetryKeepsSeed() throws Exception {
        var ledger = create();
        try {
            var repository = repo(ledger);
            assertTrue(await(repository.observedWildAttempt(NPC, ACTOR)).isEmpty());
            var candidate = observe(repository);
            assertTrue(await(repository.observedWildAttempt(NPC, UUID.randomUUID())).isEmpty());
            var started = await(repository.begin(operation(), session(candidate.snapshot())));
            var snapshot = started.snapshot();
            var interrupted = snapshot.after(new TamingResolver(snapshot.state().context())
                    .interrupt(snapshot.state()), CLOCK.plusSeconds(1));
            var saved = await(repository.save(operation(), ACTOR, started.version(), interrupted));
            var deadline = saved.snapshot().retryAt().orElseThrow();
            assertInstanceOf(IllegalStateException.class, failed(repository.retryWild(operation(), NPC, ACTOR,
                    UUID.randomUUID(), saved, deadline.minusNanos(1), null)));
            var replacement = await(repository.retryWild(operation(), NPC, ACTOR, UUID.randomUUID(), saved, deadline, null));
            assertEquals(snapshot.candidateId(), replacement.snapshot().candidateId());
            assertEquals(snapshot.state().context().contactSeed(), replacement.snapshot().state().context().contactSeed());
            assertEquals(saved.snapshot().retainedTrust(), replacement.snapshot().state().trust());
            assertEquals(replacement, await(repository.observedWildAttempt(NPC, ACTOR)).orElseThrow().session().orElseThrow());
        } finally {
            close(ledger);
        }
    }

    @Test void wildRetryAtReadsTheStoredDeadline() throws Exception {
        var ledger = create();
        try {
            var repository = repo(ledger);
            assertTrue(await(repository.wildRetryAt(NPC)).isEmpty());
            var candidate = observe(repository);
            var started = await(repository.begin(operation(), session(candidate.snapshot())));
            assertTrue(await(repository.wildRetryAt(NPC)).isEmpty(), "an active contact is not fatigue");
            var interrupted = started.snapshot().after(new TamingResolver(started.snapshot().state().context())
                    .interrupt(started.snapshot().state()), CLOCK.plusSeconds(1));
            var saved = await(repository.save(operation(), ACTOR, started.version(), interrupted));
            assertTrue(saved.snapshot().retryAt().orElseThrow().isAfter(CLOCK));
            assertEquals(saved.snapshot().retryAt(), await(repository.wildRetryAt(NPC)));
        } finally {
            close(ledger);
        }
    }

    @Test void transferWildInterruptsIncumbentAndStartsFreshTrustInTheSameSlot() throws Exception {
        var ledger = create();
        try {
            var repository = repo(ledger);
            var candidate = observe(repository);
            var initial = await(repository.begin(operation(), session(candidate.snapshot())));
            var advanced = await(repository.save(operation(), ACTOR, initial.version(),
                    turn(initial.snapshot(), TamingRules.ActionId.OFFER_FOOD, 1)));
            var newcomer = UUID.randomUUID();
            var next = UUID.randomUUID();
            assertInstanceOf(LedgerConflict.class, failed(repository.transferWild(operation(), NPC, newcomer, next, advanced, CLOCK.plusSeconds(2))));
            await(repository.observe(operation(), newcomer, NPC, WOLF, TamingStoreFixtures::candidate));
            var operation = operation();
            var moved = await(repository.transferWild(operation, NPC, newcomer, next, advanced, CLOCK.plusSeconds(2)));
            assertEquals(moved, await(repository.transferWild(operation, NPC, newcomer, next, advanced, CLOCK.plusSeconds(2))));
            assertEquals(newcomer, moved.snapshot().actorId());
            assertEquals(initial.snapshot().state(), moved.snapshot().state());
            var old = await(repository.loadSession(advanced.snapshot().sessionId())).orElseThrow().snapshot();
            assertEquals(TamingResolver.Outcome.INTERRUPTED, old.state().outcome());
            assertEquals(advanced.snapshot().state().trust(), old.state().trust());
            assertEquals(moved, await(repository.currentSession(candidate.snapshot().candidate().candidateId())).orElseThrow());
        } finally {
            close(ledger);
        }
    }

    @Test void confirmedDeathClosesOnlyAnExistingCandidateAndSurvivesReopen() throws Exception {
        var ledger = create();
        var operation = operation();
        Row original;
        try {
            var repository = repo(ledger);
            await(repository.closeDeadWildCandidate(NPC));
            assertTrue(await(ledger.findNpc(NPC)).isEmpty());
            await(repository.observe(operation, ACTOR, NPC, WOLF, TamingStoreFixtures::candidate));
            original = await(ledger.findNpc(NPC)).orElseThrow();

            await(CompletableFuture.allOf(repository.closeDeadWildCandidate(NPC), repository.closeDeadWildCandidate(NPC)));
            var closed = await(ledger.findNpc(NPC)).orElseThrow();
            assertEquals(original.version().revision() + 1, closed.version().revision());
            assertEquals("genesis:closed_wild_candidate", closed.format().id().toString());
            assertEquals(original.payload(), closed.payload());
            assertEquals(original.npc(), closed.npc());
        } finally {
            close(ledger);
        }

        var reopened = reopen();
        try {
            var repository = repo(reopened);
            assertTrue(await(repository.hasObserved(ACTOR, CANDIDATE)));
            assertTrue(await(repository.findCandidate(NPC)).isEmpty());
            assertTrue(await(repository.loadCandidate(CANDIDATE)).isEmpty());
            assertTrue(await(repository.observedWildAttempt(NPC, ACTOR)).isEmpty());
            assertInstanceOf(IllegalStateException.class, failed(repository.begin(operation(), session(candidate()))));
            for (var observation : List.of(operation, operation())) {
                var denied = assertInstanceOf(IllegalStateException.class, failed(repository.observe(observation, ACTOR, NPC, WOLF,
                        () -> { throw new AssertionError("Closed candidate must not be rerolled"); })));
                assertEquals("WILD_CANDIDATE_CLOSED", denied.getMessage());
            }
        } finally {
            close(reopened);
        }
    }

    @Test void deathAndAdoptionCompeteOnTheSameCandidateRevision() throws Exception {
        var ledger = create();
        try {
            var repository = repo(ledger);
            var saved = observe(repository);
            var session = await(repository.begin(operation(), session(saved.snapshot())));
            int step = 0;
            for (var action : List.of(TamingRules.ActionId.OFFER_FOOD, TamingRules.ActionId.PLAY_INVITE,
                    TamingRules.ActionId.SOFT_VOICE, TamingRules.ActionId.GENTLE_TOUCH)) {
                session = await(repository.save(operation(), ACTOR, session.version(), turn(session.snapshot(), action, ++step)));
            }
            assertEquals(TamingResolver.Outcome.SUCCEEDED, session.snapshot().state().outcome());
            var adoption = repository.commitAdoption(operation(), ACTOR, NPC, SESSION, session.version());
            await(repository.closeDeadWildCandidate(NPC));
            boolean adopted = await(adoption.handle((receipt, failure) -> receipt != null));
            assertEquals(adopted, await(repository.loadNpcControlState(NPC)).isPresent());
            assertEquals(adopted, await(repository.findCandidate(NPC)).isPresent());
            if (!adopted) {
                var denied = assertInstanceOf(IllegalStateException.class, failed(repository.commitAdoption(
                        operation(), ACTOR, NPC, SESSION, session.version())));
                assertEquals("WILD_CANDIDATE_CLOSED", denied.getMessage());
            }
        } finally {
            close(ledger);
        }
    }

    @Test void wildScanOnlyRevealsStudiedPairsForThisViewerAndSubject() throws Exception {
        var ledger = create();
        try {
            var saved = observe(repo(ledger));
            var candidate = saved.snapshot().candidate();
            var config = new ConfigurationRuntime(BUNDLE, BUNDLE.defaults()).snapshot();
            var policy = config.knowledgeService();
            var knowledge = new KnowledgeRepository(ledger, policy, Runnable::run);
            var blueprint = new GenesisBlueprint(BUNDLE.expressionRules().references(), candidate.form().historicalForm(),
                    candidate.genome(), candidate.replay().request().seed(), List.of());
            var wild = new KnowledgeSubject(KnowledgeSubject.Kind.WILD_CANDIDATE, candidate.candidateId());
            var permissions = Set.of(DisclosureAccess.Permission.RECORD_ANALYSIS, DisclosureAccess.Permission.READ_ANALYSIS);
            var access = new DisclosureAccess(ACTOR, wild, 0, permissions);
            await(knowledge.completeScan(operation(), blueprint, access, CLOCK, CLOCK.plus(policy.geneticScan().duration()),
                    TamingRepository.wildScanPrecondition(saved)));
            var partial = await(knowledge.analysis(blueprint, access));
            assertEquals(policy.geneticScan().pairsPerScan(), partial.knownGenes().size());
            assertFalse(partial.complete());
            partial.knownGenes().forEach((gene, pair) -> assertEquals(candidate.genome().genes().get(gene), pair));
            assertTrue(await(knowledge.analysis(blueprint, new DisclosureAccess(UUID.randomUUID(), wild, 0, permissions)))
                    .knownGenes().isEmpty());
            var creature = new KnowledgeSubject(KnowledgeSubject.Kind.CREATURE, wild.id());
            assertTrue(await(knowledge.analysis(blueprint, new DisclosureAccess(ACTOR, creature, 0, permissions)))
                    .knownGenes().isEmpty());

            var fence = TamingRepository.wildScanPrecondition(saved);
            var row = await(ledger.read(fence.keySet().iterator().next())).orElseThrow();
            var update = new Change(row.key(), Optional.of(row.version()), row.version().activationEpoch(),
                    row.format(), row.payload(), row.npc());
            var operation = new OperationKey(operation(), ACTOR, ContentId.parse("genesis:test_candidate_update"), row.payload());
            await(ledger.commit(new Commit(operation, List.of(update), List.of(), row.payload())));

            var nextStart = await(knowledge.nextScanStart(ACTOR));
            var rejection = assertInstanceOf(LedgerConflict.class, failed(knowledge.completeScan(operation(),
                    blueprint, access, nextStart, nextStart.plus(policy.geneticScan().duration()), fence)));
            assertEquals(LedgerConflict.Reason.PRECONDITION_CHANGED, rejection.reason());
            assertEquals(nextStart, await(knowledge.nextScanStart(ACTOR)));
            assertEquals(partial.knownGenes(), await(knowledge.analysis(blueprint, access)).knownGenes());

            var beforeDeath = await(repo(ledger).findCandidate(candidate.npc())).orElseThrow();
            long progress = await(knowledge.wildProfiles(ACTOR, candidate.genome().familyId()));
            await(repo(ledger).closeDeadWildCandidate(candidate.npc()));
            assertTrue(await(repo(ledger).findCandidate(candidate.npc())).isEmpty());
            var deniedOnDeath = assertInstanceOf(LedgerConflict.class, failed(knowledge.completeScan(operation(),
                    blueprint, access, nextStart, nextStart.plus(policy.geneticScan().duration()),
                    TamingRepository.wildScanPrecondition(beforeDeath))));
            assertEquals(LedgerConflict.Reason.PRECONDITION_CHANGED, deniedOnDeath.reason());
            assertEquals(partial.knownGenes(), await(knowledge.analysis(blueprint, access)).knownGenes());
            assertEquals(progress, await(knowledge.wildProfiles(ACTOR, candidate.genome().familyId())));
        } finally {
            close(ledger);
        }
    }
    @Test void candidateGenomeReplayDefinitionsAndOpaqueExtensionsRoundTripWithoutCurrentConfig() {
        var candidate = candidate(); var bytes = TamingSnapshots.candidate(candidate); var decoded = TamingSnapshots.candidate(bytes);
        assertEquals(candidate.candidate().genome(), decoded.candidate().genome()); assertEquals(candidate.candidate().form(), decoded.candidate().form());
        assertEquals(candidate.candidate().replay().request(), decoded.candidate().replay().request());
        assertEquals(candidate.candidate().replay().context().catalogs().documents(), decoded.candidate().replay().context().catalogs().documents());
        assertEquals(candidate.candidate().replay().context().policy().reference(), decoded.candidate().replay().context().policy().reference());
        assertEquals(bytes, TamingSnapshots.candidate(decoded));
        var extension = new RulesetVersion(ContentId.parse("foreign:opaque"), 9); var raw = new ImmutableBytes(new byte[]{0,-1,0,42});
        var extended = new CandidateSnapshot(candidate.candidate(), Map.of(extension, raw));
        assertEquals(extended.extensions(), TamingSnapshots.candidate(TamingSnapshots.candidate(extended)).extensions());
    }
    @Test void malformedUnknownAndTamperedReplayDataAreRejected() {
        byte[] raw = TamingSnapshots.candidate(candidate()).copy();
        for (int length : new int[]{0,1,7,40,raw.length-1}) assertThrows(IllegalArgumentException.class, () -> TamingSnapshots.candidate(new ImmutableBytes(Arrays.copyOf(raw,length))));
        byte[] trailing = Arrays.copyOf(raw,raw.length+1); assertThrows(IllegalArgumentException.class, () -> TamingSnapshots.candidate(new ImmutableBytes(trailing)));
        byte[] unknown = raw.clone(); unknown[7]=2; assertThrows(IllegalArgumentException.class, () -> TamingSnapshots.candidate(new ImmutableBytes(unknown)));
        byte[] altered = raw.clone(); byte[] token = "genesis:cautious".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        int last = lastIndex(altered,token); assertTrue(last>0); altered[last+token.length-1]='x';
        assertThrows(IllegalArgumentException.class, () -> TamingSnapshots.candidate(new ImmutableBytes(altered)));
        var definitions = BUNDLE.gameplayRules().source().copy(); byte[] corrupt = raw.clone(); int at = lastIndex(corrupt,definitions); assertTrue(at>0); corrupt[at]='[';
        assertThrows(IllegalArgumentException.class, () -> TamingSnapshots.candidate(new ImmutableBytes(corrupt)));
    }
    @Test void firstObservationIsDurableAndExistingCandidateDoesNotCallTheGenerator() throws Exception {
        var ledger = create(); var repository = repo(ledger); UUID op = operation(); var calls = new AtomicInteger();
        var first = await(repository.observe(op,ACTOR,NPC,WOLF,()->{calls.incrementAndGet();return candidate();})); close(ledger);
        ledger = reopen(); repository = repo(ledger);
        var repeated = await(repository.observe(op,ACTOR,NPC,WOLF,()->{throw new AssertionError("Rerolled");}));
        var otherPlayer = await(repository.observe(operation(),UUID.randomUUID(),NPC,WOLF,()->{throw new AssertionError("Rerolled");}));
        assertEquals(1,calls.get()); assertEquals(first.snapshot().candidate().genome(),repeated.snapshot().candidate().genome());
        assertEquals(first.snapshot().candidate().candidateId(),otherPlayer.snapshot().candidate().candidateId());
        assertTrue(await(ledger.pending(10)).isEmpty()); close(ledger);
    }
    @Test void concurrentFirstObservationsHaveOneCanonicalGenomeAndBothCanReadTheWinner() throws Exception {
        var left = create(); var right = reopen(); var a = repo(left); var b = repo(right);
        var other = UUID.randomUUID();
        var first = a.observe(operation(),ACTOR,NPC,WOLF,()->candidate(CANDIDATE,42));
        var second = b.observe(operation(),other,NPC,WOLF,()->candidate(UUID.randomUUID(),99));
        var x = await(first); var y = await(second);
        assertEquals(x.snapshot().candidate().candidateId(),y.snapshot().candidate().candidateId());
        assertEquals(x.snapshot().candidate().genome(),y.snapshot().candidate().genome());
        assertEquals(x.snapshot().candidate().candidateId(),
                await(a.observedWildCandidate(NPC, ACTOR)).orElseThrow().snapshot().candidate().candidateId());
        assertEquals(y.snapshot().candidate().candidateId(),
                await(b.observedWildCandidate(NPC, other)).orElseThrow().snapshot().candidate().candidateId());
        assertEquals(x.snapshot().candidate().replay().request().seed(),y.snapshot().candidate().replay().request().seed()); close(left);close(right);
    }
    @Test void concurrentDuplicateOperationKeepsTheFirstCommittedProposal() throws Exception {
        var left = create(); var right = reopen(); UUID op = operation();
        var a = repo(left).observe(op,ACTOR,NPC,WOLF,()->candidate(CANDIDATE,42));
        var b = repo(right).observe(op,ACTOR,NPC,WOLF,()->candidate(UUID.randomUUID(),99));
        var first = await(a);var repeated = await(b);
        assertEquals(first.snapshot().candidate().candidateId(),repeated.snapshot().candidate().candidateId());
        assertEquals(first.snapshot().candidate().genome(),repeated.snapshot().candidate().genome());close(left);close(right);
    }
    @Test void actorSpeciesAndNpcScopeCannotReuseAnObservationReceipt() throws Exception {
        var ledger=create();var repository=repo(ledger);UUID op=operation();await(repository.observe(op,ACTOR,NPC,WOLF,TamingStoreFixtures::candidate));
        assertInstanceOf(LedgerConflict.class,failed(repository.observe(op,UUID.randomUUID(),NPC,WOLF,TamingStoreFixtures::candidate)));
        assertInstanceOf(IllegalArgumentException.class,failed(repository.observe(operation(),ACTOR,NPC,ContentId.parse("genesis:fox"),TamingStoreFixtures::candidate)));
        var other=new NpcIdentity(NPC.provider(),UUID.randomUUID(),NPC.entityId());
        assertInstanceOf(LedgerConflict.class,failed(repository.observe(op,ACTOR,other,WOLF,TamingStoreFixtures::candidate)));close(ledger);
    }
    @Test void sessionAndCurrentSlotSurviveReopenWithIdenticalSeedPolicyCountsAndCue() throws Exception {
        var ledger=create();var repository=repo(ledger);var candidate=observe(repository);var initial=await(repository.begin(operation(),session(candidate.snapshot())));
        var after=turn(initial.snapshot(),TamingRules.ActionId.OFFER_FOOD,1);var saved=await(repository.save(operation(),ACTOR,initial.version(),after));
        var genome=candidate.snapshot().candidate().genome();close(ledger);ledger=reopen();repository=repo(ledger);
        var loaded=await(repository.loadSession(SESSION)).orElseThrow();assertEquals(saved,loaded);assertEquals(loaded,await(repository.currentSession(CANDIDATE)).orElseThrow());
        assertEquals(genome,await(repository.loadCandidate(CANDIDATE)).orElseThrow().snapshot().candidate().genome());
        assertEquals(TamingRules.Cue.CURIOUS,new TamingResolver(loaded.snapshot().state().context()).cue(loaded.snapshot().state()));assertTrue(loaded.requiresFreshAdmission());close(ledger);
    }
    @Test void interruptionRetainedTrustAndAbsoluteDeadlineDoNotResetOnRetryOrReopen() throws Exception {
        var ledger=create();var repository=repo(ledger);var candidate=observe(repository);var initial=await(repository.begin(operation(),session(candidate.snapshot())));
        var one=await(repository.save(operation(),ACTOR,initial.version(),turn(initial.snapshot(),TamingRules.ActionId.OFFER_FOOD,1)));
        var two=await(repository.save(operation(),ACTOR,one.version(),turn(one.snapshot(),TamingRules.ActionId.PLAY_INVITE,2)));
        var interrupted=two.snapshot().after(new TamingResolver(two.snapshot().state().context()).interrupt(two.snapshot().state()),CLOCK.plusSeconds(3));
        UUID op=operation();var saved=await(repository.save(op,ACTOR,two.version(),interrupted));assertEquals(46,saved.snapshot().retainedTrust());
        var later=new TamingSessionSnapshot(interrupted.sessionId(),interrupted.candidateId(),interrupted.actorId(),interrupted.state(),CLOCK.plusSeconds(600),Optional.of(CLOCK.plusSeconds(780)),46,Map.of());
        assertEquals(saved,await(repository.save(op,ACTOR,two.version(),later)));close(ledger);ledger=reopen();
        assertEquals(saved,await(repo(ledger).loadSession(SESSION)).orElseThrow());assertEquals(CLOCK.plusSeconds(183),saved.snapshot().retryAt().orElseThrow());close(ledger);
    }
    @Test void retainedContextWinsOverARealConfigurationReloadAndBeginRetry() throws Exception {
        var ledger=create();var repository=repo(ledger);var candidate=observe(repository);UUID op=operation();var original=session(candidate.snapshot());var saved=await(repository.begin(op,original));
        var runtime=new ConfigurationRuntime(BUNDLE,BUNDLE.defaults());
        var json=JsonParser.parseString(new String(BUNDLE.documents().get("Genesis_GDD_v0.8_Server_Config.json").copy(),java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
        json.getAsJsonObject("taming").addProperty("initialTrust",25);json.getAsJsonObject("taming").addProperty("initialFear",20);
        json.getAsJsonObject("genetics").getAsJsonObject("wildArcana").addProperty("ordinaryCandidateRate",1);
        runtime.reload(new ByteArrayInputStream(json.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)),"test");
        var changed=TamingSessionSnapshot.start(SESSION,CANDIDATE,ACTOR,runtime.snapshot().tamingResolver(candidate.snapshot().candidate().genome(),"different seed"),CLOCK.plusSeconds(100));
        assertEquals(saved,await(repository.begin(op,changed)));close(ledger);ledger=reopen();
        assertEquals(original,await(repo(ledger).loadSession(SESSION)).orElseThrow().snapshot());
        assertEquals(BUNDLE.defaults().genetics().wildArcana(),await(repo(ledger).loadCandidate(CANDIDATE)).orElseThrow().snapshot().candidate().replay().context().arcana());close(ledger);
    }
    @Test void sessionSlotPreventsASecondActorAndFailedStartLeavesNoPartialRecord() throws Exception {
        var ledger=create();var repository=repo(ledger);var candidate=observe(repository);var first=await(repository.begin(operation(),session(candidate.snapshot())));
        var version=await(repository.loadCandidate(CANDIDATE)).orElseThrow().version();UUID otherId=UUID.randomUUID();
        var other=TamingSessionSnapshot.start(otherId,CANDIDATE,UUID.randomUUID(),new TamingResolver(first.snapshot().state().context()),CLOCK);
        assertInstanceOf(LedgerConflict.class,failed(repository.begin(operation(),other)));
        assertTrue(await(repository.loadSession(otherId)).isEmpty());assertEquals(first,await(repository.currentSession(CANDIDATE)).orElseThrow());
        assertEquals(version,await(repository.loadCandidate(CANDIDATE)).orElseThrow().version());close(ledger);
    }
    @Test void staleProgressContextChangesTerminalWritesAndActorChangesAreDenied() throws Exception {
        var ledger=create();var repository=repo(ledger);var candidate=observe(repository);var first=await(repository.begin(operation(),session(candidate.snapshot())));
        var one=await(repository.save(operation(),ACTOR,first.version(),turn(first.snapshot(),TamingRules.ActionId.OFFER_FOOD,1)));
        assertInstanceOf(LedgerConflict.class,failed(repository.save(operation(),ACTOR,first.version(),one.snapshot())));
        assertInstanceOf(IllegalArgumentException.class,failed(repository.save(operation(),UUID.randomUUID(),one.version(),one.snapshot())));
        assertInstanceOf(IllegalArgumentException.class,failed(repository.save(operation(),ACTOR,one.version(),one.snapshot())));
        var interrupted=one.snapshot().after(new TamingResolver(one.snapshot().state().context()).interrupt(one.snapshot().state()),CLOCK.plusSeconds(2));
        var terminal=await(repository.save(operation(),ACTOR,one.version(),interrupted));
        assertInstanceOf(IllegalArgumentException.class,failed(repository.save(operation(),ACTOR,terminal.version(),interrupted)));
        assertEquals(terminal,await(repository.loadSession(SESSION)).orElseThrow());close(ledger);
    }
    @Test void saveRetryReturnsItsOriginalSnapshotEvenAfterLaterProgress() throws Exception {
        var ledger=create();var repository=repo(ledger);var candidate=observe(repository);var first=await(repository.begin(operation(),session(candidate.snapshot())));
        UUID op=operation();var proposal=turn(first.snapshot(),TamingRules.ActionId.OFFER_FOOD,1);var one=await(repository.save(op,ACTOR,first.version(),proposal));
        var two=await(repository.save(operation(),ACTOR,one.version(),turn(one.snapshot(),TamingRules.ActionId.PLAY_INVITE,2)));
        assertEquals(one,await(repository.save(op,ACTOR,first.version(),proposal)));assertEquals(two,await(repository.loadSession(SESSION)).orElseThrow());close(ledger);
    }
    @Test void unknownExtensionsRemainByteExactButBlockDependentSessionWrites() throws Exception {
        var ledger=create();var repository=repo(ledger);var base=candidate();
        var extension=new RulesetVersion(ContentId.parse("foreign:opaque"),17);var raw=new ImmutableBytes(new byte[]{0,-1,42,0});
        var candidate=await(repository.observe(operation(),ACTOR,NPC,WOLF,()->new CandidateSnapshot(base.candidate(),Map.of(extension,raw))));
        assertEquals(raw,candidate.snapshot().extensions().get(extension));close(ledger);ledger=reopen();repository=repo(ledger);
        var loaded=await(repository.loadCandidate(CANDIDATE)).orElseThrow();assertEquals(raw,loaded.snapshot().extensions().get(extension));
        assertInstanceOf(IllegalArgumentException.class,failed(repository.begin(operation(),session(loaded.snapshot()))));assertTrue(await(repository.currentSession(CANDIDATE)).isEmpty());close(ledger);
    }
    @Test void unknownEnvelopeAndCorruptPayloadAreNotOverwrittenOrRegenerated() throws Exception {
        var ledger=create();var repository=repo(ledger);observe(repository);var row=await(ledger.findNpc(NPC)).orElseThrow();
        var future=new RulesetVersion(TamingSnapshots.CANDIDATE.id(),99);
        var operation=new OperationKey(operation(),ACTOR,ContentId.parse("test:future"),new ImmutableBytes(new byte[0]));
        await(ledger.commit(new Commit(operation,List.of(new Change(row.key(),Optional.of(row.version()),0,future,row.payload(),row.npc())),List.of(),row.payload())));
        assertInstanceOf(IllegalArgumentException.class,failed(repository.observe(operation(),ACTOR,NPC,WOLF,()->{throw new AssertionError("Fallback generation");})));
        assertEquals(row.payload(),await(ledger.read(row.key())).orElseThrow().payload());close(ledger);
    }
    @Test void sessionCodecPinsCandidateAndRejectsChangedScaleDeadlinesAndUnknownSchema() {
        var candidate=candidate();var initial=session(candidate);var bytes=TamingSnapshots.session(initial,candidate);
        assertEquals(initial,TamingSnapshots.session(bytes,candidate));
        var other=candidate(UUID.randomUUID(),99);assertThrows(IllegalArgumentException.class,()->TamingSnapshots.session(bytes,other));
        byte[] raw=bytes.copy();raw[7]=2;assertThrows(IllegalArgumentException.class,()->TamingSnapshots.session(new ImmutableBytes(raw),candidate));
        assertThrows(IllegalArgumentException.class,()->TamingSnapshots.session(new ImmutableBytes(Arrays.copyOf(bytes.copy(),bytes.size()-1)),candidate));
        var context=initial.state().context();
        var forged=new TamingResolver.Context(context.configRevision(),context.algorithm(),context.rulesReference(),context.rulesSha256(),context.policy(),context.rules(),context.family(),context.contactSeed(),new java.math.BigDecimal("2"));
        var changed=TamingSessionSnapshot.start(SESSION,CANDIDATE,ACTOR,new TamingResolver(forged),CLOCK);
        assertThrows(IllegalArgumentException.class,()->TamingSnapshots.session(changed,candidate));
        var interrupted=initial.after(new TamingResolver(context).interrupt(initial.state()),CLOCK.plusSeconds(1));
        assertThrows(IllegalArgumentException.class,()->new TamingSessionSnapshot(SESSION,CANDIDATE,ACTOR,interrupted.state(),interrupted.updatedAt(),Optional.of(CLOCK),interrupted.retainedTrust(),Map.of()));
        assertThrows(IllegalArgumentException.class,()->new TamingSessionSnapshot(SESSION,CANDIDATE,ACTOR,interrupted.state(),interrupted.updatedAt(),interrupted.retryAt(),99,Map.of()));
    }
    @Test void aGlobalSessionIdCollisionRollsBackTheOtherCandidatesSlot() throws Exception {
        var ledger=create();var repository=repo(ledger);var first=observe(repository);await(repository.begin(operation(),session(first.snapshot())));
        var npc=new NpcIdentity(NPC.provider(),NPC.worldId(),UUID.randomUUID());UUID otherId=UUID.randomUUID();
        var second=await(repository.observe(operation(),ACTOR,npc,WOLF,()->candidate(otherId,99,npc)));
        var initial=TamingSessionSnapshot.start(SESSION,otherId,ACTOR,new TamingResolver(session(second.snapshot()).state().context()),CLOCK);
        assertInstanceOf(LedgerConflict.class,failed(repository.begin(operation(),initial)));
        assertTrue(await(repository.currentSession(otherId)).isEmpty());
        assertEquals(second.version(),await(repository.loadCandidate(otherId)).orElseThrow().version());close(ledger);
    }
    @Test void unknownSessionExtensionsAreRetainedAndStopProgress() throws Exception {
        var ledger=create();var repository=repo(ledger);var candidate=observe(repository);var initial=await(repository.begin(operation(),session(candidate.snapshot())));
        var extension=new RulesetVersion(ContentId.parse("foreign:session"),1);var raw=new ImmutableBytes(new byte[]{-1,0,99});
        var snapshot=new TamingSessionSnapshot(SESSION,CANDIDATE,ACTOR,initial.snapshot().state(),CLOCK,Optional.empty(),initial.snapshot().retainedTrust(),Map.of(extension,raw));
        var key=new Key(ContentId.parse("genesis:taming_session"),SESSION);var row=await(ledger.read(key)).orElseThrow();
        var payload=TamingSnapshots.session(snapshot,candidate.snapshot());
        await(ledger.commit(new Commit(new OperationKey(operation(),ACTOR,ContentId.parse("test:extension"),raw),List.of(new Change(key,Optional.of(row.version()),0,row.format(),payload,Optional.empty())),List.of(),raw)));
        close(ledger);ledger=reopen();repository=repo(ledger);var loaded=await(repository.loadSession(SESSION)).orElseThrow();
        assertEquals(raw,loaded.snapshot().extensions().get(extension));
        assertInstanceOf(IllegalArgumentException.class,failed(repository.save(operation(),ACTOR,loaded.version(),turn(loaded.snapshot(),TamingRules.ActionId.OFFER_FOOD,1))));
        assertEquals(payload,await(ledger.read(key)).orElseThrow().payload());close(ledger);
    }
    @Test void successfulMathStateIsDurableButNeverAdoptsOrEmitsWorldEffects() throws Exception {
        var ledger=create();var repository=repo(ledger);var candidate=observe(repository);var current=await(repository.begin(operation(),session(candidate.snapshot())));
        int time=0;
        for(var action:List.of(TamingRules.ActionId.OFFER_FOOD,TamingRules.ActionId.PLAY_INVITE,TamingRules.ActionId.SOFT_VOICE,TamingRules.ActionId.GENTLE_TOUCH)) {
            current=await(repository.save(operation(),ACTOR,current.version(),turn(current.snapshot(),action,++time)));
        }
        assertEquals(TamingResolver.Outcome.SUCCEEDED,current.snapshot().state().outcome());assertTrue(await(ledger.pending(10)).isEmpty());
        var expected=current;close(ledger);ledger=reopen();var restored=await(repo(ledger).currentSession(CANDIDATE)).orElseThrow();
        assertEquals(expected,restored);assertTrue(restored.requiresFreshAdmission());assertTrue(await(ledger.pending(10)).isEmpty());close(ledger);
    }
    @Test void concurrentSessionStartsCannotCreateTwoAttemptsForOneCandidate() throws Exception {
        var left=create();var right=reopen();var candidate=observe(repo(left));var first=session(candidate.snapshot());
        var second=TamingSessionSnapshot.start(UUID.randomUUID(),CANDIDATE,UUID.randomUUID(),new TamingResolver(first.state().context()),CLOCK);
        var a=repo(left).begin(operation(),first);var b=repo(right).begin(operation(),second);int won=0;
        for(var future:List.of(a,b)){try{await(future);won++;}catch(ExecutionException failure){assertInstanceOf(LedgerConflict.class,failure.getCause());}}
        assertEquals(1,won);var winner=await(repo(left).currentSession(CANDIDATE)).orElseThrow();
        assertEquals(winner,await(repo(right).loadSession(winner.snapshot().sessionId())).orElseThrow());close(left);close(right);
    }
    @Test void separateProcessesRestoreActiveThenInterruptedStateWithoutReroll() throws Exception {
        Path file=directory.resolve("process.db");
        for(String action:List.of("write","continue","check")) {
            Path output=directory.resolve(action+".log");
            var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"--enable-native-access=ALL-UNNAMED","-cp",System.getProperty("genesis.testRuntimeClasspath"),TamingStoreRestartWorker.class.getName(),file.toString(),action).redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try { assertTrue(process.waitFor(25,TimeUnit.SECONDS));assertEquals(0,process.exitValue(),()->read(output));assertTrue(Files.readString(output).contains("TAMING_RESTART_PASS "+action)); }
            finally { if(process.isAlive())process.destroyForcibly(); }
        }
    }
    private static String read(Path path) {try{return Files.readString(path);}catch(Exception failure){return failure.toString();}}

    private static int lastIndex(byte[] input, byte[] token) {
        outer:
        for (int i = input.length - token.length; i >= 0; i--) {
            for (int j = 0; j < token.length; j++) {
                if (input[i + j] != token[j]) continue outer;
            }
            return i;
        }
        return -1;
    }
}
