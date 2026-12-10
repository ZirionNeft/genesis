package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.component.*;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.Order;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.HolderSystem;
import com.hypixel.hytale.component.system.RefSystem;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.asset.type.model.config.Model;
import com.hypixel.hytale.server.core.asset.type.model.config.ModelAsset;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractWorldCommand;
import com.hypixel.hytale.server.core.console.ConsoleSender;
import com.hypixel.hytale.server.core.entity.Frozen;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.universe.world.storage.GetChunkFlags;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.entities.NPCEntity;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.role.support.StateSupport;
import com.hypixel.hytale.server.npc.role.support.EntitySupport;
import com.hypixel.hytale.server.npc.statetransition.StateTransitionController;
import com.hypixel.hytale.server.npc.systems.NPCSystems;
import com.hypixel.hytale.server.npc.systems.RoleBuilderSystem;
import com.hypixel.hytale.server.npc.systems.RoleChangeSystem;
import org.joml.Vector3d;

import javax.annotation.Nonnull;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Destructive fault injection only on a newly spawned fixture in a separately marked laboratory server. */
public final class NpcRoleFailureLab {
    static final String DIRECTORY = "genesis-npc-failure-lab";
    static final String WORLD = "genesis_failure_lab";
    static final String SENTINEL = ".genesis-npc-failure-lab";

    private NpcRoleFailureLab() { }

    public static void install(JavaPlugin plugin, ComponentType<EntityStore, RoleProbeMarker> markerType) {
        if (!Boolean.getBoolean("genesis.compatibilityNpcFailureLab")) return;
        try {
            var directory = Path.of("").toRealPath();
            var sentinel = directory.resolve(SENTINEL);
            if (Files.size(sentinel) > 128) throw new IllegalArgumentException("Oversized lab sentinel");
            var world = validateWorld(directory, System.getProperty("genesis.compatibilityLabWorldId", ""), Files.readString(sentinel));
            var profile = RoleProbeProfile.fromSourceRole(System.getProperty("genesis.compatibilityLabSourceRole", "Fox"));
            var timerArtifact = NativeTimerCheckpoint.verifyArtifact();
            NativeTimerLayout.verifyAccess(timerArtifact);
            NativeTransitionGraph.verifyAccess(timerArtifact);
            NativeStateCore.verifyAccess(timerArtifact); NativeInstructionFlags.verifyAccess(timerArtifact);
            NativeActionQueues.verifyAccess(timerArtifact); NativeActionDelays.verifyAccess(timerArtifact); NativeMotionState.verifyAccess(timerArtifact); NativeRandomizedState.verifyAccess(timerArtifact);
            var state = new State(world, markerType, plugin.getLogger(), profile, timerArtifact);
            plugin.getEntityStoreRegistry().registerSystem(new HolderFault(state));
            plugin.getEntityStoreRegistry().registerSystem(new RefFault(state));
            plugin.getCommandRegistry().registerCommand(new LabCommand(state));
            plugin.getLogger().atWarning().log("Genesis isolated NPC failure laboratory enabled: world=%s", world);
        } catch (IOException | IllegalArgumentException failure) {
            plugin.getLogger().atWarning().log("Genesis NPC failure laboratory disabled: unsupported scope, profile or native artifact (%s)", failure.getClass().getSimpleName());
        }
    }

    static UUID validateWorld(Path directory, String configured, String sentinel) {
        var id = UUID.fromString(configured);
        if (directory.getFileName() == null || !DIRECTORY.equals(directory.getFileName().toString())
                || !id.toString().equals(configured) || !configured.equals(sentinel.strip())) {
            throw new IllegalArgumentException("Laboratory scope mismatch");
        }
        return id;
    }

    private enum Fault { NONE, HOLDER, REF }
    private static final class InjectedFailure extends RuntimeException {
        InjectedFailure(Fault fault) { super("Genesis isolated NPC failure probe: " + fault); }
    }

    private static final class State {
        final UUID worldId;
        final ComponentType<EntityStore, RoleProbeMarker> markerType;
        final HytaleLogger logger;
        final RoleProbeProfile profile;
        final NativeTimerCheckpoint.VerifiedArtifact timerArtifact;
        UUID entityId, operation;
        boolean spawnAttempted, finished;
        Fault fault = Fault.NONE;
        Ref<EntityStore> originalRef, observedRef, recoveryRef;
        Holder<EntityStore> detached;
        NPCComponent originalNpc;
        Role originalRole;
        RoleProbeSnapshot baseline;
        BoundTimerCheckpoint timerBaseline;
        NativeTransitionCheckpoint transitionBaseline;
        NativeAiCheckpoint aiBaseline;
        Map<ComponentType<EntityStore, ?>, Component<EntityStore>> runtime = Map.of();

