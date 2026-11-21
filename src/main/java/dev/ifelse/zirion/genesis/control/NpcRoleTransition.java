package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.builtin.deployables.component.DeployableComponent;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Holder;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.component.AddReason;
import com.hypixel.hytale.component.RemoveReason;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.entity.Frozen;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeferredCorpseRemoval;
import com.hypixel.hytale.server.core.modules.entitystats.EntityStatMap;
import com.hypixel.hytale.server.core.modules.entitystats.asset.DefaultEntityStatTypes;
import com.hypixel.hytale.server.core.modules.interaction.InteractionModule;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.entities.NPCEntity;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.systems.RoleChangeSystem;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.StateVersion;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.taming.ControlRoleBinding;
import org.bson.BsonDocument;
import org.bson.BsonDouble;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Verifies the ordinary, no-appearance native role change. It never restores an old data snapshot. */
final class NpcRoleTransition {
    private enum Phase { REQUESTED, VERIFIED, FAILED }
    private static final class Transfer {
        final NPCEntity npc;
        final Ref<EntityStore> ref;
        final Role previous;
        final String target;
        final StateVersion external;
        BsonDocument baseline;
        Holder<EntityStore> detached;
        boolean recoveryAttempted;
        final Ref<ChunkStore> section;
        final int x, y, z;
        Phase phase = Phase.REQUESTED;

        Transfer(NPCEntity npc, Ref<EntityStore> ref, Role previous, String target, StateVersion external,
                 Ref<ChunkStore> section, int x, int y, int z) {
            this.npc = npc;
            this.ref = ref;
            this.previous = previous;
            this.target = target;
            this.external = external;
            this.section = section;
            this.x = x;
            this.y = y;
            this.z = z;
        }
    }

    private final Map<NpcIdentity, Transfer> transfers = new ConcurrentHashMap<>();
    private final NpcControlRuntime authority;
    private final HytaleLogger logger;

    NpcRoleTransition(NpcControlRuntime authority, HytaleLogger logger) {
        this.authority = authority;
        this.logger = logger;
    }

    boolean reconcile(NpcIdentity id, ControlRoleBinding binding, Ref<EntityStore> ref,
                      NPCEntity npc, Store<EntityStore> store) {
        var pending = transfers.get(id);
        if (pending != null) {
            if (pending.phase != Phase.VERIFIED) return false;
            transfers.remove(id, pending);
        }
        var current = npc.getRoleName();
        var target = binding.controlled();
        var requiredSource = binding.source();
        var role = npc.getRole();
        if (role == null || role.isRoleChangeRequested()) return false;
        if (target.equals(current)) return true;

        var coverage = authority.roleCoverage(id);
        var deployableType = DeployableComponent.getComponentType();
        if (deployableType == null || store.getComponent(ref, deployableType) != null) return false;
        if (!requiredSource.equals(current) || coverage.isEmpty() || npc.isReserved() || npc.isDespawning()
                || npc.isPlayingDespawnAnim() || store.getComponent(ref, Frozen.getComponentType()) != null
                || store.getComponent(ref, DeathComponent.getComponentType()) != null
                || store.getComponent(ref, DeferredCorpseRemoval.getComponentType()) != null) return false;
        var stats = store.getComponent(ref, EntityStatMap.getComponentType());
        var hp = stats == null ? null : stats.get(DefaultEntityStatTypes.getHealth());
        var interactions = store.getComponent(ref, InteractionModule.get().getInteractionManagerComponent());
        if (hp == null || !Float.isFinite(hp.get()) || hp.get() <= 0 || interactions == null
                || !interactions.getChains().isEmpty() || !role.couldBreatheCached(ref, store)) return false;

        var nativePlugin = NPCPlugin.get();
        int index = nativePlugin.getIndex(target);
        if (index < 0 || !target.equals(nativePlugin.getName(index))) return false;

        var transform = store.getComponent(ref, TransformComponent.getComponentType());
        if (transform == null) return false;
        var position = transform.getPosition();
        int x = (int) Math.floor(position.x()), y = (int) Math.floor(position.y()), z = (int) Math.floor(position.z());
        var section = store.getExternalData().getWorld().getChunkStore().getChunkSectionReferenceAtBlock(x, y, z);
        if (section == null || !section.isValid()) return false;

        var transfer = new Transfer(npc, ref, role, target, coverage.orElseThrow(), section, x, y, z);
        transfers.put(id, transfer);
        try {
            RoleChangeSystem.requestRoleChange(ref, role, index, false, store);
        } catch (RuntimeException failure) {
            fail(transfer, "request rejected");
        }
        return false;
    }

