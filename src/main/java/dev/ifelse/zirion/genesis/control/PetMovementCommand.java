package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.tick.EntityTickingSystem;
import com.hypixel.hytale.logger.sentry.SkipSentryException;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.arguments.system.RequiredArg;
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import com.hypixel.hytale.server.npc.systems.AvoidanceSystem;
import com.hypixel.hytale.server.npc.systems.RoleSystems;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Owner orders for a loaded pet. The role owns pathfinding; the marked target is transient. */
final class PetMovementCommand extends AbstractPlayerCommand implements AutoCloseable {
    static final String FOLLOW_SLOT = "GenesisFollowOwner";
    static final String PERMISSION = "genesis.pet.move";
    private static final String LANG = "server.genesis.petMove.";
    private static final long CHECK_MILLIS = 250;

    enum Order { FOLLOW, STAY }
    private record Pet(Store<EntityStore> store, World world, PlayerRef actor, Ref<EntityStore> player, Ref<EntityStore> target,
                       GenesisNpcControl owner, StorageRuntime backend) {}
    private record Directive(Pet pet, Role role, MarkedEntitySupport marked, int slot, Order order, PetOrderMotion motion) {}

    private final NpcControlRuntime control;
    private final Supplier<StorageRuntime> storage;
    private final RequiredArg<String> action = withRequiredArg("action", LANG + "action", ArgTypes.STRING);
    private final Map<Ref<EntityStore>, Object> pending = new ConcurrentHashMap<>();
    private final Map<Ref<EntityStore>, Directive> orders = new ConcurrentHashMap<>();

    PetMovementCommand(NpcControlRuntime control, Supplier<StorageRuntime> storage) {
        super("genesispet", LANG + "description");
        this.control = control;
        this.storage = storage;
        requirePermission(PERMISSION);
    }

    void install(JavaPlugin plugin) {
        plugin.getEntityStoreRegistry().registerSystem(new SteerPets());
    }

    @Override protected void execute(CommandContext context, Store<EntityStore> store, Ref<EntityStore> player, PlayerRef actor, World world) {
        var order = switch (action.get(context).toLowerCase(Locale.ROOT)) {
            case "follow" -> Order.FOLLOW;
            case "stay" -> Order.STAY;
            default -> null;
        };
        if (order == null) {
            report(context::sendMessage, "usage");
            return;
        }
        issue(context::sendMessage, store, player, actor, world, control.activePet(actor, store), order);
    }

    void issue(Consumer<Message> feedback, Store<EntityStore> store, Ref<EntityStore> player, PlayerRef actor, World world,
               NpcControlRuntime.ActivePet selected, Order order) {
        var backend = storage.get();
        if (selected == null || backend == null || !actor.hasPermission(PERMISSION, false)) {
            report(feedback, "denied");
            return;
        }
        var target = selected.target();
        var owner = selected.owner();
        var pet = new Pet(store, world, actor, player, target, owner, backend);
        var token = new Object();
        pending.put(target, token);
        control.verifyPetOwner(owner, target, store).whenComplete((allowed, failure) -> {
            if (!pending.remove(target, token) || !store.isInThread()) return;
            if (failure != null || !allowed || !current(pet) || !apply(pet, order)) {
                report(feedback, "denied");
                return;
            }
            report(feedback, order == Order.FOLLOW ? "following" : "staying");
        });
    }

    private boolean apply(Pet pet, Order order) {
        var target = pet.target();
        var marked = pet.store().getComponent(target, MarkedEntitySupport.getComponentType());
        int slot = ReleasedWolfContact.targetSlot(marked, FOLLOW_SLOT);
        if (slot < 0 || marked.isRebindSlot(slot)) return false;
        var old = orders.get(target);
        if (marked.getEntityTargets()[slot] != null && (old == null || old.order() != Order.FOLLOW || !hasExpectedMark(old))) return false;
        var role = pet.store().getComponent(target, NPCComponent.getComponentType()).getRole();
        if (role == null || role.isRoleChangeRequested()) return false;
        if (old != null && old.order() == order && old.pet().equals(pet) && old.role() == role && hasExpectedMark(old)) return true;
        if (old != null) withdraw(old);

        var directive = new Directive(pet, role, marked, slot, order, new PetOrderMotion());
        if (order == Order.FOLLOW) marked.setMarkedEntity(slot, pet.player());
        orders.put(target, directive);
        return schedule(directive);
    }

    private boolean schedule(Directive directive) {
        try {
            control.scheduleOnWorld(directive.pet().world(), () -> check(directive), CHECK_MILLIS, TimeUnit.MILLISECONDS);
            return true;
        } catch (RejectedExecutionException | SkipSentryException stopping) {
            withdraw(directive);
            return false;
        }
    }

