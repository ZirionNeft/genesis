package dev.ifelse.zirion.genesis.persistence.taming;

import com.hypixel.hytale.server.core.plugin.*;
import dev.ifelse.zirion.genesis.GenesisPlugin;
import dev.ifelse.zirion.genesis.control.*;
import dev.ifelse.zirion.genesis.core.control.*;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;

/** Isolated companion only: synthetic rights, no real Player, no ECS or food effects. */
public final class StorageResumeServerHarness extends JavaPlugin {
    private final ExecutorService world=Executors.newSingleThreadExecutor();
    public StorageResumeServerHarness(JavaPluginInit init){super(init);}
    @Override protected void start(){
        if(!Boolean.getBoolean("genesis.storageHarness")||!java.nio.file.Path.of("").toAbsolutePath().getFileName().toString().equals("genesis-lifecycle-077-lab"))throw new IllegalStateException("Isolated scope required");
        var storage=PluginManager.get().getPlugin(GenesisPlugin.class).storage();
        var source=ContentId.parse("test:resume_server");var authority=new NpcAuthority(Map.of(source,Set.of(NpcAuthority.Domain.values())));
        var publisher=authority.enroll(source);authority.freeze();publisher.publish(NPC,authority.read(NPC).version(),new NpcAuthority.Observation(Optional.of(Origin.VANILLA_WILD),
                Optional.of(new Ownership(OwnerState.UNOWNED,Optional.empty())),Optional.of(new NpcAuthority.Controller(ClaimState.UNCLAIMED,Optional.empty()))));
        var checks=new BeforeContactChecks(ForkJoinPool.commonPool());checks.freeze();var admission=new ContactAdmission(authority,checks);
        var subject=new StateVersion(UUID.randomUUID(),1);var auth=new StateVersion(UUID.randomUUID(),1);var config=new StateVersion(UUID.randomUUID(),1);var granted=new AtomicBoolean();
        java.util.function.Function<Request,ContactAdmission.Frame> collector=request->new ContactAdmission.Frame(authority.read(NPC),
                new ContactAdmission.Conditions(NPC,Optional.of(subject),Gate.PASS,Gate.PASS,Gate.PASS,Optional.of(RestorationFixtures.BINDING),
                        Optional.of(RestorationFixtures.ready(request,subject)),Gate.PASS,Gate.PASS,false),
                new Authorization(request,granted.get()?Optional.of(auth):Optional.empty(),granted.get()?Gate.PASS:Gate.UNKNOWN,Gate.UNKNOWN),Optional.of(config),Gate.PASS);
        storage.ready().thenCompose(id->storage.resume(admission,UUID.randomUUID(),SESSION,ACTOR,collector,world,Duration.ofSeconds(2)))
            .handle((unexpected,failure)->{if(failure==null)throw new AssertionError("Unknown rights admitted");granted.set(true);return true;})
            .thenCompose(ignored->storage.resume(admission,UUID.randomUUID(),SESSION,ACTOR,collector,world,Duration.ofSeconds(2)))
            .thenCompose(resumed->{
                var expected=turn(session(candidate()),dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId.OFFER_FOOD,1);
                if(!resumed.session().snapshot().equals(expected))throw new AssertionError("Saved seed/progress changed");
                return storage.resume(admission,UUID.randomUUID(),SESSION,ACTOR,collector,world,Duration.ofSeconds(2)).handle((duplicate,failure)->{
                    if(failure==null)throw new AssertionError("Parallel claim admitted");return resumed;
                });
            }).whenComplete((resumed,failure)->{
                if(failure!=null) {
                    getLogger().atSevere().withCause(failure).log("RESUME_SERVER_FAILED");
                } else {
                    getLogger().atInfo().log("RESUME_SERVER_PASS syntheticRights=true unknownDenied=true duplicateDenied=true seedAndProgressEqual=true phase=%s",System.getProperty("genesis.storageHarness.phase"));
                }
            }); // Leave ACTIVE: the next server must invalidate it and repeat admission.
    }
    @Override protected void shutdown(){world.shutdown();}
}
