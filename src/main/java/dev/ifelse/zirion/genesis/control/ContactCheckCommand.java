package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.*;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import java.time.Duration;
import java.util.UUID;

/** Opt-in explicit read-only Player preflight. No candidate, contact, items, ownership or role mutation. */
final class ContactCheckCommand extends AbstractPlayerCommand {
    private final NpcControlRuntime control;
    private final HytaleLogger logger;
    ContactCheckCommand(NpcControlRuntime control,HytaleLogger logger) {
        super("genesiscontactcheck","server.genesis.contactCheck.description");this.control=control;this.logger=logger;
        requirePermission("genesis.prototype.compatibility");
    }
    @Override protected void execute(CommandContext context,Store<EntityStore> store,Ref<EntityStore> player,PlayerRef actor,World world) {
        var target=TargetUtil.getTargetEntity(player,8.0f,store);
        if(target==null || !target.isValid() || store.getComponent(target,com.hypixel.hytale.server.npc.components.NPCComponent.getComponentType())==null) {
            context.sendMessage(Message.translation("server.genesis.compat.target"));return;
        }
        var id=store.getComponent(target,UUIDComponent.getComponentType());if(id==null)return;
        var npc=new NpcIdentity(NpcControlRuntime.PROVIDER,world.getWorldConfig().getUuid(),id.getUuid());
        var request=new Request(UUID.randomUUID(),actor.getUuid(),npc,Intent.ADOPT);
        var inspection=HytaleContactAuthorization.inspect(request,actor,world,store);
        var auth=control.authorization(request,actor,world,store);
        control.prepare(request,actor,world,store,Duration.ofSeconds(2)).whenComplete((result,failure)->{
            var origin=NpcControlRuntime.inspect(npc);
            var provenance=origin.map(value->value.provenance()).orElse(Origin.UNKNOWN);
            var ownership=origin.map(value->value.ownership().state()).orElse(OwnerState.UNKNOWN);
            var coverage=origin.map(value->value.controllerCoverage()).orElse(Gate.UNKNOWN);
            String outcome=failure!=null?"ERROR":result instanceof ContactAdmission.Passed?"PASS":"DENIED";
            logger.atInfo().log("Genesis contact preflight actor=%s permission=%s authorizationVersion=%s origin=%s ownership=%s coverage=%s admission=%s actorReasons=%s result=%s",
                    inspection.actor(),auth.permission(),auth.version().isPresent(),provenance,ownership,coverage,outcome,inspection.failures(),result);
            context.sendMessage(Message.translation("server.genesis.contactCheck.result").param("actor",inspection.actor().toString())
                    .param("permission",auth.permission().toString()).param("origin",provenance.toString()).param("admission",outcome));
        });
    }
}
