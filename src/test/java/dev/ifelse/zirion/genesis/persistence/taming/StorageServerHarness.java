package dev.ifelse.zirion.genesis.persistence.taming;

import com.hypixel.hytale.server.core.plugin.*;
import dev.ifelse.zirion.genesis.GenesisPlugin;
import dev.ifelse.zirion.genesis.core.taming.TamingRules;
import javax.annotation.Nonnull;
import java.util.UUID;
import static dev.ifelse.zirion.genesis.persistence.taming.TamingStoreFixtures.*;

/** Test-only companion plugin, built locally for the isolated server. Never packaged into Genesis. */
public final class StorageServerHarness extends JavaPlugin {
    public StorageServerHarness(@Nonnull JavaPluginInit init){super(init);}
    @Override protected void start(){
        if(!Boolean.getBoolean("genesis.storageHarness") || !java.nio.file.Path.of("").toAbsolutePath().getFileName().toString().equals("genesis-lifecycle-077-lab"))throw new IllegalStateException("Isolated scope required");
        var plugin=PluginManager.get().getPlugin(GenesisPlugin.class);var storage=plugin.storage();String phase=System.getProperty("genesis.storageHarness.phase");
        storage.ready().thenCompose(id->storage.use(repo->{
            if(phase.equals("persistwrite"))return repo.observe(new UUID(90,1),ACTOR,NPC,WOLF,TamingStoreFixtures::candidate)
                    .thenCompose(candidate->repo.begin(new UUID(90,2),session(candidate.snapshot())))
                    .thenCompose(initial->repo.save(new UUID(90,3),ACTOR,initial.version(),turn(initial.snapshot(),TamingRules.ActionId.OFFER_FOOD,1)));
            return repo.observe(new UUID(90,1),ACTOR,NPC,WOLF,()->{throw new AssertionError("Reroll after server restart");})
                    .thenCompose(candidate->{
                        if(!candidate.snapshot().candidate().genome().equals(candidate().candidate().genome()) || candidate.snapshot().candidate().replay().request().seed()!=42)throw new AssertionError("Candidate changed");
                        return repo.currentSession(CANDIDATE).thenApply(found->found.orElseThrow());
                    });
        })).whenComplete((saved,failure)->{
            if(failure!=null){getLogger().atSevere().withCause(failure).log("STORAGE_HARNESS_FAILED phase=%s",phase);return;}
            var state=saved.snapshot().state();
            if(state.turns()!=1 || state.trust()!=44 || state.fear()!=9 || !state.context().contactSeed().equals("example-170") || !saved.requiresFreshAdmission()){
                getLogger().atSevere().log("STORAGE_HARNESS_FAILED state mismatch");return;
            }
            getLogger().atInfo().log("STORAGE_HARNESS_PASS phase=%s turns=%s trust=%s fear=%s revision=%s recoveryNeedsAdmission=%s",phase,state.turns(),state.trust(),state.fear(),saved.version().revision(),saved.requiresFreshAdmission());
        });
    }
}
