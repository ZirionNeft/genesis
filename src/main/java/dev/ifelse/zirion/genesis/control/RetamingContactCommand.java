package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import com.hypixel.hytale.server.npc.entities.NPCEntity;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Intent;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.Request;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.time.Duration;
import java.util.UUID;

/** Explicit player entry point for the isolated contact check. */
final class RetamingContactCommand extends AbstractPlayerCommand {
    private final NpcControlRuntime control;
    private final HytaleLogger logger;
    private final boolean cancel;

    RetamingContactCommand(NpcControlRuntime control, HytaleLogger logger, boolean cancel) {
        super(cancel ? "genesisretamecancel" : "genesisretamecontact",
                cancel ? "server.genesis.retameContact.cancel" : "server.genesis.retameContact.start");
        this.control = control;
        this.logger = logger;
        this.cancel = cancel;
        requirePermission("genesis.prototype.compatibility");
    }

    @Override protected void execute(CommandContext context, Store<EntityStore> store, Ref<EntityStore> player, PlayerRef actor, World world) {
        if (cancel) {
            report(context, control.cancelFocus(actor, world) ? "RESET" : "NO_CONTACT");
            return;
        }
        double range = control.contactRange();
        var target = range > 0 ? TargetUtil.getTargetEntity(player, (float) range, store) : null;
        if (target == null || !target.isValid() || store.getComponent(target, NPCEntity.getComponentType()) == null) {
            context.sendMessage(Message.translation("server.genesis.compat.target"));
            return;
        }
        var id = store.getComponent(target, UUIDComponent.getComponentType());
        if (id == null) return;
        var npc = new NpcIdentity(NpcControlRuntime.PROVIDER, world.getWorldConfig().getUuid(), id.getUuid());
        var request = new Request(UUID.randomUUID(), actor.getUuid(), npc, Intent.ADOPT);
        control.focusReleasedWolf(request, actor, world, store, target, Duration.ofSeconds(2)).whenComplete((result, failure) -> {
            if (failure != null) logger.atWarning().withCause(failure).log("Genesis retaming contact admission failed");
            report(context, failure == null ? result : "ERROR");
        });
    }

    private void report(CommandContext context, String result) {
        logger.atInfo().log("Genesis retaming contact result=%s", result);
        context.sendMessage(Message.translation("server.genesis.retameContact.result").param("result", result));
    }
}