        State(UUID worldId, ComponentType<EntityStore, RoleProbeMarker> markerType, HytaleLogger logger,
              RoleProbeProfile profile, NativeTimerCheckpoint.VerifiedArtifact timerArtifact) {
            this.worldId = worldId; this.markerType = markerType; this.logger = logger;
            this.profile = profile; this.timerArtifact = timerArtifact;
        }

        NativeTimerCheckpoint.Scope timerScope() { return new NativeTimerCheckpoint.Scope(worldId, entityId, operation, profile); }

        boolean inWorld(Store<EntityStore> store) {
            var world = store.getExternalData().getWorld();
            return store.isInThread() && worldId.equals(world.getWorldConfig().getUuid()) && WORLD.equals(world.getName());
        }

        boolean matches(UUIDComponent identity, RoleProbeMarker marker, NPCComponent npc, Frozen frozen) {
            return entityId != null && operation != null && identity != null && entityId.equals(identity.getUuid())
                    && marker != null && marker.isArmed() && operation.equals(marker.operationId()) && marker.matches(worldId, entityId)
                    && npc == originalNpc && frozen != null;
        }

        boolean matches(Holder<EntityStore> holder, Store<EntityStore> store) {
            return inWorld(store) && matches(holder.getComponent(UUIDComponent.getComponentType()), holder.getComponent(markerType),
                    holder.getComponent(NPCComponent.getComponentType()), holder.getComponent(Frozen.getComponentType()));
        }

        boolean matches(Ref<EntityStore> ref, Store<EntityStore> store) {
            return inWorld(store) && ref != null && ref.isValid() && ref.getStore() == store
                    && matches(store.getComponent(ref, UUIDComponent.getComponentType()), store.getComponent(ref, markerType),
                    store.getComponent(ref, NPCComponent.getComponentType()), store.getComponent(ref, Frozen.getComponentType()));
        }

        Ref<EntityStore> active(Store<EntityStore> store) {
            var lookup = entityId == null ? null : store.getExternalData().getRefFromUUID(entityId);
            if (matches(lookup, store)) return lookup;
            if (matches(observedRef, store)) return observedRef;
            if (matches(recoveryRef, store)) return recoveryRef;
            return null;
        }

        void report(Store<EntityStore> store, String result) {
            var ref = active(store);
            var npc = ref == null ? null : store.getComponent(ref, NPCComponent.getComponentType());
            var changed = new TreeSet<String>();
            if (ref != null) for (var entry : runtime.entrySet()) {
                if (entry.getValue() != component(store, ref, entry.getKey())) changed.add(entry.getKey().getTypeClass().getSimpleName());
            }
            logger.atInfo().log("Genesis NPC failure lab: result=%s entity=%s operation=%s active=%s lookup=%s oldRefValid=%s sameNpc=%s sameRole=%s oldRolePending=%s role=%s detached=%s changedObjects=%s storeThread=%s thread=%s",
                    result, entityId, operation, ref != null,
                    ref != null && ref.equals(store.getExternalData().getRefFromUUID(entityId)),
                    originalRef != null && originalRef.isValid(), npc != null && npc == originalNpc,
                    npc != null && npc.getRole() == originalRole, originalRole != null && originalRole.isRoleChangeRequested(),
                    npc == null ? "<none>" : npc.getRoleName(), detached != null, changed, store.isInThread(), Thread.currentThread().getName());
        }
    }

    private static final class HolderFault extends HolderSystem<EntityStore> {
        private final State state;
        HolderFault(State state) { this.state = state; }
        @Override public Query<EntityStore> getQuery() { return state.markerType; }
        @Override public Set<Dependency<EntityStore>> getDependencies() { return Set.of(new SystemDependency<>(Order.AFTER, RoleBuilderSystem.class)); }
        @Override public void onEntityAdd(@Nonnull Holder<EntityStore> holder, @Nonnull AddReason reason, @Nonnull Store<EntityStore> store) {
            if (reason != AddReason.LOAD || state.fault != Fault.HOLDER || !state.matches(holder, store)) return;
            state.fault = Fault.NONE;
            state.detached = holder;
            state.report(store, "inject_holder");
            throw new InjectedFailure(Fault.HOLDER);
        }
        @Override public void onEntityRemoved(@Nonnull Holder<EntityStore> holder, @Nonnull RemoveReason reason, @Nonnull Store<EntityStore> store) { }
    }

