package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.ComponentType;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.SystemGroup;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.Order;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.tick.EntityTickingSystem;
import com.hypixel.hytale.protocol.ComponentUpdateType;
import com.hypixel.hytale.protocol.NameplateUpdate;
import com.hypixel.hytale.server.core.entity.nameplate.Nameplate;
import com.hypixel.hytale.server.core.entity.nameplate.NameplateSystems;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.entity.tracker.EntityTrackerSystems;
import com.hypixel.hytale.server.core.modules.entity.tracker.EntityTrackerSystems.EntityViewer;
import com.hypixel.hytale.server.core.modules.entity.tracker.EntityTrackerSystems.Visible;
import com.hypixel.hytale.server.core.modules.i18n.I18nModule;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;

import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;

/** Sends the pet name through native entity tracking without persisting an NPC Nameplate component. */
final class PetNameplates extends EntityTickingSystem<EntityStore> {
    private final ComponentType<EntityStore, GenesisNpcControl> controlType;
    private final NpcControlProjection projection;
    private final Query<EntityStore> query = Query.and(NPCComponent.getComponentType(), Visible.getComponentType());
    private final Map<Ref<EntityStore>, Map<Ref<EntityStore>, String>> shown = Collections.synchronizedMap(new WeakHashMap<>());

    PetNameplates(ComponentType<EntityStore, GenesisNpcControl> controlType, NpcControlProjection projection) {
        this.controlType = controlType;
        this.projection = projection;
    }

    @Override public Query<EntityStore> getQuery() { return query; }
    @Override public SystemGroup<EntityStore> getGroup() { return EntityTrackerSystems.QUEUE_UPDATE_GROUP; }
    @Override public Set<Dependency<EntityStore>> getDependencies() {
        return Set.of(new SystemDependency<>(Order.AFTER, NameplateSystems.EntityTrackerUpdate.class));
    }

    @Override public void tick(float dt, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                               CommandBuffer<EntityStore> buffer) {
        var target = chunk.getReferenceTo(index);
        var visible = chunk.getComponent(index, Visible.getComponentType());
        var nativePlate = chunk.getComponent(index, Nameplate.getComponentType());
        if (chunk.getComponent(index, controlType) == null || chunk.getComponent(index, DeathComponent.getComponentType()) != null) {
            var previous = shown.remove(target);
            if (previous != null) restore(target, visible, previous, nativePlate);
            return;
        }

        var names = shown.computeIfAbsent(target, ignored -> new WeakHashMap<>());
        names.keySet().retainAll(visible.visibleTo.keySet());
        var nickname = projection.petName(target);
        var role = chunk.getComponent(index, NPCComponent.getComponentType()).getRoleName();
        var species = nickname.isEmpty() ? PetPresentation.speciesNameKey(role) : null;
        visible.visibleTo.forEach((viewerRef, viewer) -> {
            if (!viewerRef.isValid() || viewerRef.getStore() != store) return;
            var player = store.getComponent(viewerRef, PlayerRef.getComponentType());
            if (player == null) return;
            var text = species == null ? nickname
                    : Objects.requireNonNullElse(I18nModule.get().getMessage(player.getLanguage(), species), "Companion");
            if (!text.equals(names.put(viewerRef, text)) || visible.newlyVisibleTo.containsKey(viewerRef)
                    || hasNativeUpdate(target, viewer, nativePlate != null)) {
                viewer.queueUpdate(target, new NameplateUpdate(text, null));
            }
        });
    }

    private static void restore(Ref<EntityStore> target, Visible visible, Map<Ref<EntityStore>, String> previous, Nameplate nativePlate) {
        var original = nativePlate == null ? null : new NameplateUpdate(nativePlate.getText(), nativePlate.getColor());
        visible.visibleTo.forEach((viewerRef, viewer) -> {
            if (!previous.containsKey(viewerRef)) return;
            if (original == null) {
                viewer.queueRemove(target, ComponentUpdateType.Nameplate);
            } else {
                viewer.queueUpdate(target, original);
            }
        });
    }

    private static boolean hasNativeUpdate(Ref<EntityStore> target, EntityViewer viewer, boolean hasNativePlate) {
        var queued = viewer.updates.get(target);
        if (queued == null) return false;
        var removed = queued.toRemovedArray();
        if (removed != null) {
            for (var type : removed) {
                if (type == ComponentUpdateType.Nameplate) return true;
            }
        }
        if (!hasNativePlate) return false;
        var updates = queued.toUpdatesArray();
        if (updates != null) {
            for (var update : updates) {
                if (update instanceof NameplateUpdate) return true;
            }
        }
        return false;
    }
}
