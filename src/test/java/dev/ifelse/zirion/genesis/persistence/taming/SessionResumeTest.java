package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.control.*;
import dev.ifelse.zirion.genesis.core.control.*;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger;
import dev.ifelse.zirion.genesis.core.taming.*;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import dev.ifelse.zirion.genesis.persistence.sqlite.SqliteLedger;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;
import static org.junit.jupiter.api.Assertions.*;

/** Positive rights/restoration are explicit synthetic trusted facts, never native qualification. */
class SessionResumeTest {
    @TempDir Path directory;
    final ExecutorService world = Executors.newSingleThreadExecutor(r -> new Thread(r,"resume-test-world"));
    @AfterEach void stopWorld() { world.shutdownNow(); }
    static UUID op() { return UUID.randomUUID(); }
    static Throwable failed(CompletableFuture<?> future) {
        var error = assertThrows(ExecutionException.class, () -> future.get(20,TimeUnit.SECONDS)).getCause();
        while (error instanceof CompletionException && error.getCause()!=null) error=error.getCause();
        return error;
    }
    final class Scene {
        final NpcAuthority authority;
        final NpcAuthority.Publisher publisher;
        final BeforeContactChecks checks = new BeforeContactChecks(ForkJoinPool.commonPool());
        final ContactAdmission admission;
        final StateVersion subject = new StateVersion(op(),4), config = new StateVersion(op(),1);
        volatile StateVersion auth = new StateVersion(op(),2);
        volatile Gate permission = Gate.PASS;
        final AtomicInteger reads = new AtomicInteger();
        Scene() {
            var source=ContentId.parse("test:resume_authority");
            authority=new NpcAuthority(Map.of(source,Set.of(NpcAuthority.Domain.values())));
            publisher=authority.enroll(source); authority.freeze();
            publisher.publish(NPC,authority.read(NPC).version(),new NpcAuthority.Observation(Optional.of(Origin.VANILLA_WILD),
                    Optional.of(new Ownership(OwnerState.UNOWNED,Optional.empty())),Optional.of(new NpcAuthority.Controller(ClaimState.UNCLAIMED,Optional.empty()))));
            admission=new ContactAdmission(authority,checks);
        }
        ContactAdmission.Frame frame(Request request) {
            assertEquals("resume-test-world",Thread.currentThread().getName()); reads.incrementAndGet();
            return new ContactAdmission.Frame(authority.read(NPC),new ContactAdmission.Conditions(NPC,Optional.of(subject),Gate.PASS,Gate.PASS,
                    Gate.PASS,Optional.of(RestorationFixtures.BINDING),Optional.of(RestorationFixtures.ready(request,subject)),Gate.PASS,Gate.PASS,false),
                    new Authorization(request,Optional.ofNullable(auth),permission,Gate.UNKNOWN),Optional.of(config),Gate.PASS);
        }
        SessionResumeCoordinator coordinator(TamingRepository repo) { return new SessionResumeCoordinator(repo,admission); }
        CompletableFuture<SessionResumeCoordinator.Resumed> resume(TamingRepository repo) { return resume(repo,op(),ACTOR); }
        CompletableFuture<SessionResumeCoordinator.Resumed> resume(TamingRepository repo,UUID request,UUID actor) {
            return coordinator(repo).resume(request,SESSION,actor,this::frame,world,Duration.ofSeconds(2));
        }
    }
    SqliteLedger create() throws Exception { return await(SqliteLedger.create(directory.resolve("resume.db"),STORE,BUNDLE.defaults().storage().sqlite(),TIMEOUT)); }
    SqliteLedger reopen() throws Exception { return await(SqliteLedger.open(directory.resolve("resume.db"),STORE,BUNDLE.defaults().storage().sqlite(),TIMEOUT)); }
    TamingRepository boot(StateLedger ledger) throws Exception { return await(TamingRepository.openRuntime(ledger,ForkJoinPool.commonPool())); }
    TamingSessionSnapshot seed(TamingRepository repo) throws Exception {
        var candidate=await(repo.observe(op(),ACTOR,NPC,WOLF,TamingStoreFixtures::candidate));
        var initial=await(repo.begin(op(),session(candidate.snapshot())));
        var next=turn(initial.snapshot(),TamingRules.ActionId.OFFER_FOOD,1);
        return await(repo.save(op(),ACTOR,initial.version(),next)).snapshot();
    }
    @Test void restartRetainsAllProgressAndSeedThenAdvancesFromTheSavedCue() throws Exception {
        var ledger=create(); var old=boot(ledger); var expected=seed(old); var scene=new Scene(); scene.checks.freeze();
        var stale=await(scene.resume(old)); await(ledger.closeAsync());
        ledger=reopen(); var current=boot(ledger); var baseline=await(current.loadSession(SESSION)).orElseThrow();
        failed(current.save(op(),ACTOR,baseline.version(),turn(expected,TamingRules.ActionId.PLAY_INVITE,2)));
        var fresh=new Scene(); fresh.checks.freeze(); var resumed=await(fresh.resume(current));
        assertEquals(expected,resumed.session().snapshot());
        assertEquals(42,await(current.loadCandidate(CANDIDATE)).orElseThrow().snapshot().candidate().replay().request().seed());
        var next=turn(expected,TamingRules.ActionId.PLAY_INVITE,2);
        var saved=await(resumed.save(op(),next)); assertEquals(next,saved.session().snapshot());
        assertEquals(expected.state().context(),saved.session().snapshot().state().context());
        failed(stale.save(op(),next)); failed(resumed.save(op(),next));
        assertTrue(await(ledger.pending(20)).isEmpty()); await(ledger.closeAsync());
    }
    @ParameterizedTest @ValueSource(booleans={false,true}) void parallelResumesMintExactlyOneHandleEvenForDuplicateRequest(boolean duplicate) throws Exception {
        var ledger=create(); var repo=boot(ledger); var expected=seed(repo); var scene=new Scene();
        var entered=new CountDownLatch(2); var release=new CompletableFuture<Boolean>();
        var calls=new AtomicInteger();
        scene.checks.register(ContentId.parse("test:barrier"),request -> { if(calls.incrementAndGet()<=2){entered.countDown();return release;}return CompletableFuture.completedFuture(true); });
        scene.checks.freeze(); UUID request=op();
        var a=scene.resume(repo,request,ACTOR); var b=scene.resume(repo,duplicate?request:op(),ACTOR);
        assertTrue(entered.await(5,TimeUnit.SECONDS)); release.complete(true);
        var handles=new ArrayList<SessionResumeCoordinator.Resumed>();
        for(var future:List.of(a,b)) { try {handles.add(await(future));}catch(ExecutionException ignored){} }
        assertEquals(1,handles.size()); assertEquals(expected,handles.getFirst().session().snapshot());
        assertEquals(ResumeLeases.Phase.ACTIVE,ResumeLeases.data(await(ledger.read(ResumeLeases.key(SESSION))).orElseThrow()).phase());
        await(handles.getFirst().release()); await(ledger.closeAsync());
    }
    @Test void unknownPermissionVersionAndRevokedSourceDenyWithoutChangingStoredProgress() throws Exception {
        var ledger=create(); var repo=boot(ledger); var expected=seed(repo); var scene=new Scene(); scene.checks.freeze();
        scene.permission=Gate.UNKNOWN; assertInstanceOf(SessionResumeCoordinator.AdmissionDenied.class,failed(scene.resume(repo)));
        scene.permission=Gate.PASS; scene.auth=null; failed(scene.resume(repo));
        scene.auth=new StateVersion(op(),3); scene.publisher.revoke(); failed(scene.resume(repo));
        assertTrue(await(ledger.read(ResumeLeases.key(SESSION))).isEmpty());
        assertEquals(expected,await(repo.loadSession(SESSION)).orElseThrow().snapshot()); await(ledger.closeAsync());
    }
    @ParameterizedTest @ValueSource(ints={2,3}) void revocationAfterClaimOrActivationReleasesOnlyOwnLeaseWithoutReset(int beforeCall) throws Exception {
        var ledger=create(); var repo=boot(ledger); var expected=seed(repo); var scene=new Scene(); var calls=new AtomicInteger();
        scene.checks.register(ContentId.parse("test:revoke"),request->{ if(calls.incrementAndGet()==beforeCall)scene.permission=Gate.BLOCKED;
            return CompletableFuture.completedFuture(true); }); scene.checks.freeze();
        assertInstanceOf(SessionResumeCoordinator.AdmissionDenied.class,failed(scene.resume(repo)));
        assertEquals(expected,await(repo.loadSession(SESSION)).orElseThrow().snapshot());
        assertEquals(ResumeLeases.Phase.RELEASED,ResumeLeases.data(await(ledger.read(ResumeLeases.key(SESSION))).orElseThrow()).phase());
        scene.permission=Gate.PASS; var resumed=await(scene.resume(repo)); assertEquals(expected,resumed.session().snapshot());
        await(resumed.release()); await(ledger.closeAsync());
    }
    @Test void rightsAreRecheckedBeforeProgressAndOldReleaseCannotUnlockTheNewWinner() throws Exception {
        var ledger=create(); var repo=boot(ledger); var expected=seed(repo); var scene=new Scene(); scene.checks.freeze();
        UUID request=op(); var old=await(scene.resume(repo,request,ACTOR)); scene.permission=Gate.BLOCKED;
        failed(old.save(op(),turn(expected,TamingRules.ActionId.PLAY_INVITE,2)));
        assertEquals(expected,await(repo.loadSession(SESSION)).orElseThrow().snapshot());
        scene.permission=Gate.PASS; var winner=await(scene.resume(repo)); failed(old.release()); failed(scene.resume(repo,request,ACTOR));
        failed(scene.resume(repo)); var stored=await(repo.loadSession(SESSION)).orElseThrow();
        failed(repo.save(op(),ACTOR,stored.version(),turn(expected,TamingRules.ActionId.PLAY_INVITE,2)));
        await(winner.release()); await(ledger.closeAsync());
    }
    @Test void newRuntimeEpochFencesAnOldLiveCapabilityAndPreservesItsReplacement() throws Exception {
        var ledger=create(); var oldRepo=boot(ledger); var expected=seed(oldRepo); var scene=new Scene(); scene.checks.freeze();
        var old=await(scene.resume(oldRepo)); var newRepo=boot(ledger); // Simulated epoch rollover; production requires exclusive OS lock.
        var winner=await(scene.resume(newRepo)); failed(old.release()); failed(old.save(op(),turn(expected,TamingRules.ActionId.PLAY_INVITE,2)));
        failed(scene.resume(oldRepo)); failed(scene.resume(newRepo));
        assertEquals(expected,winner.session().snapshot()); await(winner.release()); await(ledger.closeAsync());
    }
    @Test void wrongActorTerminalAndUnmanagedRepositoriesCannotResume() throws Exception {
        var ledger=create(); var repo=boot(ledger); var expected=seed(repo); var scene=new Scene(); scene.checks.freeze();
        failed(scene.resume(repo,op(),op())); failed(scene.resume(new TamingRepository(ledger,Runnable::run)));
        assertEquals(0,scene.reads.get());
        var current=await(repo.loadSession(SESSION)).orElseThrow(); var resolver=new TamingResolver(expected.state().context());
        var terminal=expected.after(resolver.interrupt(expected.state()),CLOCK.plusSeconds(2));
        await(repo.save(op(),ACTOR,current.version(),terminal)); failed(scene.resume(repo));
        assertEquals(terminal,await(repo.loadSession(SESSION)).orElseThrow().snapshot()); await(ledger.closeAsync());
    }
    @Test void beforeTimeoutDoesNotClaimOrResetAndDoesNotBlockWorldThread() throws Exception {
        var ledger=create(); var repo=boot(ledger); var expected=seed(repo); var scene=new Scene();
        scene.checks.register(ContentId.parse("test:timeout"),request->new CompletableFuture<>());scene.checks.freeze();
        var resume=scene.coordinator(repo).resume(op(),SESSION,ACTOR,scene::frame,world,Duration.ofMillis(30));
        assertEquals("resume-test-world",CompletableFuture.supplyAsync(()->Thread.currentThread().getName(),world).get(2,TimeUnit.SECONDS));
        assertInstanceOf(SessionResumeCoordinator.AdmissionDenied.class,failed(resume));
        assertTrue(await(ledger.read(ResumeLeases.key(SESSION))).isEmpty());assertEquals(expected,await(repo.loadSession(SESSION)).orElseThrow().snapshot()); await(ledger.closeAsync());
    }
    @Test void actualStorageLifecycleRequiresFreshAdmissionAfterEveryReopen() throws Exception {
        var storage=StorageRuntime.start(directory,BUNDLE.defaults().storage(),TIMEOUT); await(storage.ready());
        var expected=await(storage.use(repo->CompletableFuture.supplyAsync(()->{try{return seed(repo);}catch(Exception e){throw new CompletionException(e);}})));
        await(storage.closeAsync()); storage=StorageRuntime.start(directory,BUNDLE.defaults().storage(),TIMEOUT);await(storage.ready());
        var scene=new Scene();scene.checks.freeze();
        var resumed=await(storage.resume(scene.admission,op(),SESSION,ACTOR,scene::frame,world,Duration.ofSeconds(2))); assertEquals(expected,resumed.session().snapshot());
        await(resumed.release()); await(storage.closeAsync()); failed(resumed.save(op(),turn(expected,TamingRules.ActionId.PLAY_INVITE,2)));
    }
    @Test void parallelProgressWritesAdvanceOnlyOnceAndTheLoserCannotReleaseTheWinner() throws Exception {
        var ledger=create(); var repo=boot(ledger); var expected=seed(repo); var scene=new Scene(); scene.checks.freeze();
        var resumed=await(scene.resume(repo)); var next=turn(expected,TamingRules.ActionId.PLAY_INVITE,2);
        var a=resumed.save(op(),next); var b=resumed.save(op(),next); var handles=new ArrayList<SessionResumeCoordinator.Resumed>();
        for(var future:List.of(a,b)) { try {handles.add(await(future));}catch(ExecutionException ignored){} }
        assertEquals(1,handles.size()); assertEquals(next,await(repo.loadSession(SESSION)).orElseThrow().snapshot());
        failed(scene.resume(repo)); await(handles.getFirst().release()); await(ledger.closeAsync());
    }
    @Test void pendingClaimFromAnInterruptedProcessCanBeReplacedOnlyInANewRuntime() throws Exception {
        var ledger=create(); var old=boot(ledger); var expected=seed(old); var baseline=await(old.loadSession(SESSION)).orElseThrow();
        await(old.claimResume(op(),ACTOR,baseline)); var scene=new Scene(); scene.checks.freeze(); failed(scene.resume(old));
        await(ledger.closeAsync()); ledger=reopen(); var current=boot(ledger); var resumed=await(scene.resume(current));
        assertEquals(expected,resumed.session().snapshot()); await(resumed.release()); await(ledger.closeAsync());
    }
    @Test void authorizationRevisionChangeDuringBeforeDeniesEvenIfPermissionStaysGranted() throws Exception {
        var ledger=create(); var repo=boot(ledger); var expected=seed(repo); var scene=new Scene();
        scene.checks.register(ContentId.parse("test:revision_change"),request->{scene.auth=new StateVersion(op(),4);return CompletableFuture.completedFuture(true);});scene.checks.freeze();
        assertInstanceOf(SessionResumeCoordinator.AdmissionDenied.class,failed(scene.resume(repo)));
        assertTrue(await(ledger.read(ResumeLeases.key(SESSION))).isEmpty());assertEquals(expected,await(repo.loadSession(SESSION)).orElseThrow().snapshot());await(ledger.closeAsync());
    }
    @Test void replayingBeginAfterRestartCannotBypassResumeWithAnOldReceipt() throws Exception {
        var ledger=create();var repo=boot(ledger);var candidate=await(repo.observe(op(),ACTOR,NPC,WOLF,TamingStoreFixtures::candidate));UUID begin=op();
        var original=await(repo.begin(begin,session(candidate.snapshot())));await(ledger.closeAsync());
        ledger=reopen();repo=boot(ledger);assertEquals(original,await(repo.begin(begin,session(candidate.snapshot()))));
        failed(repo.save(op(),ACTOR,original.version(),turn(original.snapshot(),TamingRules.ActionId.OFFER_FOOD,1)));
        assertEquals(original.snapshot(),await(repo.loadSession(SESSION)).orElseThrow().snapshot());await(ledger.closeAsync());
    }
    @Test void separateJvmRestartsRetainAnActiveLeaseButNeverTreatItAsAuthorization() throws Exception {
        for(String phase:List.of("write","continue","verify")) {
            var output=directory.resolve(phase+".log");
            var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"--enable-native-access=ALL-UNNAMED","-cp",
                    System.getProperty("genesis.testRuntimeClasspath"),ResumeRestartWorker.class.getName(),directory.toString(),phase)
                    .redirectErrorStream(true).redirectOutput(output.toFile()).start();
            try {
                assertTrue(process.waitFor(25,TimeUnit.SECONDS)); assertEquals(0,process.exitValue(),()->{try{return java.nio.file.Files.readString(output);}catch(Exception e){return e.toString();}});
                assertTrue(java.nio.file.Files.readString(output).contains("RESUME_RESTART_PASS "+phase));
            } finally {if(process.isAlive())process.destroyForcibly();}
        }
    }
}