    private static final class RefFault extends RefSystem<EntityStore> {
        private final State state;
        RefFault(State state) { this.state = state; }
        @Override public Query<EntityStore> getQuery() { return state.markerType; }
        @Override public Set<Dependency<EntityStore>> getDependencies() { return Set.of(new SystemDependency<>(Order.AFTER, NPCSystems.AddedSystem.class)); }
        @Override public void onEntityAdded(@Nonnull Ref<EntityStore> ref, @Nonnull AddReason reason, @Nonnull Store<EntityStore> store, @Nonnull CommandBuffer<EntityStore> buffer) {
            if (reason != AddReason.LOAD || !state.matches(ref, store)) return;
            state.observedRef = ref;
            if (state.fault != Fault.REF) return;
            state.fault = Fault.NONE;
            state.report(store, "inject_ref");
            throw new InjectedFailure(Fault.REF);
        }
        @Override public void onEntityRemove(@Nonnull Ref<EntityStore> ref, @Nonnull RemoveReason reason, @Nonnull Store<EntityStore> store, @Nonnull CommandBuffer<EntityStore> buffer) { }
    }

    private static final class LabCommand extends AbstractWorldCommand {
        private final com.hypixel.hytale.server.core.command.system.arguments.system.RequiredArg<String> action =
                withRequiredArg("action", "server.genesis.failureLab.action", ArgTypes.STRING);
        private final State state;
        LabCommand(State state) {
            super("genesisnpcfailurelab", "server.genesis.failureLab.description");
            this.state = state;
            requirePermission("genesis.prototype.compatibility.failurelab");
        }

        @Override protected void execute(@Nonnull CommandContext context, @Nonnull World world, @Nonnull Store<EntityStore> store) {
            if (context.sender() != ConsoleSender.INSTANCE || !state.inWorld(store)) { reply(context, "scope_denied"); return; }
            var command = action.get(context);
            if (!Set.of("spawn", "timer_seed", "transition_seed", "ai_seed", "prepare", "ai_inventory", "randomized_check", "selection_check", "timer_status", "timer_restore", "transition_status", "transition_restore", "ai_status", "ai_restore", "enter", "return", "fail_holder", "fail_ref", "recover", "status", "finish").contains(command)) {
                reply(context, "unknown_action"); return;
            }
            world.getChunkStore().getChunkSectionReferenceAsync(-27, 3, 8, GetChunkFlags.NO_GENERATE | GetChunkFlags.SET_TICKING)
                    .copy().orTimeout(15, TimeUnit.SECONDS).whenCompleteAsync((section, failure) -> {
                        if (failure != null || section == null || !section.isValid()) { reply(context, "section_unavailable"); return; }
                        try { run(context, store, command); }
                        catch (RuntimeException error) {
                            state.report(store, "command_error_evidence_retained");
                            state.logger.atWarning().log("Genesis NPC failure lab: type=%s", error.getClass().getSimpleName());
                            reply(context, "error_evidence_retained");
                        }
                    }, world);
        }

