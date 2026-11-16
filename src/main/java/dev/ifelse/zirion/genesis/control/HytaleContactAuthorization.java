package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.entity.entities.Player;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.Universe;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;

import java.util.Optional;

/** Real connected actor and native permission query. Native provider revision coverage is not yet qualified. */
public final class HytaleContactAuthorization {
    public static final String PERMISSION = "genesis.taming.contact";
    private HytaleContactAuthorization() {}
    public static Authorization collect(Request request, PlayerRef actor, World world, Store<EntityStore> store) {
        if (!store.isInThread()) throw new IllegalStateException("World thread required");
        Gate permission = Gate.BLOCKED;
        try {
            if (actor != null && request.actorId().equals(actor.getUuid()) && Universe.get().getPlayer(actor.getUuid()) == actor
                    && request.npc().worldId().equals(world.getWorldConfig().getUuid()) && request.npc().worldId().equals(actor.getWorldUuid())) {
                var ref = actor.getReference();
                if (ref != null && ref.isValid() && ref.getStore() == store && store.getComponent(ref, Player.getComponentType()) != null) {
                    var identity = store.getComponent(ref, UUIDComponent.getComponentType());
                    if (identity != null && request.actorId().equals(identity.getUuid())) permission = actor.hasPermission(PERMISSION) ? Gate.PASS : Gate.BLOCKED;
                }
            }
        } catch (RuntimeException failure) { permission = Gate.UNKNOWN; }
        // Module permission-change events do not version arbitrary provider replacement/mutation.
        // Do not turn a repeated true flag, UUID, read counter or inspection time into a trusted revision.
        return new Authorization(request, Optional.empty(), permission, Gate.UNKNOWN);
    }
}
