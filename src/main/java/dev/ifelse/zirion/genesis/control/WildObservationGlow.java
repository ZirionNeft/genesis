package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.SystemGroup;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.Order;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.tick.DelayedEntitySystem;
import com.hypixel.hytale.protocol.ComponentUpdate;
import com.hypixel.hytale.protocol.EffectOp;
import com.hypixel.hytale.protocol.EntityEffectUpdate;
import com.hypixel.hytale.protocol.EntityEffectsUpdate;
import com.hypixel.hytale.protocol.EntityUpdate;
import com.hypixel.hytale.protocol.packets.entities.EntityUpdates;
import com.hypixel.hytale.server.core.asset.type.entityeffect.config.EntityEffect;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.entity.tracker.EntityTrackerSystems.EntityViewer;
import com.hypixel.hytale.server.core.modules.entity.tracker.EntityTrackerSystems.SendPackets;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

/** Projects the cosmetic effect to one viewer, after vanilla has sent that viewer's entity updates. */
final class WildObservationGlow extends DelayedEntitySystem<EntityStore> {
    private static final String EFFECT = "Genesis_Observation_Glow";
    private static final long REFRESH_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final Set<Dependency<EntityStore>> DEPENDENCIES = Set.of(new SystemDependency<>(Order.AFTER, SendPackets.class));

    private record Glow(int networkId, int effect, long refreshAt) {}

    private final WildObservationCommand observation;
    private final Query<EntityStore> query = Query.and(PlayerRef.getComponentType(), EntityViewer.getComponentType());
    private final Map<EntityViewer, Map<Ref<EntityStore>, Glow>> shown = Collections.synchronizedMap(new WeakHashMap<>());

    WildObservationGlow(WildObservationCommand observation) {
        super(.25f);
        this.observation = observation;
    }

    @Override public Query<EntityStore> getQuery() { return query; }
    @Override public SystemGroup<EntityStore> getGroup() { return EntityStore.SEND_PACKET_GROUP; }
    @Override public Set<Dependency<EntityStore>> getDependencies() { return DEPENDENCIES; }

    @Override public void tick(float dt, int index, ArchetypeChunk<EntityStore> chunk,
                               Store<EntityStore> store, CommandBuffer<EntityStore> buffer) {
        var actor = chunk.getComponent(index, PlayerRef.getComponentType());
        if (actor.getReference() != chunk.getReferenceTo(index)) return;
        var viewer = chunk.getComponent(index, EntityViewer.getComponentType());
        var previous = shown.remove(viewer);
        var effects = EntityEffect.getAssetMap();
        var effect = effects.getAsset(EFFECT);
        var updates = new ArrayList<EntityUpdate>();
        if (effect != null && chunk.getComponent(index, DeathComponent.getComponentType()) == null
                && actor.hasPermission(WildObservationCommand.PERMISSION, false)) {
            var marked = project(actor, viewer, store, effects.getIndex(EFFECT), effect.getDuration(), previous, updates);
            if (!marked.isEmpty()) shown.put(viewer, marked);
        }
        if (previous != null) {
            previous.forEach((target, glow) -> {
                if (viewer.sent.getInt(target) == glow.networkId()) {
                    updates.add(update(glow, EffectOp.Remove, 0));
                }
            });
        }
        if (!updates.isEmpty()) {
            actor.getPacketHandler().writeNoCache(new EntityUpdates(null, updates.toArray(EntityUpdate[]::new)));
        }
    }

    private Map<Ref<EntityStore>, Glow> project(PlayerRef actor, EntityViewer viewer, Store<EntityStore> store, int effect,
                                               float duration, Map<Ref<EntityStore>, Glow> previous, List<EntityUpdate> updates) {
        var marked = new IdentityHashMap<Ref<EntityStore>, Glow>();
        var world = store.getExternalData().getWorld().getWorldConfig().getUuid();
        long now = System.nanoTime();
        for (var entry : viewer.sent.reference2IntEntrySet()) {
            var target = entry.getKey();
            if (!target.isValid() || target.getStore() != store || !observation.showProgress(actor.getUuid(), world, target, store)) continue;
            int networkId = entry.getIntValue();
            var glow = previous == null ? null : previous.remove(target);
            if (glow != null && glow.networkId() == networkId && glow.effect() != effect) {
                updates.add(update(glow, EffectOp.Remove, 0));
            }
            if (glow == null || glow.networkId() != networkId || glow.effect() != effect || now - glow.refreshAt() >= 0) {
                glow = new Glow(networkId, effect, now + REFRESH_NANOS);
                updates.add(update(glow, EffectOp.Add, duration));
            }
            marked.put(target, glow);
        }
        return marked;
    }

    private static EntityUpdate update(Glow glow, EffectOp operation, float duration) {
        // A separate effect delta leaves the vanilla EntityEffects update queue untouched.
        var change = new EntityEffectUpdate(operation, glow.effect(), duration, false, false, null);
        return new EntityUpdate(glow.networkId(), null, new ComponentUpdate[]{new EntityEffectsUpdate(new EntityEffectUpdate[]{change})});
    }
}
