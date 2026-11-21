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

/** Real connected actor and supported complete native permission decision; unknown backends remain closed. */
public final class HytaleContactAuthorization {
    public static final String PERMISSION = "genesis.taming.contact";
    private HytaleContactAuthorization() {}
    public enum Failure { NO_ACTOR, ACTOR_MISMATCH, NOT_CONNECTED, WORLD_MISMATCH, REF_MISMATCH, PLAYER_MISMATCH, CONNECTION_MISMATCH, COLLECTOR_ERROR }
    public record Inspection(Gate actor, Gate permission, java.util.Set<Failure> failures) {
        public Inspection { failures=java.util.Set.copyOf(failures); }
    }
    public static Authorization collect(Request request, PlayerRef actor, World world, Store<EntityStore> store) {
        return collect(request,actor,world,store,null);
    }
    static Authorization collect(Request request,PlayerRef actor,World world,Store<EntityStore> store,NativePermissionVersions versions) {
        var identity=inspectIdentity(request,actor,world,store);
        if(identity.actor()!=Gate.PASS)return new Authorization(request,Optional.empty(),identity.permission(),Gate.UNKNOWN);
        if(versions==null)return new Authorization(request,Optional.empty(),NativePermissionVersions.inspect(request.actorId()),Gate.UNKNOWN);
        var handler = actor.getPacketHandler();
        var ref = actor.getReference();
        var decision = versions.collect(request.actorId(), actor, handler, world, store, ref);
        if (handler != actor.getPacketHandler() || ref != actor.getReference()
                || inspectIdentity(request, actor, world, store).actor() != Gate.PASS) {
            return new Authorization(request, Optional.empty(), Gate.UNKNOWN, Gate.UNKNOWN);
        }
        return new Authorization(request,decision.version(),decision.permission(),Gate.UNKNOWN);
    }
    public static Inspection inspect(Request request, PlayerRef actor, World world, Store<EntityStore> store) {
        var identity=inspectIdentity(request,actor,world,store);
        return identity.actor()!=Gate.PASS?identity:new Inspection(Gate.PASS,NativePermissionVersions.inspect(request.actorId()),identity.failures());
    }
    static Inspection inspectIdentity(Request request,PlayerRef actor,World world,Store<EntityStore> store) {
        if (!store.isInThread()) throw new IllegalStateException("World thread required");
        try {
            if(actor==null)return denied(Failure.NO_ACTOR);
            if(!request.actorId().equals(actor.getUuid()))return denied(Failure.ACTOR_MISMATCH);
            if(Universe.get()==null || Universe.get().getPlayer(actor.getUuid())!=actor)return denied(Failure.NOT_CONNECTED);
            if(!request.npc().worldId().equals(world.getWorldConfig().getUuid()) || !request.npc().worldId().equals(actor.getWorldUuid())
                    || world.getEntityStore().getStore()!=store)return denied(Failure.WORLD_MISMATCH);
            var ref=actor.getReference();
            if(ref==null || !ref.isValid() || ref.getStore()!=store || !ref.equals(world.getEntityStore().getRefFromUUID(actor.getUuid())))return denied(Failure.REF_MISMATCH);
            var player=store.getComponent(ref,Player.getComponentType());var identity=store.getComponent(ref,UUIDComponent.getComponentType());
            if(player==null || store.getComponent(ref,PlayerRef.getComponentType())!=actor || identity==null || !request.actorId().equals(identity.getUuid()))return denied(Failure.PLAYER_MISMATCH);
            var handler=actor.getPacketHandler();
            if(!(handler instanceof com.hypixel.hytale.server.core.io.handlers.game.GamePacketHandler game) || game.getPlayerRef()!=actor
                    || handler.getChannel()==null || !handler.getChannel().isActive())return denied(Failure.CONNECTION_MISMATCH);
            return new Inspection(Gate.PASS,Gate.UNKNOWN,java.util.Set.of());
        } catch (RuntimeException failure) { return new Inspection(Gate.UNKNOWN,Gate.UNKNOWN,java.util.Set.of(Failure.COLLECTOR_ERROR)); }
    }
    private static Inspection denied(Failure failure) { return new Inspection(Gate.BLOCKED,Gate.BLOCKED,java.util.Set.of(failure)); }
}