    void removed(NpcIdentity id, Ref<EntityStore> ref, RemoveReason reason, Store<EntityStore> store) {
        var pending = transfers.get(id);
        if (pending == null || pending.phase != Phase.REQUESTED || pending.ref != ref) return;
        try {
            if (reason != RemoveReason.UNLOAD || pending.baseline != null
                    || store.getComponent(ref, NPCEntity.getComponentType()) != pending.npc) {
                fail(pending, "unexpected detach");
                return;
            }
            pending.baseline = snapshot(store, ref, pending.npc);
        } catch (RuntimeException failure) {
            fail(pending, "detach snapshot unavailable");
        }
    }

    void holderAdded(NpcIdentity id, Holder<EntityStore> holder, AddReason reason) {
        var pending = transfers.get(id);
        if (pending == null || pending.phase != Phase.REQUESTED || reason != AddReason.LOAD
                || pending.baseline == null || pending.ref.isValid()
                || holder.getComponent(NPCEntity.getComponentType()) != pending.npc
                || !pending.target.equals(pending.npc.getRoleName())) return;
        pending.detached = holder;
    }

    /** One recovery attempt with the exact Holder returned to native add. Never reconstruct missing disk entities. */
    void recover(NpcIdentity id, Store<EntityStore> store) {
        var pending = transfers.get(id);
        if (pending == null || pending.phase != Phase.REQUESTED || pending.recoveryAttempted
                || pending.detached == null || !store.isInThread()) return;
        var world = store.getExternalData().getWorld();
        var legacyRef = pending.npc.getReference();
        var npcWorld = pending.npc.getWorld();
        if (world.getEntityStore().getRefFromUUID(id.entityId()) != null || pending.ref.isValid()
                || (legacyRef != null && legacyRef.isValid()) || (npcWorld != null && npcWorld != world)
                || !pending.section.isValid()
                || world.getChunkStore().getChunkSectionReferenceAtBlock(pending.x, pending.y, pending.z) != pending.section
                || !authority.roleCoverage(id).filter(pending.external::equals).isPresent()) return;

        pending.recoveryAttempted = true;
        try {
            if (npcWorld != null) pending.npc.unloadFromWorld();
            pending.npc.setRole(null);
            var attached = store.addEntity(pending.detached, AddReason.LOAD);
            if (attached == null || !attached.isValid() || pending.phase != Phase.VERIFIED) {
                fail(pending, "registration recovery unconfirmed");
            } else {
                logger.atInfo().log("Genesis NPC registration recovered on the same Holder");
            }
        } catch (RuntimeException failure) {
            fail(pending, "registration recovery rejected");
        }
    }

    void added(NpcIdentity id, Ref<EntityStore> ref, AddReason reason, NPCEntity npc, Store<EntityStore> store) {
        var pending = transfers.get(id);
        if (pending == null || pending.phase != Phase.REQUESTED) return;
        try {
            if (reason != AddReason.LOAD || pending.baseline == null || pending.npc != npc || pending.ref == ref
                    || pending.ref.isValid() || pending.previous == npc.getRole() || npc.getRole() == null
                    || !pending.target.equals(npc.getRoleName())
                    || !pending.baseline.equals(snapshot(store, ref, npc))
                    || !authority.roleCoverage(id).filter(pending.external::equals).isPresent()) {
                fail(pending, "reattach evidence differs");
                return;
            }
            pending.detached = null;
            pending.phase = Phase.VERIFIED;
            logger.atInfo().log("Genesis NPC role transition verified: role=%s sameNpc=true preserved=true", pending.target);
        } catch (RuntimeException failure) {
            fail(pending, "reattach snapshot unavailable");
        }
    }

    private void fail(Transfer transfer, String cause) {
        transfer.phase = Phase.FAILED;
        logger.atWarning().log("Genesis NPC role transition unconfirmed: role=%s reason=%s", transfer.target, cause);
    }

    static BsonDocument snapshot(Store<EntityStore> store, Ref<EntityStore> ref, NPCEntity npc) {
        var data = EntityStore.REGISTRY.serialize(store.copyEntity(ref));
        var components = data.getDocument("Components");
        // Those fields represent native execution state. Keep all serialized durable and unknown data.
        components.remove("MarkedEntitySupport");
        var nativeNpc = components.getDocument("NPC");
        nativeNpc.remove("RoleName");
        nativeNpc.remove("PathManager");
        // The codec omits native leash under roles which do not currently use it.
        var leash = npc.getLeashPoint();
        nativeNpc.put("LeashPos", new BsonDocument("X", new BsonDouble(leash.x))
                .append("Y", new BsonDouble(leash.y)).append("Z", new BsonDouble(leash.z)));
        nativeNpc.put("LeashHdg", new BsonDouble(npc.getLeashHeading()));
        nativeNpc.put("LeashPtch", new BsonDouble(npc.getLeashPitch()));
        return data;
    }

    void clear() { transfers.clear(); }
}
