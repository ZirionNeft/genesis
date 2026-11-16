package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Gate;
import dev.ifelse.zirion.genesis.core.taming.TamingRules;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.*;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;
import static dev.ifelse.zirion.genesis.persistence.taming.SessionResumeTest.op;

/** Three independent JVMs use the actual plugin storage lifecycle, with explicitly synthetic admission. */
public final class ResumeRestartWorker {
    public static void main(String[] args) throws Exception {
        var fixture=new SessionResumeTest(); String phase=args[1];
        var storage=StorageRuntime.start(Path.of(args[0]),BUNDLE.defaults().storage(),TIMEOUT);
        try {
            await(storage.ready());
            var initial=session(candidate()); var one=turn(initial,TamingRules.ActionId.OFFER_FOOD,1);
            var two=turn(one,TamingRules.ActionId.PLAY_INVITE,2);
            if(phase.equals("write")) await(storage.use(repo->CompletableFuture.supplyAsync(()->{
                try{return fixture.seed(repo);}catch(Exception e){throw new CompletionException(e);}
            })));
            var scene=fixture.new Scene(); scene.checks.freeze();
            if(!phase.equals("write")) {
                scene.permission=Gate.UNKNOWN;
                try {await(storage.resume(scene.admission,op(),SESSION,ACTOR,scene::frame,fixture.world,Duration.ofSeconds(2)));throw new AssertionError("Persisted lease granted unknown rights");}
                catch(ExecutionException denied) { }
                scene.permission=Gate.PASS;
            }
            var resumed=await(storage.resume(scene.admission,op(),SESSION,ACTOR,scene::frame,fixture.world,Duration.ofSeconds(2)));
            if(!resumed.session().snapshot().equals(phase.equals("verify")?two:one))throw new AssertionError("Seed/context/progress changed");
            if(phase.equals("continue"))await(resumed.save(op(),two));
            var candidate=await(storage.use(repo->repo.loadCandidate(CANDIDATE))).orElseThrow().snapshot();
            if(!candidate.candidate().genome().equals(candidate().candidate().genome())||candidate.candidate().replay().request().seed()!=42)throw new AssertionError("Candidate changed");
            // Leave ACTIVE durable claim: the next process must fence it, never inherit its authorization.
            System.out.println("RESUME_RESTART_PASS "+phase);
        } finally {await(storage.closeAsync());fixture.stopWorld();}
    }
}
