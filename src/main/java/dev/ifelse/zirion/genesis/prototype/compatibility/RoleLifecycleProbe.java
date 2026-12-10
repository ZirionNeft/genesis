package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.component.*;
import com.hypixel.hytale.component.dependency.*;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.RefSystem;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.systems.NPCSystems;

import javax.annotation.Nonnull;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Read-only lifecycle evidence for the explicitly configured diagnostic fixtures; no spawn, keepalive or authority claims. */
final class RoleLifecycleProbe extends RefSystem<EntityStore> {
    private final UUID worldId;
    private final Map<UUID, RoleProbeProfile> targets;
    private final HytaleLogger logger;

    RoleLifecycleProbe(UUID worldId, Map<RoleProbeProfile, UUID> targets, HytaleLogger logger) {
        this.worldId = worldId;
        var reverse = new java.util.HashMap<UUID, RoleProbeProfile>();
        targets.forEach((profile, id) -> reverse.put(id, profile));
        this.targets = Map.copyOf(reverse);
        this.logger = logger;
    }
    @Override public Query<EntityStore> getQuery() { return UUIDComponent.getComponentType(); }
    @Override public Set<Dependency<EntityStore>> getDependencies() {
        return Set.of(new SystemDependency<>(Order.AFTER, NPCSystems.AddedSystem.class));
    }
    @Override public void onEntityAdded(@Nonnull Ref<EntityStore> ref, @Nonnull AddReason reason,
                                        @Nonnull Store<EntityStore> store, @Nonnull CommandBuffer<EntityStore> buffer) {
        report(ref, store, "ADD", reason.name());
    }
    @Override public void onEntityRemove(@Nonnull Ref<EntityStore> ref, @Nonnull RemoveReason reason,
                                         @Nonnull Store<EntityStore> store, @Nonnull CommandBuffer<EntityStore> buffer) {
        report(ref, store, "REMOVE", reason.name());
    }
    private void report(Ref<EntityStore> ref, Store<EntityStore> store, String event, String reason) {
        if (!store.isInThread() || !worldId.equals(store.getExternalData().getWorld().getWorldConfig().getUuid())) return;
        var identity = store.getComponent(ref, UUIDComponent.getComponentType());
        var profile = identity == null ? null : targets.get(identity.getUuid());
        if (profile == null) return;
        var npc = store.getComponent(ref, NPCComponent.getComponentType());
        // Stack reads help distinguish native section unload from role-change UNLOAD without modifying the lifecycle.
        String path = StackWalker.getInstance().walk(frames -> frames.map(StackWalker.StackFrame::getClassName)
                .filter(name -> name.contains("SectionUnloadingSystem") || name.contains("ChunkUnloadingSystem")
                        || name.contains("EntitySection") || name.contains("RoleChangeSystem"))
                .distinct().limit(6).collect(java.util.stream.Collectors.joining(",")));
        logger.atInfo().log("Genesis fixture lifecycle: profile=%s world=%s entity=%s event=%s reason=%s role=%s ref=%s storeThread=%s thread=%s path=[%s]",
                profile.key(), worldId, identity.getUuid(), event, reason, npc == null ? "<missing>" : npc.getRoleName(), ref,
                store.isInThread(), Thread.currentThread().getName(), path);
    }
}
