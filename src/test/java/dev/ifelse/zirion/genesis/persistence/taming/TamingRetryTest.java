package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.taming.*;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

class TamingRetryTest {
    @TempDir Path directory;
    static UUID op() { return UUID.randomUUID(); }
    SqliteLedger create() throws Exception { return await(SqliteLedger.create(directory.resolve("retry.db"),STORE,BUNDLE.defaults().storage().sqlite(),TIMEOUT)); }
    SqliteLedger reopen() throws Exception { return await(SqliteLedger.open(directory.resolve("retry.db"),STORE,BUNDLE.defaults().storage().sqlite(),TIMEOUT)); }
    static TamingRepository boot(SqliteLedger ledger) throws Exception { return await(TamingRepository.openRuntime(ledger,ForkJoinPool.commonPool())); }
    static Throwable failed(CompletableFuture<?> future) {
        var error=assertThrows(ExecutionException.class,()->future.get(20,TimeUnit.SECONDS)).getCause();
        while(error instanceof CompletionException && error.getCause()!=null)error=error.getCause();return error;
    }
    static TamingSessionSnapshot interruptedSnapshot() {
        var two=turn(turn(session(candidate()),TamingRules.ActionId.OFFER_FOOD,1),TamingRules.ActionId.PLAY_INVITE,2);
        return two.after(new TamingResolver(two.state().context()).interrupt(two.state()),CLOCK.plusSeconds(3));
    }
    static TamingRepository.StoredSession interrupted(TamingRepository repo) throws Exception {
        var candidate=await(repo.observe(op(),ACTOR,NPC,WOLF,TamingStoreFixtures::candidate));
        var initial=await(repo.begin(op(),session(candidate.snapshot())));
        var one=await(repo.save(op(),ACTOR,initial.version(),turn(initial.snapshot(),TamingRules.ActionId.OFFER_FOOD,1)));
        var two=await(repo.save(op(),ACTOR,one.version(),turn(one.snapshot(),TamingRules.ActionId.PLAY_INVITE,2)));
        return await(repo.save(op(),ACTOR,two.version(),interruptedSnapshot()));
    }
    @Test void retryKeepsGenomeSeedAndRetainedTrustButStartsNewCountersAtTrustedCurrentFear() throws Exception {
        var ledger=create();var repo=boot(ledger);var previous=interrupted(repo);var nextId=op();
        var candidateBefore=TamingSnapshots.candidate(await(repo.loadCandidate(CANDIDATE)).orElseThrow().snapshot());
        try(var scene=new RetryTestScene()) {
            scene.checks.freeze();scene.clock.set(previous.snapshot().retryAt().orElseThrow());
            var retried=await(scene.retry(repo,op(),SESSION,nextId,ACTOR));var snapshot=retried.session().snapshot();
            assertEquals(previous.snapshot().state().context(),snapshot.state().context());assertEquals(46,snapshot.state().trust());
            assertEquals(9,snapshot.state().fear());assertEquals(0,snapshot.state().turns());assertTrue(snapshot.state().uses().isEmpty());
            assertEquals(TamingResolver.Outcome.ACTIVE,snapshot.state().outcome());assertTrue(snapshot.retryAt().isEmpty());
            assertEquals(previous.snapshot(),await(repo.loadSession(SESSION)).orElseThrow().snapshot());
            assertEquals(nextId,await(repo.currentSession(CANDIDATE)).orElseThrow().snapshot().sessionId());
            assertEquals(candidateBefore,TamingSnapshots.candidate(await(repo.loadCandidate(CANDIDATE)).orElseThrow().snapshot()));
            var resolver=new TamingResolver(snapshot.state().context());assertEquals(TamingRules.Cue.HUNGRY,resolver.cue(snapshot.state()));
            var result=resolver.turn(snapshot.state(),new TamingResolver.Request(0,resolver.cue(snapshot.state()),TamingRules.ActionId.OFFER_FOOD),FACTS);
            var advanced=await(retried.save(op(),snapshot.after(result,scene.clock.instant().plusSeconds(1))));
            assertEquals(70,advanced.session().snapshot().state().trust());
            failed(scene.retry(repo,op(),SESSION,op(),ACTOR));failed(scene.resume(repo,SESSION));
            assertTrue(await(ledger.pending(10)).isEmpty());await(advanced.release());
        } finally {await(ledger.closeAsync());}
    }
    @ParameterizedTest @ValueSource(longs={-1,0,1}) void cooldownUsesPersistedAbsoluteDeadlineIncludingNanosecondBoundary(long delta) throws Exception {
        var ledger=create();var repo=boot(ledger);var previous=interrupted(repo);var candidate=await(repo.loadCandidate(CANDIDATE));
        try(var scene=new RetryTestScene()) {
            scene.checks.freeze();scene.clock.set(previous.snapshot().retryAt().orElseThrow().plusNanos(delta));var id=op();
            var future=scene.retry(repo,op(),SESSION,id,ACTOR);
            if(delta<0) {
                failed(future);assertEquals(0,scene.reads.get());assertEquals(previous,await(repo.loadSession(SESSION)).orElseThrow());
                var unchanged=await(repo.loadCandidate(CANDIDATE)).orElseThrow();assertEquals(candidate.orElseThrow().version(),unchanged.version());
                assertEquals(TamingSnapshots.candidate(candidate.orElseThrow().snapshot()),TamingSnapshots.candidate(unchanged.snapshot()));assertTrue(await(repo.loadSession(id)).isEmpty());
            } else {
                await(await(future).release());
            }
        } finally {await(ledger.closeAsync());}
    }
    @ParameterizedTest @ValueSource(booleans={false,true}) void parallelRetriesHaveOneWinnerIncludingDuplicateRequests(boolean duplicate) throws Exception {
        var ledger=create();var repo=boot(ledger);var previous=interrupted(repo);
        try(var scene=new RetryTestScene()) {
            var entered=new CountDownLatch(2);var release=new CompletableFuture<Boolean>();var calls=new AtomicInteger();
            scene.checks.register(ContentId.parse("test:barrier"),request->{if(calls.incrementAndGet()<=2){entered.countDown();return release;}return CompletableFuture.completedFuture(true);});
            scene.checks.freeze();scene.clock.set(previous.snapshot().retryAt().orElseThrow());UUID request=op(),firstId=op(),secondId=duplicate?firstId:op();
            var a=scene.retry(repo,request,SESSION,firstId,ACTOR);var b=scene.retry(repo,duplicate?request:op(),SESSION,secondId,ACTOR);
            assertTrue(entered.await(5,TimeUnit.SECONDS));release.complete(true);var winners=new ArrayList<SessionResumeCoordinator.Resumed>();
            for(var future:List.of(a,b)){try{winners.add(await(future));}catch(ExecutionException ignored){}}
            assertEquals(1,winners.size());var winner=winners.getFirst();var current=await(repo.currentSession(CANDIDATE)).orElseThrow();
            assertEquals(winner.session(),current);assertEquals(46,current.snapshot().state().trust());failed(scene.resume(repo,current.snapshot().sessionId()));
            if(!duplicate)assertTrue(await(repo.loadSession(current.snapshot().sessionId().equals(firstId)?secondId:firstId)).isEmpty());
            failed(scene.retry(repo,request,SESSION,firstId,ACTOR));await(winner.release());
        } finally {await(ledger.closeAsync());}
    }
    @Test void unknownRightsMissingFearAndUnboundFearDenyWithoutCreatingAnotherAttempt() throws Exception {
        var ledger=create();var repo=boot(ledger);var previous=interrupted(repo);
        try(var scene=new RetryTestScene()) {
            scene.checks.freeze();scene.clock.set(previous.snapshot().retryAt().orElseThrow());
            scene.permission=Gate.UNKNOWN;failed(scene.retry(repo,op(),SESSION,op(),ACTOR));scene.permission=Gate.PASS;
            scene.auth=null;failed(scene.retry(repo,op(),SESSION,op(),ACTOR));scene.auth=new StateVersion(op(),3);
            scene.fear=OptionalInt.empty();failed(scene.retry(repo,op(),SESSION,op(),ACTOR));scene.fear=OptionalInt.of(100);failed(scene.retry(repo,op(),SESSION,op(),ACTOR));
            scene.fear=OptionalInt.of(9);scene.fearSubject=new StateVersion(op(),4);failed(scene.retry(repo,op(),SESSION,op(),ACTOR));scene.fearSubject=scene.subject;
            scene.publisher.revoke();failed(scene.retry(repo,op(),SESSION,op(),ACTOR));
            assertEquals(previous,await(repo.currentSession(CANDIDATE)).orElseThrow());assertTrue(await(ledger.read(ResumeLeases.key(SESSION))).isEmpty());
        } finally {await(ledger.closeAsync());}
    }
    @ParameterizedTest @ValueSource(ints={2,3}) void revokedRightsBeforeOrAfterActivationDoNotCreateDuplicateAttempts(int call) throws Exception {
        var ledger=create();var repo=boot(ledger);var previous=interrupted(repo);UUID id=op();
        try(var scene=new RetryTestScene()) {
            var calls=new AtomicInteger();scene.checks.register(ContentId.parse("test:revoke"),request->{if(calls.incrementAndGet()==call)scene.permission=Gate.BLOCKED;return CompletableFuture.completedFuture(true);});
            scene.checks.freeze();scene.clock.set(previous.snapshot().retryAt().orElseThrow());failed(scene.retry(repo,op(),SESSION,id,ACTOR));
            assertEquals(previous.snapshot(),await(repo.loadSession(SESSION)).orElseThrow().snapshot());scene.permission=Gate.PASS;
            if(call==2) {
                assertTrue(await(repo.loadSession(id)).isEmpty());assertEquals(SESSION,await(repo.currentSession(CANDIDATE)).orElseThrow().snapshot().sessionId());
                await(await(scene.retry(repo,op(),SESSION,op(),ACTOR)).release());
            } else {
                assertEquals(id,await(repo.currentSession(CANDIDATE)).orElseThrow().snapshot().sessionId());
                failed(scene.retry(repo,op(),SESSION,op(),ACTOR));var resumed=await(scene.resume(repo,id));
                assertEquals(46,resumed.session().snapshot().state().trust());await(resumed.release());
            }
        } finally {await(ledger.closeAsync());}
    }
    @Test void liveFearChangeAndClockRollbackDuringBeforeLeaveTheInterruptedSlotAvailable() throws Exception {
        var ledger=create();var repo=boot(ledger);var previous=interrupted(repo);
        try(var scene=new RetryTestScene()) {
            scene.clock.set(previous.snapshot().retryAt().orElseThrow());var calls=new AtomicInteger();
            scene.checks.register(ContentId.parse("test:change_fear"),request->{if(calls.incrementAndGet()==2)scene.fear=OptionalInt.of(10);return CompletableFuture.completedFuture(true);});scene.checks.freeze();
            failed(scene.retry(repo,op(),SESSION,op(),ACTOR));assertEquals(SESSION,await(repo.currentSession(CANDIDATE)).orElseThrow().snapshot().sessionId());
            assertEquals(previous.snapshot(),await(repo.loadSession(SESSION)).orElseThrow().snapshot());await(await(scene.retry(repo,op(),SESSION,op(),ACTOR)).release());
        } finally {await(ledger.closeAsync());}
        // Fresh store for independent clock rollback: passing cooldown before Before is insufficient.
        var second=directory.resolve("clock");var storage=StorageRuntime.start(second,BUNDLE.defaults().storage(),TIMEOUT);await(storage.ready());
        try(var scene=new RetryTestScene()) {
            await(storage.use(repo2->CompletableFuture.supplyAsync(()->{try{return interrupted(repo2);}catch(Exception e){throw new CompletionException(e);}})));
            var deadline=interruptedSnapshot().retryAt().orElseThrow();scene.clock.set(deadline);
            scene.checks.register(ContentId.parse("test:clock"),request->{scene.clock.set(deadline.minusNanos(1));return CompletableFuture.completedFuture(true);});scene.checks.freeze();
            failed(storage.retry(scene.admission,op(),SESSION,op(),ACTOR,scene::retryFrame,scene.world,Duration.ofSeconds(2),scene.clock));
            assertEquals(interruptedSnapshot(),await(storage.use(repo2->repo2.currentSession(CANDIDATE))).orElseThrow().snapshot());
        } finally {await(storage.closeAsync());}
    }
    @Test void historicalSessionIdCollisionRollsBackSlotAndKeepsBothOldSnapshots() throws Exception {
        var ledger=create();var repo=boot(ledger);var previous=interrupted(repo);
        try(var scene=new RetryTestScene()) {
            scene.checks.freeze();scene.clock.set(previous.snapshot().retryAt().orElseThrow());UUID id=op();var active=await(scene.retry(repo,op(),SESSION,id,ACTOR));
            var snapshot=active.session().snapshot();var terminal=snapshot.after(new TamingResolver(snapshot.state().context()).interrupt(snapshot.state()),scene.clock.instant().plusSeconds(1));
            var saved=await(active.save(op(),terminal));scene.clock.set(terminal.retryAt().orElseThrow());failed(scene.retry(repo,op(),id,SESSION,ACTOR));
            assertEquals(terminal,await(repo.currentSession(CANDIDATE)).orElseThrow().snapshot());assertEquals(previous.snapshot(),await(repo.loadSession(SESSION)).orElseThrow().snapshot());
            assertEquals(35,terminal.retainedTrust());var next=await(scene.retry(repo,op(),id,op(),ACTOR));assertEquals(35,next.session().snapshot().state().trust());
            failed(saved.release());await(next.release());
        } finally {await(ledger.closeAsync());}
    }
    @Test void oldHandleAndRawBeginCannotBypassCooldownOrReleaseTheRetryWinner() throws Exception {
        var ledger=create();var repo=boot(ledger);var previous=interrupted(repo);
        try(var scene=new RetryTestScene()) {
            scene.checks.freeze();scene.clock.set(previous.snapshot().retryAt().orElseThrow());
            failed(scene.retry(repo,op(),SESSION,op(),op()));failed(scene.retry(repo,op(),SESSION,SESSION,ACTOR));
            failed(scene.retry(new TamingRepository(ledger,Runnable::run),op(),SESSION,op(),ACTOR));
            failed(repo.begin(op(),TamingSessionSnapshot.start(op(),CANDIDATE,ACTOR,new TamingResolver(previous.snapshot().state().context()),CLOCK)));
            assertEquals(0,scene.reads.get());var winner=await(scene.retry(repo,op(),SESSION,op(),ACTOR));
            failed(scene.retry(repo,op(),winner.session().snapshot().sessionId(),op(),ACTOR));
            var next=winner.session().snapshot();failed(repo.save(op(),ACTOR,winner.session().version(),turn(next,TamingRules.ActionId.OFFER_FOOD,184)));
            await(winner.release());
        } finally {await(ledger.closeAsync());}
    }
    @Test void pendingRetryAfterRestartNeedsFreshAdmissionAndNeverConsumesTrustTwice() throws Exception {
        var ledger=create();var repo=boot(ledger);var previous=interrupted(repo);var deadline=previous.snapshot().retryAt().orElseThrow();UUID id=op();
        await(repo.claimRetry(op(),ACTOR,previous,id,deadline));await(ledger.closeAsync());ledger=reopen();repo=boot(ledger);
        try(var scene=new RetryTestScene()) {
            scene.checks.freeze();scene.clock.set(deadline);scene.permission=Gate.UNKNOWN;failed(scene.retry(repo,op(),SESSION,id,ACTOR));scene.permission=Gate.PASS;
            var next=await(scene.retry(repo,op(),SESSION,id,ACTOR));assertEquals(46,next.session().snapshot().state().trust());await(next.release());
        } finally {await(ledger.closeAsync());}
    }
    @Test void storageLifecycleTracksRetryAndRejectsLateWrites() throws Exception {
        var storage=StorageRuntime.start(directory,BUNDLE.defaults().storage(),TIMEOUT);await(storage.ready());
        try(var scene=new RetryTestScene()) {
            var previous=await(storage.use(repo->CompletableFuture.supplyAsync(()->{try{return interrupted(repo);}catch(Exception e){throw new CompletionException(e);}})));
            scene.checks.freeze();scene.clock.set(previous.snapshot().retryAt().orElseThrow());
            var active=await(storage.retry(scene.admission,op(),SESSION,op(),ACTOR,scene::retryFrame,scene.world,Duration.ofSeconds(2),scene.clock));
            await(storage.closeAsync());failed(active.release());
        } finally {await(storage.closeAsync());}
    }
    @ParameterizedTest @ValueSource(ints={0,79,80,99}) void authoritativeFearIsNotResetAndPanicIsNotACompletedFailure(int fear) {
        var previous=interruptedSnapshot();var next=previous.retry(op(),previous.retryAt().orElseThrow(),fear);
        assertEquals(46,next.state().trust());assertEquals(fear,next.state().fear());assertEquals(previous.state().context(),next.state().context());
        if(fear>=80)assertEquals(TamingRules.Cue.FRIGHTENED,new TamingResolver(next.state().context()).cue(next.state()));
    }
    @Test void activeSuccessfulAndFailedAttemptsCannotUseInterruptedRetryPolicy() {
        var initial=session(candidate());var context=initial.state().context();var resolver=new TamingResolver(context);
        assertThrows(IllegalArgumentException.class,()->resolver.retry(initial.state(),9));
        var fearFailure=new TamingResolver.State(context,20,100,1,Map.of(TamingRules.ActionId.GENTLE_TOUCH,1),TamingResolver.Outcome.FEAR_FAILURE);
        var turnFailure=new TamingResolver.State(context,20,15,6,Map.of(TamingRules.ActionId.OFFER_FOOD,6),TamingResolver.Outcome.TURN_LIMIT_FAILURE);
        var success=new TamingResolver.State(context,100,4,3,Map.of(TamingRules.ActionId.OFFER_FOOD,1,TamingRules.ActionId.SOFT_VOICE,1,TamingRules.ActionId.GENTLE_TOUCH,1),TamingResolver.Outcome.SUCCEEDED);
        for(var state:List.of(fearFailure,turnFailure,success))assertThrows(IllegalArgumentException.class,()->resolver.retry(state,9));
        assertThrows(IllegalArgumentException.class,()->resolver.retry(interruptedSnapshot().state(),100));
        assertThrows(IllegalArgumentException.class,()->resolver.retry(interruptedSnapshot().state(),-1));
    }
    @ParameterizedTest @ValueSource(booleans={false,true}) void beforeVetoOrTimeoutLeavesAllOriginalStateAndTheWorldExecutorAvailable(boolean timeout) throws Exception {
        var ledger=create();var repo=boot(ledger);var previous=interrupted(repo);
        try(var scene=new RetryTestScene()) {
            scene.clock.set(previous.snapshot().retryAt().orElseThrow());
            scene.checks.register(ContentId.parse("test:deny"),request->timeout?new CompletableFuture<>():CompletableFuture.completedFuture(false));scene.checks.freeze();
            UUID id=op();var future=new SessionResumeCoordinator(repo,scene.admission,scene.clock).retry(op(),SESSION,id,ACTOR,scene::retryFrame,scene.world,Duration.ofMillis(30));
            assertEquals("retry-test-world",CompletableFuture.supplyAsync(()->Thread.currentThread().getName(),scene.world).get(1,TimeUnit.SECONDS));
            failed(future);assertEquals(previous,await(repo.currentSession(CANDIDATE)).orElseThrow());assertTrue(await(repo.loadSession(id)).isEmpty());
            assertTrue(await(ledger.read(ResumeLeases.key(SESSION))).isEmpty());
        } finally {await(ledger.closeAsync());}
    }
    @Test void independentProcessesSurviveCrashesBeforeAndAfterRetryActivationWithoutReroll() throws Exception {
        int[] exits={80,81,82,0};int index=0;
        for(String phase:List.of("write","pending","activate","verify")) {
            var output=directory.resolve(phase+".log");var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),
                    "--enable-native-access=ALL-UNNAMED","-cp",System.getProperty("genesis.testRuntimeClasspath"),TamingRetryCrashWorker.class.getName(),directory.toString(),phase)
                    .redirectErrorStream(true).redirectOutput(output.toFile()).start();
            int expected=exits[index++];
            try {assertTrue(process.waitFor(25,TimeUnit.SECONDS));assertEquals(expected,process.exitValue(),()->{try{return Files.readString(output);}catch(Exception e){return e.toString();}});}
            finally {if(process.isAlive())process.destroyForcibly();}
        }
    }
    @Test void unsupportedExtensionsSurviveButBlockRetryInsteadOfBeingDiscarded() throws Exception {
        var ledger=create();var repo=boot(ledger);var original=interrupted(repo).snapshot();
        var extension=new dev.ifelse.zirion.genesis.core.genetics.RulesetVersion(ContentId.parse("foreign:session"),7);
        var bytes=new dev.ifelse.zirion.genesis.core.code.ImmutableBytes(new byte[]{0,-1,42,0});
        var extended=new TamingSessionSnapshot(original.sessionId(),original.candidateId(),original.actorId(),original.state(),original.updatedAt(),original.retryAt(),original.retainedTrust(),Map.of(extension,bytes));
        var key=new dev.ifelse.zirion.genesis.core.persistence.StateLedger.Key(ContentId.parse("genesis:taming_session"),SESSION);
        var row=await(ledger.read(key)).orElseThrow();var payload=TamingSnapshots.session(extended,candidate());
        await(ledger.commit(new dev.ifelse.zirion.genesis.core.persistence.StateLedger.Commit(
                new dev.ifelse.zirion.genesis.core.persistence.StateLedger.OperationKey(op(),ACTOR,ContentId.parse("test:future_extension"),payload),
                List.of(new dev.ifelse.zirion.genesis.core.persistence.StateLedger.Change(key,Optional.of(row.version()),0,row.format(),payload,Optional.empty())),List.of(),payload)));
        try(var scene=new RetryTestScene()) {
            scene.checks.freeze();scene.clock.set(original.retryAt().orElseThrow());var before=await(repo.currentSession(CANDIDATE)).orElseThrow();
            failed(scene.retry(repo,op(),SESSION,op(),ACTOR));assertEquals(before,await(repo.currentSession(CANDIDATE)).orElseThrow());
            assertEquals(bytes,before.snapshot().extensions().get(extension));assertTrue(await(ledger.read(ResumeLeases.key(SESSION))).isEmpty());
        } finally {await(ledger.closeAsync());}
    }
}