    private void check(Directive directive) {
        var pet = directive.pet();
        if (orders.get(pet.target()) != directive) return;
        if (!current(pet) || !hasExpectedMark(directive)
                || pet.store().getComponent(pet.target(), NPCComponent.getComponentType()).getRole() != directive.role()) {
            withdraw(directive);
            return;
        }
        schedule(directive);
    }

    private boolean current(Pet pet) {
        var store = pet.store();
        if (!inStore(pet.player(), store) || pet.actor().getReference() != pet.player()
                || !pet.actor().hasPermission(PERMISSION, false) || !inStore(pet.target(), store)) return false;
        var npc = store.getComponent(pet.target(), NPCComponent.getComponentType());
        return npc != null && !npc.isReserved()
                && store.getComponent(pet.player(), DeathComponent.getComponentType()) == null
                && store.getComponent(pet.target(), DeathComponent.getComponentType()) == null
                && control.isCurrentPet(pet.owner(), pet.target(), store, pet.backend());
    }

    /** Called on the world thread when the controlled projection changes. */
    void invalidate(Ref<EntityStore> target) {
        pending.remove(target);
        var directive = orders.get(target);
        if (directive != null) withdraw(directive);
    }

    private void withdraw(Directive directive) {
        var pet = directive.pet();
        if (!orders.remove(pet.target(), directive) || !inStore(pet.target(), pet.store())) return;
        if (directive.order() == Order.FOLLOW && hasExpectedMark(directive)) {
            directive.marked().clearMarkedEntity(directive.slot());
        }
        var npc = pet.store().getComponent(pet.target(), NPCComponent.getComponentType());
        if (npc != null && npc.getRole() == directive.role()) {
            directive.motion().clearPose(pet.target(), npc, pet.store());
        }
    }

    private static boolean hasExpectedMark(Directive directive) {
        var pet = directive.pet();
        var marked = directive.marked();
        int slot = directive.slot();
        var expected = directive.order() == Order.FOLLOW ? pet.player() : null;
        return inStore(pet.target(), pet.store())
                && pet.store().getComponent(pet.target(), MarkedEntitySupport.getComponentType()) == marked
                && slot < marked.getMarkedEntitySlotCount() && FOLLOW_SLOT.equals(marked.getSlotName(slot))
                && !marked.isRebindSlot(slot) && marked.getEntityTargets()[slot] == expected;
    }

    private static boolean inStore(Ref<EntityStore> ref, Store<EntityStore> store) {
        return ref.isValid() && ref.getStore() == store;
    }

    private static void report(Consumer<Message> feedback, String result) {
        feedback.accept(Message.translation(LANG + result));
    }

    private final class SteerPets extends EntityTickingSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return Query.and(NPCComponent.getComponentType(), TransformComponent.getComponentType()); }

        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(com.hypixel.hytale.component.dependency.Order.AFTER, RoleSystems.BehaviourTickSystem.class),
                    new SystemDependency<>(com.hypixel.hytale.component.dependency.Order.BEFORE, AvoidanceSystem.class));
        }

        @Override public void tick(float seconds, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                   CommandBuffer<EntityStore> buffer) {
            var target = chunk.getReferenceTo(index);
            var directive = orders.get(target);
            if (directive == null || !hasExpectedMark(directive) || chunk.getComponent(index, DeathComponent.getComponentType()) != null) return;
            var player = directive.pet().player();
            var npc = chunk.getComponent(index, NPCComponent.getComponentType());
            if (npc.getRole() != directive.role() || npc.getRole().isRoleChangeRequested() || !inStore(player, store)
                    || store.getComponent(player, DeathComponent.getComponentType()) != null) return;
            var owner = store.getComponent(player, TransformComponent.getComponentType());
            if (owner == null || npc.getRole().getActiveMotionController() == null) return;
            var position = chunk.getComponent(index, TransformComponent.getComponentType()).getPosition();
            long now = System.nanoTime();
            if (directive.order() == Order.STAY) {
                directive.motion().stay(target, player, npc, store, position, owner.getPosition(), now);
            } else {
                directive.motion().follow(target, player, npc, store, position, owner.getPosition(),
                        control.petAnimations().petting(player, target), now);
            }
        }
    }

    @Override public void close() {
        pending.clear();
        for (var directive : orders.values()) {
            var pet = directive.pet();
            if (pet.store().isInThread()) {
                withdraw(directive);
                continue;
            }
            try {
                pet.world().execute(() -> withdraw(directive));
            } catch (RejectedExecutionException | SkipSentryException stopping) {
                orders.remove(pet.target(), directive);
            }
        }
    }
}