        private void run(CommandContext context, Store<EntityStore> store, String command) {
            if (!state.inWorld(store) || state.finished) { reply(context, "scope_or_finished"); return; }
            if (command.equals("spawn")) {
                if (state.spawnAttempted) { reply(context, "already_attempted"); return; }
                state.spawnAttempted = true;
                var asset = ModelAsset.getAssetMap().getAsset(state.profile.modelId());
                if (asset == null) throw new IllegalStateException("Missing fixture model");
                int source = roleIndex(state.profile.sourceRole());
                roleIndex(state.profile.probeRole());
                var created = NPCPlugin.get().spawnEntity(store, source, new Vector3d(-848.5, 121, 283.5), null,
                        Model.createRandomScaleModel(asset), (npc, holder, external) -> holder.ensureComponent(Frozen.getComponentType()), null);
                if (created == null || created.left() == null || !created.left().isValid()) throw new IllegalStateException("Spawn failed");
                state.originalRef = created.left(); state.observedRef = created.left(); state.originalNpc = created.right();
                state.entityId = store.getComponent(created.left(), UUIDComponent.getComponentType()).getUuid();
                reply(context, "spawned_prepare_after_initialization"); return;
            }
            if (command.equals("timer_seed") || command.equals("transition_seed") || command.equals("ai_seed")) {
                var ref = state.originalRef;
                if (state.operation != null || ref == null || !ref.isValid()
                        || store.getComponent(ref, NPCComponent.getComponentType()) != state.originalNpc
                        || store.getComponent(ref, Frozen.getComponentType()) == null
                        || !state.profile.sourceRole().equals(state.originalNpc.getRoleName())
                        || state.originalNpc.getRole() == null || state.originalNpc.getRole().isRoleChangeRequested()
                        || store.getComponent(ref, state.markerType) != null) { reply(context, "fixture_seed_denied"); return; }
                if (command.equals("transition_seed")) {
                    NativeTransitionGraph.seedFixture(NativeTransitionGraph.read(state.timerArtifact, transitions(store, ref)));
                    reply(context, "synthetic_transition_cursors_seeded_without_execution"); return;
                }
                if (command.equals("ai_seed")) {
                    var support = Objects.requireNonNull(store.getComponent(ref, StateSupport.getComponentType()));
                    var roots = NativeTimerLayout.roots(state.timerArtifact, state.originalNpc.getRole(), support.getStateTransitionController());
                    var flags = NativeInstructionFlags.read(state.timerArtifact, roots);
                    NativeStateCore.seedFixture(state.timerArtifact, support); NativeInstructionFlags.seedFixture(flags);
                    NativeActionQueues.seedFixture(NativeActionQueues.read(state.timerArtifact, roots));
                    NativeActionDelays.seedFixture(NativeActionDelays.read(state.timerArtifact, roots, Objects.requireNonNull(store.getComponent(ref, EntitySupport.getComponentType()))));
                    NativeMotionState.seedFixture(NativeMotionState.read(state.timerArtifact, roots));
                    NativeRandomizedState.seedFixture(NativeRandomizedState.read(state.timerArtifact, roots));
                    reply(context, "synthetic_selected_ai_motion_and_randomized_seeded_without_execution"); return;
                }
                var timers = store.getComponent(ref, Timers.getComponentType());
                // Validate every slot before changing this newly created fixture.
                NativeTimerCheckpoint.capture(state.timerArtifact,
                        new NativeTimerCheckpoint.Scope(state.worldId, state.entityId, UUID.randomUUID(), state.profile), timers);
                if (timers == null || timers.getTimers().length < 3) { reply(context, "insufficient_fixture_timers"); return; }
                for (int i = 0; i < timers.getTimers().length; i++) {
                    var timer = (com.hypixel.hytale.server.npc.util.Timer)timers.getTimers()[i];
                    timer.start(37 + i, 37 + i, 12 + i, 80 + i, 2 + i, i % 2 == 0);
                    if (i == 1) timer.pause();
                    if (i == 2) timer.stop();
                }
                reply(context, "fixture_timers_seeded"); return;
            }
            if (command.equals("prepare")) {
                var ref = state.observedRef;
                if (state.operation != null || ref == null || !ref.isValid() || store.getComponent(ref, NPCComponent.getComponentType()) != state.originalNpc
                        || store.getComponent(ref, Frozen.getComponentType()) == null || !state.profile.sourceRole().equals(state.originalNpc.getRoleName())
                        || state.originalNpc.getRole() == null || state.originalNpc.getRole().isRoleChangeRequested()
                        || store.getComponent(ref, state.markerType) != null) { reply(context, "prepare_denied"); return; }
                var json = EntityStore.REGISTRY.serialize(store.copyEntity(ref)).toJson();
                var baseline = new RoleProbeSnapshot(state.entityId, json);
                var originalRole = state.originalNpc.getRole();
                var components = new HashMap<ComponentType<EntityStore, ?>, Component<EntityStore>>();
                var archetype = store.getArchetype(ref);
                for (int i = archetype.getMinIndex(); i < archetype.length(); i++) {
                    var type = archetype.get(i);
                    if (type != null) components.put(type, component(store, ref, type));
                }
                var operation = UUID.randomUUID();
                // Round trip the independent payload; retaining old component references is not a checkpoint.
                var timers = store.getComponent(ref, Timers.getComponentType());
                var transitionController = transitions(store, ref);
                var scope = new NativeTimerCheckpoint.Scope(state.worldId, state.entityId, operation, state.profile);
                var timerBaseline = BoundTimerCheckpoint.decode(state.timerArtifact, new BoundTimerCheckpoint(
                        NativeTimerLayout.inspect(state.timerArtifact, originalRole, timers, transitionController),
                        NativeTimerCheckpoint.capture(state.timerArtifact, scope, timers)).encode());
                var transitionBaseline = NativeTransitionCheckpoint.decode(state.timerArtifact,
                        NativeTransitionCheckpoint.capture(state.timerArtifact, scope, transitionController).encode());
                var aiBaseline = NativeAiCheckpoint.decode(state.timerArtifact, NativeAiCheckpoint.capture(state.timerArtifact, scope,
                        originalRole, Objects.requireNonNull(store.getComponent(ref, StateSupport.getComponentType())), timers, Objects.requireNonNull(store.getComponent(ref, EntitySupport.getComponentType()))).encode());
                // Publish the prepared scope only after all bounded readers/decoders succeed.
                state.baseline = baseline; state.originalRole = originalRole; state.runtime = Map.copyOf(components);
                state.operation = operation; state.timerBaseline = timerBaseline;
                state.transitionBaseline = transitionBaseline;
                state.aiBaseline = aiBaseline;
                state.logger.atInfo().log("Genesis native context guard: nodes=%s parentOnly=%s anchors=%s contextSha256=%s scalarPins=%s arrayPins=%s mapPins=%s enumSetPins=%s objectPins=%s selectionPins=%s npcGroups=%s groupMembers=%s storeThread=%s",
                        aiBaseline.context().nodes().size(), aiBaseline.context().nodes().stream().filter(n -> n.paths().isEmpty()).count(),
                        aiBaseline.context().anchors().keySet(), aiBaseline.context().sha256(),
                        aiBaseline.parameters().objects().values().stream().mapToInt(v -> v.fields().size()).sum(),
                        aiBaseline.parameters().objects().values().stream().mapToInt(v -> v.arrays().size()).sum(),
                        aiBaseline.parameters().objects().values().stream().mapToInt(v -> v.maps().size()).sum(),
                        aiBaseline.parameters().objects().values().stream().mapToInt(v -> v.sets().size()).sum(),
                        aiBaseline.parameters().objects().values().stream().mapToInt(v -> v.structures().size()).sum(),
                        aiBaseline.parameters().objects().values().stream().mapToInt(v -> v.selections().size()).sum(),
                        aiBaseline.parameters().npcGroups().size(), aiBaseline.parameters().npcGroups().values().stream().mapToInt(g -> g.members().size()).sum(), store.isInThread());
                store.putComponent(ref, state.markerType, new RoleProbeMarker(state.operation, state.worldId, state.entityId, json));
                state.report(store, "prepared"); reply(context, "prepared"); return;
            }
            if (state.operation == null) { reply(context, "prepare_first"); return; }
            if (command.equals("status")) { state.report(store, "status"); reply(context, "status"); return; }
            var ref = state.active(store);
            if (command.equals("recover") && state.detached != null) {
                if (ref != null || state.recoveryRef != null || state.fault != Fault.NONE || !state.matches(state.detached, store)) {
                    reply(context, "ambiguous_recovery_denied"); return;
                }
                var npc = state.detached.getComponent(NPCComponent.getComponentType());
                @SuppressWarnings("removal")
                var shell = state.detached.getComponent(NPCEntity.getComponentType());
                var attachedWorld = shell == null ? null : shell.getWorld();
                var legacyRef = shell == null ? null : shell.getReference();
                if ((attachedWorld != null && attachedWorld != store.getExternalData().getWorld())
                        || (legacyRef != null && legacyRef.isValid())) {
                    reply(context, "legacy_attachment_conflict_retained"); return;
                }
                // Reserve one attempt even if cleanup/build throws; never infer a safe retry from an exception.
                state.recoveryRef = new Ref<>(store);
                // OnNPCAdded may already have attached the compatibility shell before our Holder fault.
                if (attachedWorld != null) shell.unloadFromWorld();
                // Lab-only reconstruction of the source role on the SAME detached NPC, not exact AI rollback.
                npc.setRole(null);
                npc.setRoleName(state.profile.sourceRole()); npc.setRoleIndex(roleIndex(state.profile.sourceRole()));
                store.addEntity(state.detached, state.recoveryRef, AddReason.LOAD);
                if (!state.matches(state.recoveryRef, store)) throw new IllegalStateException("Recovery did not attach");
                state.detached = null;
                state.report(store, "source_reconstructed_same_npc"); reply(context, "reconstructed"); return;
            }
            if (ref == null) { reply(context, "no_active_fixture_evidence_retained"); return; }
            var npc = store.getComponent(ref, NPCComponent.getComponentType());
            if (npc.getRole() == null || npc.getRole().isRoleChangeRequested()) { reply(context, "role_unavailable_or_pending"); return; }
            if (command.equals("timer_status") || command.equals("timer_restore")) {
                if (!state.profile.sourceRole().equals(npc.getRoleName())) { reply(context, "source_role_required"); return; }
                var timers = store.getComponent(ref, Timers.getComponentType());
                var before = NativeTimerCheckpoint.capture(state.timerArtifact, state.timerScope(), timers);
                var layout = NativeTimerLayout.inspect(state.timerArtifact, npc.getRole(), timers, transitions(store, ref));
                if (!state.timerBaseline.layout().equals(layout)) { reply(context, "timer_consumer_layout_mismatch_retained"); return; }
                var differences = state.timerBaseline.memory().differences(before);
                if (command.equals("timer_restore")) {
                    var serializedBefore = EntityStore.REGISTRY.serialize(store.copyEntity(ref));
                    state.timerBaseline.restore(state.timerScope(), layout, timers);
                    if (!state.timerBaseline.memory().differences(NativeTimerCheckpoint.capture(state.timerArtifact, state.timerScope(), timers)).isEmpty()
                            || !serializedBefore.equals(EntityStore.REGISTRY.serialize(store.copyEntity(ref)))) {
                        throw new IllegalStateException("Timer memory restore verification failed");
                    }
                }
                state.logger.atInfo().log("Genesis NPC timer memory lab: role=%s entity=%s operation=%s action=%s changedBefore=%s exactImmediatelyAfter=%s graph=%s consumers=%s storeThread=%s",
                        npc.getRoleName(), state.entityId, state.operation, command, differences, command.equals("timer_restore"),
                        layout.graphSha256(), layout.consumersBySlot(), store.isInThread());
                reply(context, command.equals("timer_restore") ? "timer_memory_restored_not_full_rollback" : "timer_memory_compared"); return;
            }
            if (command.equals("transition_status") || command.equals("transition_restore")) {
                if (!state.profile.sourceRole().equals(npc.getRoleName())) { reply(context, "source_role_required"); return; }
                var controller = transitions(store, ref);
                var before = NativeTransitionCheckpoint.capture(state.timerArtifact, state.timerScope(), controller);
                if (!state.transitionBaseline.shape().equals(before.shape())) { reply(context, "transition_shape_mismatch_retained"); return; }
                boolean changed = !state.transitionBaseline.cursors().equals(before.cursors());
                if (command.equals("transition_restore")) {
                    var serializedBefore = EntityStore.REGISTRY.serialize(store.copyEntity(ref));
                    state.transitionBaseline.restore(state.timerArtifact, state.timerScope(), controller);
                    if (!state.transitionBaseline.equals(NativeTransitionCheckpoint.capture(state.timerArtifact, state.timerScope(), controller))
                            || !serializedBefore.equals(EntityStore.REGISTRY.serialize(store.copyEntity(ref)))) {
                        throw new IllegalStateException("Transition cursor restore verification failed");
                    }
                }
                state.logger.atInfo().log("Genesis NPC transition cursor lab: role=%s entity=%s operation=%s action=%s edges=%s lists=%s changedBefore=%s runningBefore=%s exactImmediatelyAfter=%s storeThread=%s",
                        npc.getRoleName(), state.entityId, state.operation, command, before.shape().edges().size(), before.shape().sequences().size(),
                        changed, before.cursors().runningEdge(), command.equals("transition_restore"), store.isInThread());
                reply(context, command.equals("transition_restore") ? "transition_cursors_restored_not_action_state" : "transition_cursors_compared"); return;
            }
            if (command.equals("ai_inventory")) {
                if (!state.profile.sourceRole().equals(npc.getRoleName())) { reply(context, "source_role_required"); return; }
                var serializedBefore = EntityStore.REGISTRY.serialize(store.copyEntity(ref));
                var support = Objects.requireNonNull(store.getComponent(ref, StateSupport.getComponentType()));
                var timers = store.getComponent(ref, Timers.getComponentType());
                var before = NativeAiCheckpoint.capture(state.timerArtifact, state.timerScope(), npc.getRole(), support, timers, Objects.requireNonNull(store.getComponent(ref, EntitySupport.getComponentType()))).encode();
                var inventory = NativeInstructionInventory.inspect(state.timerArtifact,
                        NativeTimerLayout.roots(state.timerArtifact, npc.getRole(), support.getStateTransitionController()));
                if (!before.equals(NativeAiCheckpoint.capture(state.timerArtifact, state.timerScope(), npc.getRole(), support, timers, Objects.requireNonNull(store.getComponent(ref, EntitySupport.getComponentType()))).encode())
                        || !serializedBefore.equals(EntityStore.REGISTRY.serialize(store.copyEntity(ref)))) {
                    throw new IllegalStateException("Inventory changed selected AI or serialized components");
                }
                state.logger.atInfo().log("Genesis NPC instruction inventory: role=%s entity=%s operation=%s objects=%s paths=%s report=%s storeThread=%s",
                        npc.getRoleName(), state.entityId, state.operation, inventory.objects(), inventory.paths(), inventory.bson().toJson(), store.isInThread());
                reply(context, "instruction_inventory_not_restoration_qualification"); return;
            }
            if (command.equals("selection_check")) {
                if (!state.profile.sourceRole().equals(npc.getRoleName())) { reply(context, "source_role_required"); return; }
                var serialized = EntityStore.REGISTRY.serialize(store.copyEntity(ref));
                var support = Objects.requireNonNull(store.getComponent(ref, StateSupport.getComponentType()));
                var timers = store.getComponent(ref, Timers.getComponentType());
                var entitySupport = Objects.requireNonNull(store.getComponent(ref, EntitySupport.getComponentType()));
                var before = NativeAiCheckpoint.capture(state.timerArtifact, state.timerScope(), npc.getRole(), support, timers, entitySupport).encode();
                var evidence = SensorSelectionProbe.run(state.timerArtifact);
                if (!before.equals(NativeAiCheckpoint.capture(state.timerArtifact, state.timerScope(), npc.getRole(), support, timers, entitySupport).encode())
                        || !serialized.equals(EntityStore.REGISTRY.serialize(store.copyEntity(ref)))) throw new IllegalStateException("Selection probe changed fixture");
                state.logger.atInfo().log("Genesis native sensor selection: evidence=%s fixtureUnchanged=true storeThread=%s", evidence, store.isInThread());
                reply(context, "sensor_selection_checked_without_execution"); return;
            }
            if (command.equals("randomized_check")) {
                if (!state.profile.sourceRole().equals(npc.getRoleName())) { reply(context, "source_role_required"); return; }
                var serialized = EntityStore.REGISTRY.serialize(store.copyEntity(ref));
                var support = Objects.requireNonNull(store.getComponent(ref, StateSupport.getComponentType()));
                var timers = store.getComponent(ref, Timers.getComponentType());
                var entitySupport = Objects.requireNonNull(store.getComponent(ref, EntitySupport.getComponentType()));
                var before = NativeAiCheckpoint.capture(state.timerArtifact, state.timerScope(), npc.getRole(), support, timers, entitySupport).encode();
                var evidence = RandomizedContinuationProbe.run(state.timerArtifact, ref, store);
                if (!before.equals(NativeAiCheckpoint.capture(state.timerArtifact, state.timerScope(), npc.getRole(), support, timers, entitySupport).encode())
                        || !serialized.equals(EntityStore.REGISTRY.serialize(store.copyEntity(ref)))) throw new IllegalStateException("Randomized probe changed fixture");
                state.logger.atInfo().log("Genesis native randomized continuation: evidence=%s fixtureUnchanged=true storeThread=%s", evidence, store.isInThread());
                reply(context, "native_randomized_continuation_verified_without_actions"); return;
            }
            if (command.equals("ai_status") || command.equals("ai_restore")) {
                if (!state.profile.sourceRole().equals(npc.getRoleName())) { reply(context, "source_role_required"); return; }
                var support = Objects.requireNonNull(store.getComponent(ref, StateSupport.getComponentType()));
                var timers = store.getComponent(ref, Timers.getComponentType());
                var before = NativeAiCheckpoint.capture(state.timerArtifact, state.timerScope(), npc.getRole(), support, timers, Objects.requireNonNull(store.getComponent(ref, EntitySupport.getComponentType())));
                boolean changed = !state.aiBaseline.encode().equals(before.encode());
                if (command.equals("ai_restore")) {
                    var serializedBefore = EntityStore.REGISTRY.serialize(store.copyEntity(ref));
                    state.aiBaseline.restore(state.timerArtifact, state.timerScope(), npc.getRole(), support, timers, Objects.requireNonNull(store.getComponent(ref, EntitySupport.getComponentType())));
                    if (!state.aiBaseline.encode().equals(NativeAiCheckpoint.capture(state.timerArtifact, state.timerScope(), npc.getRole(), support, timers, Objects.requireNonNull(store.getComponent(ref, EntitySupport.getComponentType()))).encode())
                            || !serializedBefore.equals(EntityStore.REGISTRY.serialize(store.copyEntity(ref)))) throw new IllegalStateException("Selected AI memory verification failed");
                }
                state.logger.atInfo().log("Genesis NPC selected AI lab: role=%s entity=%s operation=%s action=%s stateBefore=%s subBefore=%s locals=%s instructionObjects=%s triggeredBefore=%s queues=%s nonzeroQueueCursorsBefore=%s delays=%s registeredDelaysBefore=%s motionTimers=%s motionSequences=%s randomized=%s selectedRandomizedBefore=%s changedBefore=%s exactImmediatelyAfter=%s storeThread=%s",
                        npc.getRoleName(), state.entityId, state.operation, command, before.state().memory().state(), before.state().memory().subState(),
                        before.state().memory().locals().size(), before.instructions().entries().size(), before.instructions().flags().stream().filter(NativeInstructionFlags.Flags::triggered).count(),
                        before.queues().queues().size(), before.queues().queues().stream().filter(q -> q.cursor() != 0).count(),
                        before.delays().bindings().size(), before.delays().registered().size(), before.motion().timers().size(), before.motion().sequences().size(), before.randomized().bindings().size(), before.randomized().memory().stream().filter(m -> m.selected() >= 0).count(), changed, command.equals("ai_restore"), store.isInThread());
                reply(context, command.equals("ai_restore") ? "selected_ai_fields_restored_not_full_rollback" : "selected_ai_fields_compared"); return;
            }
            if (command.equals("finish")) {
                var differences = state.baseline.differences(EntityStore.REGISTRY.serialize(store.copyEntity(ref)));
                state.logger.atInfo().log("Genesis NPC failure lab: serializedDifferences=%s", differences);
                if (!state.profile.sourceRole().equals(npc.getRoleName()) || !differences.isEmpty()) { reply(context, "baseline_mismatch_retained"); return; }
                state.report(store, "finished_serialized_equal_runtime_not_rollback");
                store.removeComponent(ref, state.markerType);
                store.removeEntity(ref, RemoveReason.REMOVE);
                state.finished = true; reply(context, "finished_fixture_removed"); return;
            }
            boolean returning = command.equals("return") || command.equals("recover");
            String expected = returning ? state.profile.probeRole() : state.profile.sourceRole();
            if (!expected.equals(npc.getRoleName()) || state.fault != Fault.NONE || state.detached != null) { reply(context, "transition_denied"); return; }
            state.fault = command.equals("fail_holder") ? Fault.HOLDER : command.equals("fail_ref") ? Fault.REF : Fault.NONE;
            RoleChangeSystem.requestRoleChange(ref, npc.getRole(), roleIndex(returning ? state.profile.sourceRole() : state.profile.probeRole()), false, store);
            state.report(store, "queued_" + command); reply(context, "queued");
        }
    }

    private static Component<EntityStore> component(Store<EntityStore> store, Ref<EntityStore> ref, ComponentType<EntityStore, ?> type) {
        return store.getComponent(ref, type);
    }
    private static StateTransitionController transitions(Store<EntityStore> store, Ref<EntityStore> ref) {
        return Objects.requireNonNull(store.getComponent(ref, StateSupport.getComponentType()), "Missing StateSupport").getStateTransitionController();
    }
    private static int roleIndex(String name) {
        int index = NPCPlugin.get().getIndex(name);
        if (index < 0 || !name.equals(NPCPlugin.get().getName(index))) throw new IllegalStateException("Unavailable lab role");
        return index;
    }
    private static void reply(CommandContext context, String result) {
        context.sendMessage(Message.translation("server.genesis.failureLab.result").param("result", result));
    }
}
