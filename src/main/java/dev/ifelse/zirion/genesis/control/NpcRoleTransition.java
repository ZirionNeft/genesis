package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.builtin.deployables.component.DeployableComponent;
import com.hypixel.hytale.codec.ExtraInfo;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Holder;
import com.hypixel.hytale.server.core.universe.world.storage.ChunkStore;
import com.hypixel.hytale.server.core.universe.world.chunk.WorldChunk;
import com.hypixel.hytale.server.core.universe.world.chunk.ChunkColumn;
import com.hypixel.hytale.server.core.universe.world.chunk.section.ChunkSection;
import com.hypixel.hytale.server.core.universe.world.chunk.section.EntitySection;
import com.hypixel.hytale.server.core.universe.world.events.ecs.ChunkSaveEvent;
import com.hypixel.hytale.server.core.universe.world.storage.provider.IndexedStorageChunkStorageProvider.IndexedStorageChunkSaver;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.component.AddReason;
import com.hypixel.hytale.component.RemoveReason;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.entity.Frozen;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.Damage;
import com.hypixel.hytale.server.core.util.BsonUtil;
import com.hypixel.hytale.server.core.modules.entity.damage.DeferredCorpseRemoval;
import com.hypixel.hytale.server.core.modules.entitystats.EntityStatMap;
import com.hypixel.hytale.server.core.modules.entitystats.asset.DefaultEntityStatTypes;
import com.hypixel.hytale.server.core.modules.interaction.InteractionModule;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.entities.NPCEntity;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.systems.RoleChangeSystem;
import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.StateVersion;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.persistence.taming.ControlRoleBinding;
import org.bson.BsonDocument;
import org.bson.BsonDouble;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Verifies the ordinary, no-appearance native role change. It never restores an old data snapshot. */
final class NpcRoleTransition {
    private static final class Checkpoint {
        final World world;
        final WorldChunk chunk;
        final Ref<EntityStore> ref;
        final Ref<ChunkStore> section;
        final StateVersion coverage;
        final BsonDocument snapshot;
        boolean ready;
        boolean submitted;
        private boolean released;

        Checkpoint(World world, WorldChunk chunk, Ref<EntityStore> ref, Ref<ChunkStore> section,
                   StateVersion coverage, BsonDocument snapshot) {
            this.world = world;
            this.chunk = chunk;
            this.ref = ref;
            this.section = section;
            this.coverage = coverage;
            this.snapshot = snapshot;
        }

        void release() {
            if (released) return;
            released = true;
            chunk.setSaving(false);
            world.unlockSaving();
        }
    }

    private record PendingDeath(Ref<EntityStore> ref, Damage damage) {}

    private static final class SavedDeath extends DeathComponent {
        SavedDeath(Damage damage) { super(damage); }
    }

    private record ColumnWrite(int x, int z, Holder<ChunkStore> holder) {}
    private static final class Footprint {
        final World world;
        final LinkedHashSet<Long> columns = new LinkedHashSet<>();
        boolean dead;
        boolean saving;

        Footprint(World world) { this.world = world; }
    }

    private enum Phase { REQUESTED, REF_REGISTERED, VERIFIED, FAILED }
    private static final class Transfer {
        final NPCComponent npc;
        final Ref<EntityStore> ref;
        final Role previous;
        final String target;
        final StateVersion external;
        Object request;
        BsonDocument baseline;
        Holder<EntityStore> detached;
        Ref<EntityStore> registeredRef;
        boolean recoveryAttempted;
        final Ref<ChunkStore> section;
        final int x, y, z;
        Phase phase = Phase.REQUESTED;

