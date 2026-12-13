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
import com.hypixel.hytale.component.system.tick.EntityTickingSystem;
import com.hypixel.hytale.protocol.ComponentUpdate;
import com.hypixel.hytale.protocol.EntityUpdate;
import com.hypixel.hytale.protocol.EquipmentUpdate;
import com.hypixel.hytale.protocol.packets.entities.EntityUpdates;
import com.hypixel.hytale.server.core.asset.type.blocktype.config.BlockType;
import com.hypixel.hytale.server.core.inventory.InventoryComponent;
import com.hypixel.hytale.server.core.inventory.InventorySystems;
import com.hypixel.hytale.server.core.inventory.InventoryUtils;
import com.hypixel.hytale.server.core.modules.entity.player.PlayerSettings;
import com.hypixel.hytale.server.core.modules.entity.tracker.EntityTrackerSystems;
import com.hypixel.hytale.server.core.modules.entity.tracker.EntityTrackerSystems.EntityViewer;
import com.hypixel.hytale.server.core.modules.entity.tracker.EntityTrackerSystems.Visible;
import com.hypixel.hytale.server.core.modules.entity.tracker.NetworkId;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;

import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/** Project an empty right hand during the pet pose, leaving the hotbar and other equipment alone. */
final class PetHandAppearance extends EntityTickingSystem<EntityStore> {
    private final PetAnimations animations;
    private final Map<Ref<EntityStore>, EquipmentUpdate> hidden = Collections.synchronizedMap(new WeakHashMap<>());

    PetHandAppearance(PetAnimations animations) { this.animations = animations; }

    @Override public Query<EntityStore> getQuery() {
        return Query.and(PlayerRef.getComponentType(), NetworkId.getComponentType(), Visible.getComponentType());
    }

    @Override public SystemGroup<EntityStore> getGroup() { return EntityTrackerSystems.QUEUE_UPDATE_GROUP; }
    @Override public boolean isParallel(int archetypeIndex, int size) { return false; }
    @Override public Set<Dependency<EntityStore>> getDependencies() {
        return Set.of(new SystemDependency<>(Order.AFTER, InventorySystems.SyncEquipmentSystem.class));
    }

    @Override public void tick(float dt, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                               CommandBuffer<EntityStore> buffer) {
        var ref = chunk.getReferenceTo(index);
        boolean hide = animations.hidesHand(ref);
        var previous = hidden.get(ref);
        if (!hide && previous == null) return;
        var normal = InventoryUtils.createEquipmentUpdate(ref, store, chunk.getComponent(index, PlayerSettings.getComponentType()),
                chunk.getComponent(index, InventoryComponent.Armor.getComponentType()),
                chunk.getComponent(index, InventoryComponent.Utility.getComponentType()));
        boolean all = !hide || !normal.equals(previous);
        var update = normal;
        if (hide) {
            hidden.put(ref, normal);
            update = new EquipmentUpdate(normal.armorIds, BlockType.EMPTY_KEY, normal.leftHandItemId);
        } else {
            hidden.remove(ref);
        }
        var visibility = chunk.getComponent(index, Visible.getComponentType());
        for (var entry : visibility.visibleTo.entrySet()) {
            if (entry.getKey() == ref) continue;
            var viewer = entry.getValue();
            if (all || visibility.newlyVisibleTo.containsKey(entry.getKey()) || queuedEquipment(ref, viewer)) {
                viewer.queueUpdate(ref, update);
            }
        }
        if (all) {
            int networkId = chunk.getComponent(index, NetworkId.getComponentType()).getId();
            var actor = chunk.getComponent(index, PlayerRef.getComponentType());
            actor.getPacketHandler().writeNoCache(new EntityUpdates(null,
                    new EntityUpdate[]{new EntityUpdate(networkId, null, new ComponentUpdate[]{update})}));
        }
    }

    private static boolean queuedEquipment(Ref<EntityStore> ref, EntityViewer viewer) {
        var queued = viewer.updates.get(ref);
        if (queued == null) return false;
        var updates = queued.toUpdatesArray();
        if (updates == null) return false;
        for (var update : updates) {
            if (update instanceof EquipmentUpdate) return true;
        }
        return false;
    }
}
