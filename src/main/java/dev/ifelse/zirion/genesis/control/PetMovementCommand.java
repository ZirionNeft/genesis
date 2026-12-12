package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.sentry.SkipSentryException;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.command.system.CommandContext;
import com.hypixel.hytale.server.core.command.system.arguments.system.RequiredArg;
import com.hypixel.hytale.server.core.command.system.arguments.types.ArgTypes;
import com.hypixel.hytale.server.core.command.system.basecommands.AbstractPlayerCommand;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import dev.ifelse.zirion.genesis.persistence.StorageRuntime;

import java.util.Locale;
import java.util.Map;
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
    private record Follow(Pet pet, MarkedEntitySupport marked, int slot) {}

    private final NpcControlRuntime control;
    private final Supplier<StorageRuntime> storage;
    private final RequiredArg<String> action = withRequiredArg("action", LANG + "action", ArgTypes.STRING);
    private final Map<Ref<EntityStore>, Object> pending = new ConcurrentHashMap<>();
    private final Map<Ref<EntityStore>, Follow> following = new ConcurrentHashMap<>();

    PetMovementCommand(NpcControlRuntime control, Supplier<StorageRuntime> storage) {
        super("genesispet", LANG + "description");
        this.control = control;
        this.storage = storage;
        requirePermission(PERMISSION);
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
        var old = following.get(target);
        if (marked.getEntityTargets()[slot] != null && (old == null || !hasMark(old))) return false;
        if (order == Order.FOLLOW && old != null && old.pet().equals(pet) && hasMark(old)) return true;
        stopFollowing(target);
        if (order == Order.STAY) return true;

        var follow = new Follow(pet, marked, slot);
        marked.setMarkedEntity(slot, pet.player());
        following.put(target, follow);
        return schedule(follow);
    }

    private boolean schedule(Follow follow) {
        try {
            control.scheduleOnWorld(follow.pet().world(), () -> check(follow), CHECK_MILLIS, TimeUnit.MILLISECONDS);
            return true;
        } catch (RejectedExecutionException | SkipSentryException stopping) {
            withdraw(follow);
            return false;
        }
    }

    private void check(Follow follow) {
        var pet = follow.pet();
        if (following.get(pet.target()) != follow) return;
        if (!current(pet) || !hasMark(follow)) {
            withdraw(follow);
            return;
        }
        schedule(follow);
    }

    private boolean current(Pet pet) {
        var store = pet.store();
        if (!inStore(pet.player(), store) || pet.actor().getReference() != pet.player()
                || !pet.actor().hasPermission(PERMISSION, false) || !inStore(pet.target(), store)) return false;
        var selected = control.activePet(pet.actor(), store);
        var npc = store.getComponent(pet.target(), NPCComponent.getComponentType());
        return selected != null && selected.target() == pet.target() && npc != null && !npc.isReserved()
                && control.isCurrentPet(pet.owner(), pet.target(), store, pet.backend());
    }

    /** Called on the world thread when the controlled projection changes. */
    void invalidate(Ref<EntityStore> target) {
        pending.remove(target);
        stopFollowing(target);
    }

    private void stopFollowing(Ref<EntityStore> target) {
        var follow = following.get(target);
        if (follow != null) withdraw(follow);
    }

    private void withdraw(Follow follow) {
        if (following.remove(follow.pet().target(), follow) && hasMark(follow)) {
            follow.marked().clearMarkedEntity(follow.slot());
        }
    }

    private static boolean hasMark(Follow follow) {
        var pet = follow.pet();
        var marked = follow.marked();
        int slot = follow.slot();
        return inStore(pet.target(), pet.store())
                && pet.store().getComponent(pet.target(), MarkedEntitySupport.getComponentType()) == marked
                && slot < marked.getMarkedEntitySlotCount() && FOLLOW_SLOT.equals(marked.getSlotName(slot))
                && !marked.isRebindSlot(slot) && marked.getEntityTargets()[slot] == pet.player();
    }

    private static boolean inStore(Ref<EntityStore> ref, Store<EntityStore> store) {
        return ref.isValid() && ref.getStore() == store;
    }

    private static void report(Consumer<Message> feedback, String result) {
        feedback.accept(Message.translation(LANG + result));
    }

    @Override public void close() {
        pending.clear();
        for (var follow : following.values()) {
            var pet = follow.pet();
            if (pet.store().isInThread()) {
                withdraw(follow);
                continue;
            }
            try {
                pet.world().execute(() -> withdraw(follow));
            } catch (RejectedExecutionException | SkipSentryException stopping) {
                following.remove(pet.target(), follow);
            }
        }
    }
}