        Transfer(NPCComponent npc, Ref<EntityStore> ref, Role previous, String target, StateVersion external,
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
    private final Map<NpcIdentity, Checkpoint> checkpoints = new ConcurrentHashMap<>();
    private final Map<NpcIdentity, PendingDeath> pendingDeaths = new ConcurrentHashMap<>();
    private final NpcColumnJournal journal;
    private final Map<NpcIdentity, Footprint> footprints = new ConcurrentHashMap<>();
    private final NativeRoleQueue queue = NativeRoleQueue.supported();
    private final NpcControlRuntime authority;
    private final HytaleLogger logger;
    private volatile boolean closed;
    private volatile Map<String, NativeOwnedRole> ownedRoles = Map.of();

    NpcRoleTransition(NpcControlRuntime authority, HytaleLogger logger, NpcColumnJournal journal) {
        this.journal = journal;
        this.authority = authority;
        this.logger = logger;
    }

    void qualifyOwnedRoles() {
        var qualified = new HashMap<String, NativeOwnedRole>();
        for (var binding : NpcTamingCatalog.bundled().bindings()) {
            var role = NativeOwnedRole.qualifyOwnedRole(binding);
            if (role != null) qualified.put(binding.controlled(), role);
        }
        ownedRoles = Map.copyOf(qualified);
    }

    boolean ownsQualifiedRole(String name) {
        var role = ownedRoles.get(name);
        return role != null && role.current();
    }

    boolean reconcile(NpcIdentity id, ControlRoleBinding binding, Ref<EntityStore> ref,
                      NPCComponent npc, Store<EntityStore> store) {
        if (closed || queue == null || pendingDeaths.containsKey(id) || !ref.isValid() || store.getComponent(ref, NPCComponent.getComponentType()) != npc) return false;
        var footprint = footprints.get(id);
        if (footprint != null && footprint.dead) return false;
        var pending = transfers.get(id);
        if (pending != null) {
            if (pending.phase != Phase.VERIFIED) return false;
            transfers.remove(id, pending);
        }
        var current = npc.getRoleName();
        var target = binding.controlled();
        if (!ownsQualifiedRole(target)) return false;
        var requiredSource = binding.source();
        var role = npc.getRole();
        if (role == null || role.isRoleChangeRequested()) return false;
        if (target.equals(current)) return true;

        var coverage = authority.roleCoverage(id);
        var deployableType = DeployableComponent.getComponentType();
        if (deployableType == null || store.getComponent(ref, deployableType) != null
                || !NpcControlRuntime.nativeLinksClear(ref, store)) return false;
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

        var external = coverage.orElseThrow();
        var saved = checkpoint(id, ref, npc, store, section, external,
                () -> reconcile(id, binding, ref, npc, store));
        if (saved == null) return false;
        var transfer = new Transfer(npc, ref, role, target, external, section, x, y, z);
        transfers.put(id, transfer);
        try {
            var requests = queue.requests(store);
            RoleChangeSystem.requestRoleChange(ref, role, index, false, store);
            transfer.request = requests.getLast();
            saved.submitted = true;
        } catch (RuntimeException failure) {
            fail(transfer, "request rejected");
        }
        return false;
    }

    private Checkpoint checkpoint(NpcIdentity id, Ref<EntityStore> ref, NPCComponent npc, Store<EntityStore> store,
                                  Ref<ChunkStore> section, StateVersion coverage, Runnable resume) {
        var world = store.getExternalData().getWorld();
        if (!world.getWorldConfig().canSaveChunks()) return null;
        var chunks = world.getChunkStore();
        if (!(chunks.getSaver() instanceof IndexedStorageChunkSaver saver)) return null;
        var chunkStore = chunks.getStore();
        var entities = chunkStore.getComponent(section, EntitySection.getComponentType());
        var sectionData = chunkStore.getComponent(section, ChunkSection.getComponentType());
        if (entities == null || !entities.getEntityReferences().contains(ref) || sectionData == null) return null;
        var column = sectionData.getChunkColumnReference();
        if (column == null || !column.isValid()) return null;
        var chunk = chunkStore.getComponent(column, WorldChunk.getComponentType());
        var previous = checkpoints.get(id);
        if (previous != null) {
            return previous.ready && previous.ref == ref && previous.section == section && previous.chunk == chunk
                    && previous.coverage.equals(coverage) && previous.snapshot.equals(checkpointSnapshot(store, ref, npc))
                    ? previous : null;
        }
        if (chunk == null || chunk.isSaving() || world.isSavingLocked()) return null;

        var event = new ChunkSaveEvent(chunk);
        chunkStore.invoke(column, event);
        if (event.isCancelled() || !ref.isValid() || !column.isValid() || !section.isValid()
                || !entities.getEntityReferences().contains(ref) || world.isSavingLocked() || chunk.isSaving()) return null;
        var baseline = checkpointSnapshot(store, ref, npc);
        var savedColumn = chunkStore.copySerializableEntity(column);
        if (!preserveCheckpointStats(savedColumn, id.entityId(), store.getComponent(ref, EntityStatMap.getComponentType()))) {
            return null;
        }
        var footprint = footprints.computeIfAbsent(id, ignored -> new Footprint(world));
        var writes = new ArrayList<ColumnWrite>();
        writes.add(new ColumnWrite(chunk.getX(), chunk.getZ(), savedColumn));
        for (long index : footprint.columns) {
            if (index != chunk.getIndex() && !captureOtherColumn(id, footprint, index, writes, true)) return null;
        }
        footprint.columns.add(chunk.getIndex());
        // Keep autosave from replacing this checkpoint before the native UNLOAD.
        // The lock pauses saving, while the world continues to tick.
        var attempt = new Checkpoint(world, chunk, ref, section, coverage, baseline);
        world.lockSaving();
        chunk.setSaving(true);
        checkpoints.put(id, attempt);
        try {
            writeColumns(world, saver, writes, null).whenCompleteAsync((ignored, failure) -> {
                if (failure != null && writes.size() > 1) {
                    logger.atSevere().withCause(failure).log("Genesis NPC move redo retained; world saving paused");
                    return;
                }
                if (failure == null) {
                    footprint.columns.clear();
                    footprint.columns.add(chunk.getIndex());
                }
                finishCheckpoint(id, attempt, failure, resume);
            }, world);
        } catch (RuntimeException failure) {
            checkpoints.remove(id, attempt);
            attempt.release();
            throw failure;
        }
        return null;
    }

    /** Recheck a submitted request before Hytale drains its queue. */
    void beforeRoleChanges(Store<EntityStore> store) {
        if (closed || queue == null) return;
        var world = store.getExternalData().getWorld();
        checkpoints.forEach((id, attempt) -> {
            if (attempt.world != world || !attempt.ref.isValid()) return;
            var footprint = footprints.get(id);
            if (footprint == null) return;
            boolean lethal = dead(store, attempt.ref);
            if (lethal) footprint.dead = true;
            if (!attempt.submitted) return;
            var transfer = transfers.get(id);
            if (transfer == null || transfer.request == null) return;
            if (!lethal && !pendingDeaths.containsKey(id)
                    && world.getWorldConfig().canSaveChunks()
                    && attempt.section.isValid()
                    && store.getComponent(attempt.ref, NPCComponent.getComponentType()) == transfer.npc
                    && transfer.npc.getRole() == transfer.previous
                    && NpcControlRuntime.nativeLinksClear(attempt.ref, store)
                    && ownsQualifiedRole(transfer.target)
                    && authority.roleCoverage(id).filter(attempt.coverage::equals).isPresent()
                    && checkpointStillCurrent(store, attempt, transfer.npc)) return;
            if (queue.cancel(store, transfer.request, transfer.previous)) {
                transfers.remove(id, transfer);
                checkpoints.remove(id, attempt);
                attempt.release();
            }
        });
        pendingDeaths.forEach((id, pending) -> {
            var footprint = footprints.get(id);
            if (footprint != null && footprint.world == world && !checkpoints.containsKey(id))
                persistPendingDeath(id, footprint, pending, store);
        });
        footprints.forEach((id, footprint) -> {
            if (footprint.world == world && footprint.dead && !checkpoints.containsKey(id)
                    && !pendingDeaths.containsKey(id)) persistDeath(id, footprint);
        });
    }

    private boolean checkpointStillCurrent(Store<EntityStore> store, Checkpoint attempt, NPCComponent npc) {
        try {
            return attempt.snapshot.equals(checkpointSnapshot(store, attempt.ref, npc));
        } catch (RuntimeException failure) {
            logger.atWarning().atMostEvery(1, TimeUnit.MINUTES).withCause(failure)
                    .log("Genesis NPC checkpoint recheck failed");
            return false;
        }
    }

    private static boolean dead(Store<EntityStore> store, Ref<EntityStore> ref) {
        var stats = store.getComponent(ref, EntityStatMap.getComponentType());
        var health = stats == null ? null : stats.get(DefaultEntityStatTypes.getHealth());
        return store.getComponent(ref, DeathComponent.getComponentType()) != null || health != null && health.get() <= 0;
    }

    void deferLethal(NpcIdentity id, Ref<EntityStore> ref, EntityStatMap stats, Damage damage) {
        if (closed || damage.isCancelled() || !Float.isFinite(damage.getAmount())) return;
        var health = stats.get(DefaultEntityStatTypes.getHealth());
        if (health == null || health.get() <= health.getMin()
                || Math.round(damage.getAmount()) < health.get() - health.getMin() || !footprints.containsKey(id)) return;
        // Freeze the lethal decision, not the NPC. Apply it only after its restart image is durable.
        pendingDeaths.putIfAbsent(id, new PendingDeath(ref, damage));
        damage.setCancelled(true);
    }

    private void persistPendingDeath(NpcIdentity id, Footprint footprint, PendingDeath pending, Store<EntityStore> store) {
        var world = footprint.world;
        var ref = pending.ref();
        if (footprint.saving || world.isSavingLocked() || !world.getWorldConfig().canSaveChunks()
                || !(world.getChunkStore().getSaver() instanceof IndexedStorageChunkSaver saver)) return;
        if (!ref.isValid() || dead(store, ref)) {
            pendingDeaths.remove(id, pending);
            return;
        }
        var position = store.getComponent(ref, TransformComponent.getComponentType()).getPosition();
        var chunks = world.getChunkStore();
        var section = chunks.getChunkSectionReferenceAtBlock((int)Math.floor(position.x()),
                (int)Math.floor(position.y()), (int)Math.floor(position.z()));
        if (section == null || !section.isValid()) return;
        var sectionData = chunks.getStore().getComponent(section, ChunkSection.getComponentType());
        if (sectionData == null) return;
        var column = sectionData.getChunkColumnReference();
        if (column == null || !column.isValid()) return;
        var chunk = chunks.getStore().getComponent(column, WorldChunk.getComponentType());
        if (chunk == null) return;
        var writes = new ArrayList<ColumnWrite>();
        if (!captureOtherColumn(id, footprint, chunk.getIndex(), writes, false)) return;
        var savedNpc = findSavedNpc(writes.getFirst().holder(), id.entityId());
        var live = store.getComponent(ref, EntityStatMap.getComponentType());
        if (!preserveCheckpointStats(savedNpc, live)) return;
        var savedStats = savedNpc.getComponent(EntityStatMap.getComponentType());
        var healthIndex = DefaultEntityStatTypes.getHealth();
        savedStats.setStatValue(healthIndex, savedStats.get(healthIndex).getMin());
        var image = EntityStore.REGISTRY.serialize(savedNpc);
        image.getDocument("Components").put("Death", DeathComponent.CODEC.encode(new SavedDeath(pending.damage()), new ExtraInfo()));
        replaceSavedNpc(writes.getFirst().holder(), savedNpc, EntityStore.REGISTRY.deserialize(image));
        for (long index : footprint.columns) {
            if (index != chunk.getIndex() && !captureOtherColumn(id, footprint, index, writes, true)) return;
        }
        footprint.saving = true;
        world.lockSaving();
        writeColumns(world, saver, writes, () -> {
            footprint.dead = true;
            if (ref.isValid() && !dead(store, ref)) {
                var stats = store.getComponent(ref, EntityStatMap.getComponentType());
                stats.setStatValue(healthIndex, stats.get(healthIndex).getMin());
                DeathComponent.tryAddComponent(store, ref, pending.damage());
            }
        }).whenCompleteAsync((ignored, failure) -> {
            footprint.saving = false;
            if (failure == null) {
                footprint.columns.clear();
                pendingDeaths.remove(id, pending);
                world.unlockSaving();
            } else {
                logger.atSevere().withCause(failure).log("Genesis NPC death redo retained; world saving paused");
            }
        }, world);
    }

    private static void replaceSavedNpc(Holder<ChunkStore> column, Holder<EntityStore> old,
                                        Holder<EntityStore> replacement) {
        for (var section : savedSections(column)) {
            if (section == null) continue;
            var entities = section.getComponent(EntitySection.getComponentType());
            if (entities == null || !entities.getEntityHolders().contains(old)) continue;
            for (var entity : entities.takeEntityHolders()) {
                entities.loadEntityHolder(entity == old ? replacement : entity);
            }
            return;
        }
        throw new IllegalStateException("NPC death snapshot missing from its captured column");
    }

    private void persistDeath(NpcIdentity id, Footprint footprint) {
        var world = footprint.world;
        if (footprint.saving || footprint.columns.isEmpty() || world.isSavingLocked() || !world.getWorldConfig().canSaveChunks()
                || !(world.getChunkStore().getSaver() instanceof IndexedStorageChunkSaver saver)) return;
        var writes = new ArrayList<ColumnWrite>();
        for (long index : footprint.columns) {
            if (!captureOtherColumn(id, footprint, index, writes, false)) return;
        }
        world.lockSaving();
        footprint.saving = true;
        writeColumns(world, saver, writes, null).whenCompleteAsync((ignored, failure) -> {
            footprint.saving = false;
            world.unlockSaving();
            if (failure == null) {
                footprint.columns.clear();
                logger.atInfo().log("Genesis NPC death persisted before role installation");
            } else {
                logger.atWarning().atMostEvery(1, TimeUnit.MINUTES).withCause(failure)
                        .log("Genesis NPC death checkpoint failed");
            }
        }, world);
    }

    private boolean captureOtherColumn(NpcIdentity id, Footprint footprint, long index,
                                       List<ColumnWrite> writes, boolean removeTarget) {
        var world = footprint.world;
        var chunks = world.getChunkStore();
        var column = chunks.getChunkReference(index);
        if (column == null || !column.isValid()) return false;
        var store = chunks.getStore();
        var chunk = store.getComponent(column, WorldChunk.getComponentType());
        if (chunk == null || chunk.isSaving()) return false;
        var event = new ChunkSaveEvent(chunk);
        store.invoke(column, event);
        if (event.isCancelled() || !column.isValid() || world.isSavingLocked() || chunk.isSaving()) return false;
        var holder = store.copySerializableEntity(column);
        if (removeTarget) removeSavedNpc(holder, id.entityId());
        writes.add(new ColumnWrite(chunk.getX(), chunk.getZ(), holder));
        return true;
    }

    private static void removeSavedNpc(Holder<ChunkStore> column, UUID target) {
        for (var section : savedSections(column)) {
            if (section == null) continue;
            var entities = section.getComponent(EntitySection.getComponentType());
            if (entities == null) continue;
            var saved = entities.takeEntityHolders();
            if (saved == null) continue;
            for (var entity : saved) {
                var uuid = entity.getComponent(UUIDComponent.getComponentType());
                if (uuid == null || !uuid.getUuid().equals(target)) entities.loadEntityHolder(entity);
            }
        }
    }

    private CompletableFuture<Void> writeColumns(World world, IndexedStorageChunkSaver saver,
                                                  List<ColumnWrite> writes, Runnable committed) {
        if (writes.size() == 1 && committed == null) return saveColumns(saver, writes);
        var worldId = world.getWorldConfig().getUuid();
        var path = world.getSavePath();
        return CompletableFuture.supplyAsync(() -> {
            try {
                var columns = writes.stream().map(write -> new NpcColumnJournal.Column(write.x(), write.z(),
                        BsonUtil.writeToBytes(ChunkStore.REGISTRY.serialize(write.holder())))).toList();
                return journal.prepare(worldId, path, columns);
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }).thenCompose(entry -> {
            var ready = committed == null ? CompletableFuture.<Void>completedFuture(null)
                    : CompletableFuture.runAsync(committed, world);
            return ready.thenCompose(ignored -> saveColumns(saver, writes)).thenRunAsync(() -> {
                try {
                    journal.complete(entry);
                } catch (IOException failure) {
                    throw new CompletionException(failure);
                }
            });
        });
    }

    private static CompletableFuture<Void> saveColumns(IndexedStorageChunkSaver saver, List<ColumnWrite> writes) {
        var saved = CompletableFuture.<Void>completedFuture(null);
        for (var write : writes) {
            saved = saved.thenComposeAsync(ignored -> saver.saveHolder(write.x(), write.z(), write.holder()));
        }
        return saved.thenRunAsync(() -> {
            try {
                saver.flush();
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        });
    }

    private void finishCheckpoint(NpcIdentity id, Checkpoint attempt, Throwable failure, Runnable resume) {
        try {
            attempt.ready = true;
            if (failure != null) {
                logger.atWarning().atMostEvery(1, TimeUnit.MINUTES)
                        .log("Genesis NPC checkpoint write failed: %s", failure.getClass().getSimpleName());
            } else if (checkpoints.get(id) == attempt && attempt.ref.isValid()) {
                if (dead(attempt.ref.getStore(), attempt.ref)) {
                    footprints.get(id).dead = true;
                } else {
                    resume.run();
                }
            }
        } finally {
            if (!attempt.submitted) {
                checkpoints.remove(id, attempt);
                attempt.release();
            }
        }
    }

    private static boolean preserveCheckpointStats(Holder<ChunkStore> column, UUID target, EntityStatMap live) {
        return preserveCheckpointStats(findSavedNpc(column, target), live);
    }

    @SuppressWarnings("deprecation") // IndexedStorage 0.8.0 stores detached sections in the legacy column.
    private static Holder<ChunkStore>[] savedSections(Holder<ChunkStore> column) {
        return column.getComponent(ChunkColumn.getComponentType()).getSectionHolders();
    }

    private static Holder<EntityStore> findSavedNpc(Holder<ChunkStore> column, UUID target) {
        Holder<EntityStore> match = null;
        for (var section : savedSections(column)) {
            if (section == null) continue;
            var entities = section.getComponent(EntitySection.getComponentType());
            if (entities == null) continue;
            for (var entity : entities.getEntityHolders()) {
                var uuid = entity.getComponent(UUIDComponent.getComponentType());
                if (uuid == null || !uuid.getUuid().equals(target)) continue;
                if (match != null) return null;
                match = entity;
            }
        }
        return match;
    }

    private static boolean preserveCheckpointStats(Holder<EntityStore> match, EntityStatMap live) {
        if (match == null || live == null) return false;
        var copy = match.getComponent(EntityStatMap.getComponentType());
        if (copy == null || copy == live || copy.size() != live.size()) return false;
        // Native clone sets values before restoring modifiers, which can clamp current HP.
        // Restore the values on the detached copy after its modifiers have been installed.
        for (int index = 0; index < live.size(); index++) {
            var value = live.get(index);
            if (value != null && copy.get(index) != null && copy.get(index).get() != value.get()) {
                copy.setStatValue(index, value.get());
            }
        }
        return EntityStatMap.CODEC.encode(live, new ExtraInfo()).equals(EntityStatMap.CODEC.encode(copy, new ExtraInfo()));
    }

    void removed(NpcIdentity id, Ref<EntityStore> ref, RemoveReason reason, Store<EntityStore> store) {
        var footprint = footprints.get(id);
        if (footprint != null && dead(store, ref)) footprint.dead = true;
        var checkpoint = checkpoints.get(id);
        if (checkpoint != null && checkpoint.ref == ref && checkpoints.remove(id, checkpoint) && checkpoint.ready) {
            checkpoint.release();
        }
        var pending = transfers.get(id);
        if (pending == null || pending.phase != Phase.REQUESTED || pending.ref != ref) return;
        try {
            if (reason != RemoveReason.UNLOAD || pending.baseline != null
                    || store.getComponent(ref, NPCComponent.getComponentType()) != pending.npc) {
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
                || holder.getComponent(NPCComponent.getComponentType()) != pending.npc
                || !pending.target.equals(pending.npc.getRoleName())) return;
        pending.detached = holder;
    }

    /** One recovery attempt with the exact Holder returned to native add. Never reconstruct missing disk entities. */
    @SuppressWarnings("removal") // OnNPCAdded attaches the legacy shell before the holder callback.
    void recover(NpcIdentity id, Store<EntityStore> store) {
        var pending = transfers.get(id);
        if (pending == null || pending.phase != Phase.REQUESTED || pending.recoveryAttempted
                || pending.detached == null || !store.isInThread()) return;
        var world = store.getExternalData().getWorld();
        var shell = pending.detached.getComponent(NPCEntity.getComponentType());
        var legacyRef = shell == null ? null : shell.getReference();
        var npcWorld = shell == null ? null : shell.getWorld();
        if (world.getEntityStore().getRefFromUUID(id.entityId()) != null || pending.ref.isValid()
                || (legacyRef != null && legacyRef.isValid()) || (npcWorld != null && npcWorld != world)
                || !pending.section.isValid()
                || world.getChunkStore().getChunkSectionReferenceAtBlock(pending.x, pending.y, pending.z) != pending.section
                || !authority.roleCoverage(id).filter(pending.external::equals).isPresent()) return;

        pending.recoveryAttempted = true;
        try {
            if (npcWorld != null) shell.unloadFromWorld();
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

    void refRegistered(NpcIdentity id, Ref<EntityStore> ref) {
        var pending = transfers.get(id);
        if (pending == null || pending.phase != Phase.REQUESTED) return;
        // A Ref callback can leave an indexed NPC even when native add aborts.
        // Once it has been registered, the detached Holder is no longer safe to retry.
        pending.detached = null;
        pending.registeredRef = ref;
        pending.phase = Phase.REF_REGISTERED;
    }

    void added(NpcIdentity id, Ref<EntityStore> ref, AddReason reason, NPCComponent npc, Store<EntityStore> store) {
        var pending = transfers.get(id);
        if (pending == null || pending.phase != Phase.REF_REGISTERED) return;
        try {
            if (reason != AddReason.LOAD || pending.registeredRef != ref || pending.baseline == null
                    || pending.npc != npc || pending.ref == ref
                    || pending.ref.isValid() || pending.previous == npc.getRole() || npc.getRole() == null
                    || !pending.target.equals(npc.getRoleName())
                    || !pending.baseline.equals(snapshot(store, ref, npc))
                    || !authority.roleCoverage(id).filter(pending.external::equals).isPresent()) {
                fail(pending, "reattach evidence differs");
                return;
            }
            pending.phase = Phase.VERIFIED;
            footprints.remove(id);
            logger.atInfo().log("Genesis NPC role transition verified: role=%s sameNpc=true preserved=true", pending.target);
        } catch (RuntimeException failure) {
            fail(pending, "reattach snapshot unavailable");
        }
    }

    private void fail(Transfer transfer, String cause) {
        transfer.phase = Phase.FAILED;
        logger.atWarning().log("Genesis NPC role transition unconfirmed: role=%s reason=%s", transfer.target, cause);
    }

    private static BsonDocument checkpointSnapshot(Store<EntityStore> store, Ref<EntityStore> ref, NPCComponent npc) {
        var snapshot = snapshot(store, ref, npc);
        NativeHitInterrupt.ignoreEligibility(snapshot);
        return snapshot;
    }

    static BsonDocument snapshot(Store<EntityStore> store, Ref<EntityStore> ref, NPCComponent npc) {
        var data = EntityStore.REGISTRY.serialize(store.copyEntity(ref));
        var components = data.getDocument("Components");
        var stats = store.getComponent(ref, EntityStatMap.getComponentType());
        if (stats != null) components.put("EntityStats", EntityStatMap.CODEC.encode(stats, new ExtraInfo()));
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

    void clear() {
        closed = true;
        checkpoints.forEach((id, checkpoint) -> checkpoint.world.execute(() -> {
            if (checkpoints.remove(id, checkpoint) && checkpoint.ready) checkpoint.release();
        }));
        transfers.clear();
        footprints.clear();
        pendingDeaths.clear();
    }
}
