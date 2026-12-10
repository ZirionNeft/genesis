package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.builtin.deployables.component.DeployableComponent;
import dev.ifelse.zirion.genesis.control.DiagnosticControlGate;
import com.hypixel.hytale.component.*;
import com.hypixel.hytale.component.dependency.*;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.RefSystem;
import com.hypixel.hytale.component.system.HolderSystem;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.math.util.ChunkUtil;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.asset.type.model.config.Model;
import com.hypixel.hytale.server.core.asset.type.model.config.ModelAsset;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractWorldCommand;
import com.hypixel.hytale.server.core.console.ConsoleSender;
import com.hypixel.hytale.server.core.entity.Frozen;
import com.hypixel.hytale.server.core.entity.UUIDComponent;
import com.hypixel.hytale.server.core.inventory.InventoryComponent;
import com.hypixel.hytale.server.core.inventory.ItemStack;
import com.hypixel.hytale.server.core.modules.entity.component.HeadRotation;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.entitystats.EntityStatMap;
import com.hypixel.hytale.server.core.modules.entitystats.asset.DefaultEntityStatTypes;
import com.hypixel.hytale.server.core.modules.entitystats.modifier.Modifier;
import com.hypixel.hytale.server.core.modules.entitystats.modifier.StaticModifier;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.task.TaskRegistry;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.universe.world.storage.GetChunkFlags;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.role.support.EntitySupport;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import com.hypixel.hytale.server.npc.systems.NPCSystems;
import com.hypixel.hytale.server.npc.systems.RoleChangeSystem;
import org.bson.BsonDocument;
import org.joml.Vector3d;

