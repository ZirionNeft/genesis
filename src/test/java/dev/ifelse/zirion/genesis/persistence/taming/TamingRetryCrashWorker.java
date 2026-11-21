package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Gate;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.*;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;

/** Real process crashes over a disposable store. Positive authority and fear are explicitly synthetic. */
public final class TamingRetryCrashWorker {
    static final UUID NEXT=new UUID(91,1);
    public static void main(String[] args) throws Exception {
        String phase=args[1];var storage=StorageRuntime.start(Path.of(args[0]),BUNDLE.defaults().storage(),TIMEOUT);await(storage.ready());
        var previous=TamingRetryTest.interruptedSnapshot();var deadline=previous.retryAt().orElseThrow();
        if(phase.equals("write")) {
            await(storage.use(repo->CompletableFuture.supplyAsync(()->{try{return TamingRetryTest.interrupted(repo);}catch(Exception e){throw new CompletionException(e);}})));
            Runtime.getRuntime().halt(80);
        }
        if(phase.equals("pending")) {
            await(storage.use(repo->repo.loadSession(SESSION).thenCompose(found->repo.claimRetry(UUID.randomUUID(),ACTOR,found.orElseThrow(),NEXT,deadline))));
            Runtime.getRuntime().halt(81);
        }
        try(var scene=new RetryTestScene()) {
            scene.checks.freeze();scene.clock.set(deadline);
            if(phase.equals("activate")) {
                scene.permission=Gate.UNKNOWN;
                try {await(storage.retry(scene.admission,UUID.randomUUID(),SESSION,NEXT,ACTOR,scene::retryFrame,scene.world,Duration.ofSeconds(2),scene.clock));throw new AssertionError("Unknown rights admitted");}
                catch(ExecutionException denied) { }
                scene.permission=Gate.PASS;
                var active=await(storage.retry(scene.admission,UUID.randomUUID(),SESSION,NEXT,ACTOR,scene::retryFrame,scene.world,Duration.ofSeconds(2),scene.clock));
                if(!active.session().snapshot().equals(previous.retry(NEXT,deadline,9)))throw new AssertionError("Retry snapshot differs");
                Runtime.getRuntime().halt(82);
            }
            if(!phase.equals("verify"))throw new IllegalArgumentException("Unknown phase");
            var current=await(storage.use(repo->repo.currentSession(CANDIDATE))).orElseThrow();
            if(!current.snapshot().equals(previous.retry(NEXT,deadline,9)))throw new AssertionError("Active retry changed after crash");
            if(!await(storage.use(repo->repo.loadSession(SESSION))).orElseThrow().snapshot().equals(previous))throw new AssertionError("Previous attempt changed");
            var candidate=await(storage.use(repo->repo.loadCandidate(CANDIDATE))).orElseThrow().snapshot();
            if(!TamingSnapshots.candidate(candidate).equals(TamingSnapshots.candidate(candidate())))throw new AssertionError("Candidate rerolled");
            try {await(storage.retry(scene.admission,UUID.randomUUID(),SESSION,UUID.randomUUID(),ACTOR,scene::retryFrame,scene.world,Duration.ofSeconds(2),scene.clock));throw new AssertionError("Old attempt reused");}
            catch(ExecutionException denied) { }
            var active=await(storage.resume(scene.admission,UUID.randomUUID(),NEXT,ACTOR,scene::frame,scene.world,Duration.ofSeconds(2)));
            if(!active.session().snapshot().equals(current.snapshot()))throw new AssertionError("Resume reset retry progress");
            await(active.release());
        } finally {await(storage.closeAsync());}
    }
}