import javax.annotation.Nonnull;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Isolated console experiment on NEW active fixtures only. Never grants Native Ready or adopts an arbitrary animal. */
public final class ActiveContactProbe {
    static final String DIRECTORY = "genesis-contact-reset-lab", WORLD = "genesis_contact_lab", SENTINEL = ".genesis-contact-reset-lab";
    private ActiveContactProbe() {}
    public static void install(JavaPlugin plugin, dev.ifelse.zirion.genesis.control.DiagnosticAuthorityObserver authority) {
        var type = plugin.getEntityStoreRegistry().registerComponent(ContactPreservationWitness.class,
                ContactPreservationWitness.ID, ContactPreservationWitness.CODEC);
        if (!Boolean.getBoolean("genesis.contactResetProbe")) return;
        try {
            Path directory = Path.of("").toRealPath(); Path sentinel = directory.resolve(SENTINEL);
            if (Files.size(sentinel) > 128) throw new IllegalArgumentException("Oversized sentinel");
            UUID world = validateScope(directory, System.getProperty("genesis.contactResetWorldId", ""), Files.readString(sentinel));
            var state = new State(world, type, plugin.getLogger(), authority, plugin.getTaskRegistry());
            plugin.getEntityStoreRegistry().registerSystem(new Boundaries(state));
            plugin.getEntityStoreRegistry().registerSystem(new HolderBoundary(state));
            plugin.getCommandRegistry().registerCommand(new Command(state));
            plugin.getLogger().atWarning().log("Genesis active contact probe enabled in isolated world=%s; not gameplay admission", world);
        } catch (java.io.IOException | IllegalArgumentException failure) {
            plugin.getLogger().atWarning().log("Genesis active contact probe disabled: invalid isolated scope (%s)", failure.getClass().getSimpleName());
        }
    }
    static UUID validateScope(Path directory, String configured, String sentinel) {
        UUID world = UUID.fromString(configured);
        if (directory.getFileName() == null || !DIRECTORY.equals(directory.getFileName().toString())
                || !world.toString().equals(configured) || !configured.equals(sentinel.strip())) throw new IllegalArgumentException("Wrong lab scope");
        return world;
    }
    private static final class Fixture {
        final RoleProbeProfile profile; final UUID id; final NPCComponent npc;
        DiagnosticControlGate.Baseline transfer;
        Role lastRole; ContactDataSnapshot requested, detached; Ref<EntityStore> previousRef;
        int removes, adds, callbacks, suppressed, nativeDeferred, nativeTicks, nativeCanary, phase;
        boolean pending, contact, closed, focusArmed; String failure;
        String headBefore; Vector3d positionBefore, resetPosition;
        EntityStatMap detachedStats; com.hypixel.hytale.server.core.modules.entitystats.EntityStatValue detachedHealth; float healthAtDetach;
        Fixture(RoleProbeProfile profile, UUID id, NPCComponent npc) { this.profile = profile; this.id = id; this.npc = npc; }
        String contactRole() { return "Genesis_ContactProbe_" + profile.sourceRole(); }
    }
    private static final class State {
        final UUID world; final ComponentType<EntityStore, ContactPreservationWitness> witness; final HytaleLogger log;
        final Map<UUID, Fixture> fixtures = new HashMap<>(); final Set<RoleProbeProfile> attempted = EnumSet.noneOf(RoleProbeProfile.class);
        Ref<EntityStore> actor;
        final DiagnosticControlGate control = new DiagnosticControlGate();
        final dev.ifelse.zirion.genesis.control.DiagnosticAuthorityObserver authority;
        final TaskRegistry tasks;
        State(UUID world, ComponentType<EntityStore, ContactPreservationWitness> witness, HytaleLogger log,
              dev.ifelse.zirion.genesis.control.DiagnosticAuthorityObserver authority, TaskRegistry tasks) {
            this.world = world; this.witness = witness; this.log = log; this.authority = authority;
            this.tasks = tasks;
        }
        boolean scope(Store<EntityStore> store) {
            var w = store.getExternalData().getWorld();
            return store.isInThread() && world.equals(w.getWorldConfig().getUuid()) && WORLD.equals(w.getName());
        }
        Fixture fixture(Ref<EntityStore> ref, Store<EntityStore> store) {
            var id = store.getComponent(ref, UUIDComponent.getComponentType()); return id == null ? null : fixtures.get(id.getUuid());
        }
        Optional<DiagnosticControlGate.Baseline> control(Ref<EntityStore> ref, Store<EntityStore> store, boolean contact) {
            var type = DeployableComponent.getComponentType();
            return control.read(identity(store, ref), contact, type == null || store.getComponent(ref, type) != null);
        }
        void check(Fixture f, Ref<EntityStore> ref, Store<EntityStore> store, String boundary) {
            var npc = store.getComponent(ref, NPCComponent.getComponentType());
            boolean identity = npc == f.npc && f.id.equals(store.getComponent(ref, UUIDComponent.getComponentType()).getUuid());
            boolean active = store.getComponent(ref, Frozen.getComponentType()) == null;
            boolean alive = store.getComponent(ref, DeathComponent.getComponentType()) == null
                    && store.getComponent(ref, EntityStatMap.getComponentType()).get(DefaultEntityStatTypes.getHealth()).get() > 0;
            var current = snapshot(store, ref);
            Set<String> differences = f.detached == null ? Set.of("<no-checkpoint>") : f.detached.differences(current);
            Set<String> paths = f.detached == null ? Set.of() : f.detached.paths(current);
            var stats = store.getComponent(ref, EntityStatMap.getComponentType()); var hp = stats.get(DefaultEntityStatTypes.getHealth());
            boolean sameStats = stats == f.detachedStats && hp == f.detachedHealth;
            boolean later = f.detached != null && boundary.equals("LATER_OBSERVATION");
            var unexpected = later ? f.detached.laterPaths(current, f.closed && f.profile.sourceRole().startsWith("Wolf_")) : paths;
            boolean expectedRegen = later && sameStats && hp.get() >= f.healthAtDetach && hp.get() <= hp.getMax()
                    && unexpected.equals(Set.of("/Components/EntityStats/Stats/Health/Value"));
            boolean preserved = later ? unexpected.isEmpty() || expectedRegen : differences.isEmpty();
            if (!identity || !active || !alive || !preserved) f.failure = boundary + ":" + differences;
            log.atInfo().log("Genesis contact boundary: profile=%s boundary=%s sameNpc=%s active=%s alive=%s differences=%s sameStats=%s hpAtDetach=%s hpNow=%s expectedNativeRegen=%s storeThread=%s",
                    f.profile.key(), boundary, identity, active, alive, differences, sameStats, f.healthAtDetach, hp.get(), expectedRegen, store.isInThread());
            log.atInfo().log("Genesis contact changed paths: profile=%s boundary=%s paths=%s", f.profile.key(), boundary, paths);

        }
    }
    private static final class Boundaries extends RefSystem<EntityStore> {
        final State state;
        Boundaries(State state) { this.state = state; }
        @Override public Query<EntityStore> getQuery() { return state.witness; }
        @Override public Set<Dependency<EntityStore>> getDependencies() { return Set.of(new SystemDependency<>(Order.AFTER, NPCSystems.AddedSystem.class)); }
        @Override public void onEntityRemove(@Nonnull Ref<EntityStore> ref, @Nonnull RemoveReason reason, @Nonnull Store<EntityStore> store, @Nonnull CommandBuffer<EntityStore> buffer) {
            if (!state.scope(store)) return; var f = state.fixture(ref, store); if (f == null || !f.pending) return;
                        var differences = f.requested.differences(snapshot(store, ref));
            state.log.atInfo().log("Genesis contact boundary: profile=%s boundary=BEFORE_DETACH differences=%s storeThread=%s", f.profile.key(), differences, store.isInThread());
            f.previousRef = ref; f.detached = new ContactDataSnapshot(snapshot(store, ref)); f.removes++;
            f.detachedStats = store.getComponent(ref, EntityStatMap.getComponentType());
            f.detachedHealth = f.detachedStats.get(DefaultEntityStatTypes.getHealth()); f.healthAtDetach = f.detachedHealth.get();
        }
        @Override public void onEntityAdded(@Nonnull Ref<EntityStore> ref, @Nonnull AddReason reason, @Nonnull Store<EntityStore> store, @Nonnull CommandBuffer<EntityStore> buffer) {
            if (!state.scope(store)) return; var f = state.fixture(ref, store); if (f == null || !f.pending) return;
            f.adds++; state.check(f, ref, store, "REF_REGISTERED");
            if (f.previousRef == null || f.previousRef.isValid() || f.npc.getRole() == f.lastRole) f.failure = "role_or_ref_not_reset";
            f.pending = false;
            var transfer = f.transfer;
            f.transfer = null;
            boolean inContact = f.contactRole().equals(f.npc.getRoleName());
            boolean expectedRole = transfer != null && inContact != transfer.contact()
                    && (inContact || f.profile.sourceRole().equals(f.npc.getRoleName()));
            if (f.failure != null || !expectedRole || !state.control(ref, store, transfer.contact()).equals(Optional.of(transfer))) {
                if (f.failure == null) f.failure = "controller_transition_unconfirmed";
                return;
            }
            state.authority.contactRoleApplied(identity(store, ref), inContact);
        }
    }
    private static final class HolderBoundary extends HolderSystem<EntityStore> {
        final State state;
        HolderBoundary(State state) { this.state = state; }
        @Override public Query<EntityStore> getQuery() { return state.witness; }
        @Override public void onEntityAdd(@Nonnull Holder<EntityStore> holder, @Nonnull AddReason reason, @Nonnull Store<EntityStore> store) {
            if (!state.scope(store)) return;
            var identity = holder.getComponent(UUIDComponent.getComponentType());
            var f = identity == null ? null : state.fixtures.get(identity.getUuid());
            if (f == null || !f.pending || f.detached == null) return;
            var differences = f.detached.differences(snapshot(holder));
            if (!differences.isEmpty()) f.failure = "HOLDER_ADD:" + differences;
            state.log.atInfo().log("Genesis contact boundary: profile=%s boundary=HOLDER_ADD differences=%s paths=%s storeThread=%s", f.profile.key(), differences, f.detached.paths(snapshot(holder)), store.isInThread());
        }
        @Override public void onEntityRemoved(@Nonnull Holder<EntityStore> holder, @Nonnull RemoveReason reason, @Nonnull Store<EntityStore> store) {}
    }
    private static final class Command extends AbstractWorldCommand {
        final com.hypixel.hytale.server.core.command.system.arguments.system.RequiredArg<String> action = withRequiredArg("action", "server.genesis.contactProbe.action", ArgTypes.STRING);
        final com.hypixel.hytale.server.core.command.system.arguments.system.RequiredArg<String> profile = withRequiredArg("profile", "server.genesis.contactProbe.profile", ArgTypes.STRING);
        final State state;
        Command(State state) { super("genesiscontactprobe", "server.genesis.contactProbe.description"); this.state = state; requirePermission("genesis.prototype.compatibility.contactprobe"); }
        @Override protected void execute(@Nonnull CommandContext context, @Nonnull World world, @Nonnull Store<EntityStore> store) {
            if (context.sender() != ConsoleSender.INSTANCE || !state.scope(store)) { reply(context, "scope_denied"); return; }
            try {
                var p = RoleProbeProfile.fromKey(profile.get(context)); String command = action.get(context);
                if (command.equals("spawn")) { spawn(context, world, store, p); return; }
                var f = state.fixtures.values().stream().filter(v -> v.profile == p).findFirst().orElse(null);
                if (f == null) { reply(context, "no_created_fixture"); return; }
                var ref = world.getEntityStore().getRefFromUUID(f.id);
                if (ref == null || !ref.isValid() || f.npc != store.getComponent(ref, NPCComponent.getComponentType()) || f.pending) { reply(context, "missing_or_pending"); return; }
                if (command.equals("status")) { status(context, store, ref, f); return; }
                if (command.startsWith("coverage_")) {
                    var coverage = switch (command) {
                        case "coverage_clear" -> DiagnosticControlGate.Coverage.CLEAR;
                        case "coverage_owner" -> DiagnosticControlGate.Coverage.EXTERNAL_OWNER;
                        case "coverage_controller" -> DiagnosticControlGate.Coverage.EXTERNAL_CONTROLLER;
                        case "coverage_unknown" -> DiagnosticControlGate.Coverage.UNKNOWN;
                        default -> null;
                    };
                    if (coverage == null) { reply(context, "unknown_action"); return; }
                    state.control.setCoverage(identity(store, ref), coverage);
                    reply(context, "coverage_set_" + coverage.name()); return;
                }
                if (command.equals("enter")) {
                    if (!p.sourceRole().equals(f.npc.getRoleName()) || f.contact || f.closed) { reply(context, "invalid_contact_phase"); return; }
                    if (!queue(store, ref, f, f.contactRole(), false)) { reply(context, "control_denied"); return; }
                    f.contact = true; reply(context, "contact_queued"); return;
                }
                if (command.equals("focus")) {
                    if (f.failure != null || !f.contact || f.closed || f.focusArmed || !f.contactRole().equals(f.npc.getRoleName()) || state.actor == null || !state.actor.isValid()) { reply(context, "focus_denied"); return; }
                    if (state.control(ref, store, true).isEmpty()) { reply(context, "control_denied"); return; }
                    state.tasks.schedule(() -> {
                        // Own callback is fenced before requesting reset; it can never revive an expired contact.
                        if (f.closed || !f.contact) { f.suppressed++; return; } f.callbacks++;
                    }, 5, TimeUnit.SECONDS, world);
                    f.npc.getRole().setMarkedTarget(ref, store, "GenesisContactActor", state.actor);
                    f.focusArmed = true;
                    seed(store, ref, f, 2);
                    f.detached = null; // Deliberate current data changes during contact, not at reset.
                    f.headBefore = store.getComponent(ref, HeadRotation.getComponentType()).getRotation().toString();
                    var entitySupport = store.getComponent(ref, EntitySupport.getComponentType());
                    entitySupport.addDeferredAction((target, execution, dt, currentStore) -> { f.nativeCanary++; return true; });
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                    entitySupport.addDeferredAction((target, execution, dt, currentStore) -> {
                        f.nativeTicks++; if (System.nanoTime() < deadline) return false; f.nativeDeferred++; return true;
                    });
                    reply(context, "focus_bound_to_lab_anchor_current_data_mutated_pending_effects_armed"); return;
                }
                if (command.equals("reset")) {
                    if (!f.contact || f.closed || !f.contactRole().equals(f.npc.getRoleName())) { reply(context, "reset_denied"); return; }
                    if (!queue(store, ref, f, p.sourceRole(), true)) { reply(context, "control_denied"); return; }
                    f.resetPosition = new Vector3d(store.getComponent(ref, TransformComponent.getComponentType()).getPosition());
                    f.closed = true; f.contact = false; reply(context, "reset_queued"); return;
                }
                reply(context, "unknown_action");
            } catch (RuntimeException failure) {
                state.log.atWarning().log("Genesis contact probe error: type=%s", failure.getClass().getSimpleName()); reply(context, "error_no_retry_inspect_fixture");
            }
        }
        boolean queue(Store<EntityStore> store, Ref<EntityStore> ref, Fixture f, String role, boolean inContact) {
            var transfer = state.control(ref, store, inContact);
            if (transfer.isEmpty() || f.failure != null) return false;
            var stats = store.getComponent(ref, EntityStatMap.getComponentType());
            var interactions = store.getComponent(ref, com.hypixel.hytale.server.core.modules.interaction.InteractionModule.get().getInteractionManagerComponent());
            if (stats == null || stats.get(DefaultEntityStatTypes.getHealth()) == null || stats.get(DefaultEntityStatTypes.getHealth()).get() <= 0
                    || interactions == null || !interactions.getChains().isEmpty()) throw new IllegalStateException("Life or interaction evidence unavailable");
            if (!inContact && !f.npc.getRole().couldBreatheCached(ref, store)) throw new IllegalStateException("Unsafe contact environment");
            if (store.getComponent(ref, Frozen.getComponentType()) != null || store.getComponent(ref, DeathComponent.getComponentType()) != null
                    || f.npc.isReserved() || f.npc.getRole() == null || f.npc.getRole().isRoleChangeRequested()) throw new IllegalStateException("Unsafe lab transition");
            int nextRole = roleIndex(role);
            f.lastRole = f.npc.getRole(); f.requested = new ContactDataSnapshot(snapshot(store, ref));
            f.transfer = transfer.orElseThrow();
            f.pending = true;
            try {
                RoleChangeSystem.requestRoleChange(ref, f.lastRole, nextRole, false, store);
            } catch (RuntimeException failure) {
                f.pending = false;
                f.transfer = null;
                f.failure = "role_change_request_failed";
                throw failure;
            }
            return true;
        }
        void spawn(CommandContext context, World world, Store<EntityStore> store, RoleProbeProfile p) {
            if (!state.attempted.add(p)) { reply(context, "spawn_already_attempted"); return; }
            // Known open column in the isolated copied world; allow ordinary gravity to settle the fixture before contact.
            world.getChunkStore().getChunkSectionReferenceAsync(ChunkUtil.chunkCoordinate(-846), ChunkUtil.chunkCoordinate(125), ChunkUtil.chunkCoordinate(283),
                    GetChunkFlags.NO_GENERATE | GetChunkFlags.SET_TICKING).copy().orTimeout(15, TimeUnit.SECONDS).whenCompleteAsync((section, error) -> {
                if (error != null || section == null || !section.isValid()) { reply(context, "section_unavailable_no_retry"); return; }
                try {
                    if (state.actor == null) state.actor = NPCPlugin.get().spawnEntity(store, roleIndex("Genesis_TestNPC"), new Vector3d(-844, 125, 280), null,
                            Model.createRandomScaleModel(Objects.requireNonNull(ModelAsset.getAssetMap().getAsset("Genesis_TestNPC"))), null, null).left();
                    var pair = NPCPlugin.get().spawnEntity(store, roleIndex(p.sourceRole()), new Vector3d(-846, 125, 283), null,
                            Model.createRandomScaleModel(Objects.requireNonNull(ModelAsset.getAssetMap().getAsset(p.modelId()))), null, null);
                    var id = store.getComponent(pair.left(), UUIDComponent.getComponentType()).getUuid(); var f = new Fixture(p, id, pair.right());
                    state.fixtures.put(id, f); state.authority.created(identity(store, pair.left())); seed(store, pair.left(), f, 1);
                    f.positionBefore = new Vector3d(store.getComponent(pair.left(), TransformComponent.getComponentType()).getPosition());
                    state.log.atInfo().log("Genesis contact fixture: profile=%s entity=%s role=%s active=%s anchorIsPlayer=false", p.key(), id, f.npc.getRoleName(), store.getComponent(pair.left(), Frozen.getComponentType()) == null);
                    reply(context, "new_active_fixture_created");
                } catch (RuntimeException failure) { reply(context, "spawn_error_no_retry"); state.log.atWarning().log("Contact fixture creation error: %s", failure.toString()); }
            }, world);
        }
        void seed(Store<EntityStore> store, Ref<EntityStore> ref, Fixture f, int phase) {
            var stats = Objects.requireNonNull(store.getComponent(ref, EntityStatMap.getComponentType())); int health = DefaultEntityStatTypes.getHealth();
            stats.putModifier(health, "other:contact_probe", new StaticModifier(Modifier.ModifierTarget.MAX, StaticModifier.CalculationType.ADDITIVE, 7));
            stats.setStatValue(health, phase == 1 ? 19 : 11);
            store.getComponent(ref, InventoryComponent.Hotbar.getComponentType()).getInventory().setItemStackForSlot((short) 1, new ItemStack("Ingredient_Fibre", phase));
            store.putComponent(ref, state.witness, new ContactPreservationWitness("independent-data;progress=" + phase + ";deadline=2000000000000;candidateSeed=fixed")); f.phase = phase;
        }
        void status(CommandContext context, Store<EntityStore> store, Ref<EntityStore> ref, Fixture f) {
            if (f.detached != null) state.check(f, ref, store, "LATER_OBSERVATION");
            var known = dev.ifelse.zirion.genesis.control.NpcControlRuntime.inspect(identity(store, ref));
            if (known.isPresent()) {
                var evidence = known.orElseThrow();
                state.log.atInfo().log("Genesis contact authority: profile=%s origin=%s owner=%s controllerCoverage=%s revision=%s controllerIds=%s admission=%s",
                        f.profile.key(), evidence.provenance(), evidence.ownership().state(), evidence.controllerCoverage(), evidence.version().revision(),
                        evidence.controllers().stream().map(c -> c.primaryControllerId().map(Object::toString).orElse(c.state().name())).toList(),
                        NpcAdmissionProbe.inspect(store.getExternalData().getWorld(), store, ref, true));
            }
            var stats = store.getComponent(ref, EntityStatMap.getComponentType()); var hp = stats.get(DefaultEntityStatTypes.getHealth());
            boolean target = false;
            var marked = store.getComponent(ref, MarkedEntitySupport.getComponentType());
            if (f.contact && marked != null) target = marked.getMarkedEntityRef("GenesisContactActor") == state.actor;
            var position = store.getComponent(ref, TransformComponent.getComponentType()).getPosition();
            var headRotation = store.getComponent(ref, HeadRotation.getComponentType());
            String head = headRotation.getRotation().toString();
            double facing = Double.NaN;
            if (f.contact && state.actor != null && state.actor.isValid()) {
                var direction = new Vector3d(store.getComponent(state.actor, TransformComponent.getComponentType()).getPosition()).sub(position); direction.y = 0;
                var looking = new Vector3d(headRotation.getDirection()); looking.y = 0;
                if (direction.lengthSquared() > 0 && looking.lengthSquared() > 0) facing = direction.normalize().dot(looking.normalize());
            }
            var oxygen = stats.get(DefaultEntityStatTypes.getOxygen());
            state.log.atInfo().log("Genesis contact environment: profile=%s oxygen=%s breathable=%s air=%s water=%s position=%s", f.profile.key(),
                    oxygen == null ? "missing" : oxygen.get(), f.npc.getRole().couldBreatheCached(ref, store),
                    f.npc.getRole().isBreathesInAir(), f.npc.getRole().isBreathesInWater(), position);
            String motion = f.npc.getRole().getLastBodySteeringMotion() == null ? "none" : f.npc.getRole().getLastBodySteeringMotion().getClass().getSimpleName();
            state.log.atInfo().log("Genesis contact motion: profile=%s facingAnchor=%s movedAfterReset=%s sourceMotion=%s nativeCanary=%s deferredTicks=%s headSteering=%s", f.profile.key(), facing,
                    f.resetPosition != null && f.resetPosition.distanceSquared(position) > 0.01, motion, f.nativeCanary, f.nativeTicks, f.npc.getRole().getHeadSteering().hasYaw());
            state.log.atInfo().log("Genesis contact status: profile=%s role=%s phase=%s hp=%s maxHp=%s targetAnchor=%s headChanged=%s moved=%s removes=%s adds=%s ownEffects=%s suppressed=%s nativeDeferredEffects=%s failure=%s alive=%s active=%s witness=%s",
                    f.profile.key(), f.npc.getRoleName(), f.phase, hp.get(), hp.getMax(), target, f.headBefore != null && !f.headBefore.equals(head), f.positionBefore.distanceSquared(position) > 0.01,
                    f.removes, f.adds, f.callbacks, f.suppressed, f.nativeDeferred, f.failure, store.getComponent(ref, DeathComponent.getComponentType()) == null,
                    store.getComponent(ref, Frozen.getComponentType()) == null, store.getComponent(ref, state.witness).payload());
            reply(context, "status_logged_not_native_ready");
        }
    }
    private static dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity identity(Store<EntityStore> store, Ref<EntityStore> ref) {
        return new dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity(dev.ifelse.zirion.genesis.control.NpcControlRuntime.PROVIDER,
                store.getExternalData().getWorld().getWorldConfig().getUuid(), store.getComponent(ref, UUIDComponent.getComponentType()).getUuid());
    }
    private static BsonDocument snapshot(Store<EntityStore> store, Ref<EntityStore> ref) {
        return canonicalLeash(EntityStore.REGISTRY.serialize(store.copyEntity(ref)), store.getComponent(ref, NPCComponent.getComponentType()));
    }
    private static BsonDocument snapshot(Holder<EntityStore> holder) {
        return canonicalLeash(EntityStore.REGISTRY.serialize(holder), holder.getComponent(NPCComponent.getComponentType()));
    }
    private static BsonDocument canonicalLeash(BsonDocument doc, NPCComponent npc) {
        // The native codec omits these fields when the temporary role does not require a leash.
        // Read the actual live values in both roles instead of mistaking codec omission for data loss.
        var point = npc.getLeashPoint(); var data = doc.getDocument("Components").getDocument("NPC");
        data.put("LeashPos", new BsonDocument("X", new org.bson.BsonDouble(point.x)).append("Y", new org.bson.BsonDouble(point.y)).append("Z", new org.bson.BsonDouble(point.z)));
        data.put("LeashHdg", new org.bson.BsonDouble(npc.getLeashHeading())); data.put("LeashPtch", new org.bson.BsonDouble(npc.getLeashPitch()));
        return doc;
    }
    private static int roleIndex(String name) {
        int value = NPCPlugin.get().getIndex(name);
        if (value < 0 || !name.equals(NPCPlugin.get().getName(value))) throw new IllegalArgumentException("Unavailable role"); return value;
    }
    private static void reply(CommandContext context, String result) { context.sendMessage(Message.translation("server.genesis.contactProbe.result").param("result", result)); }
}
