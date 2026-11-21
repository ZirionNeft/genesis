package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import com.hypixel.hytale.server.npc.entities.NPCEntity;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import dev.ifelse.zirion.genesis.persistence.taming.ControlRoleBinding;
import org.joml.Vector3d;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** A bounded, transient head-motion target in an existing Genesis role. Owned by the NPC's world thread. */
final class ReleasedWolfContact {
    static final String SLOT = "GenesisRetamingActor";
    private static final long FOCUS_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final long LOOK_AWAY_LIMIT = TimeUnit.SECONDS.toNanos(2);
    static final String ATTACKED = "contacting player hit NPC";
    private final ConcurrentHashMap<NpcIdentity, Focus> live = new ConcurrentHashMap<>();
    private final HytaleLogger logger;

    ReleasedWolfContact(HytaleLogger logger) { this.logger = logger; }

    private record Focus(NpcIdentity npc, World world, Ref<EntityStore> target, PlayerRef actor,
                         Ref<EntityStore> player, MarkedEntitySupport marked, int slot, Object role,
                         double range, long started, long limitNanos, BooleanSupplier current, Attention attention,
                         Consumer<String> ended) {}

    static final class Attention {
        private Long awaySince;

        boolean lost(boolean facing, long now) {
            if (facing) {
                awaySince = null;
                return false;
            }
            if (awaySince == null) awaySince = now;
            return now - awaySince >= LOOK_AWAY_LIMIT;
        }
    }

    boolean start(NpcIdentity npc, World world, Store<EntityStore> store, Ref<EntityStore> target, PlayerRef actor,
                  double range, BooleanSupplier current) {
        return start(npc, world, store, target, actor, range, FOCUS_NANOS, current, null, ignored -> {});
    }

    boolean startGameplay(NpcIdentity npc, World world, Store<EntityStore> store, Ref<EntityStore> target, PlayerRef actor,
                          double range, BooleanSupplier current, Consumer<String> ended) {
        return start(npc, world, store, target, actor, range, Long.MAX_VALUE, current, new Attention(), ended);
    }

    private boolean start(NpcIdentity npc, World world, Store<EntityStore> store, Ref<EntityStore> target, PlayerRef actor,
                          double range, long limitNanos, BooleanSupplier current, Attention attention, Consumer<String> ended) {
        var player = actor.getReference();
        if (target == null || !target.isValid() || target.getStore() != store || player == null || !player.isValid()
                || !withinRange(store, target, player, range)
                || TargetUtil.getTargetEntity(player, (float) range, store) != target
                || !visible(store, target, player)) return false;
        var entity = store.getComponent(target, NPCEntity.getComponentType());
        var marked = store.getComponent(target, MarkedEntitySupport.getComponentType());
        if (entity == null || !ControlRoleBinding.WOLF_BLACK.controlled().equals(entity.getRoleName())
                || entity.getRole() == null || marked == null) return false;
        int slot = targetSlot(marked);
        if (slot < 0 || marked.getEntityTargets()[slot] != null
                || marked.isRebindSlot(slot) || live.values().stream().anyMatch(focus -> focus.world() == world && focus.actor() == actor))
            return false;
        var focus = new Focus(npc, world, target, actor, player, marked, slot, entity.getRole(), range, System.nanoTime(), limitNanos, current, attention, ended);
        if (live.putIfAbsent(npc, focus) != null) return false;
        try {
            marked.setMarkedEntity(slot, player); // This overload does not persist a rebind UUID.
            if (!maintained(focus, store, range)) {
                reset(focus, "activation rejected");
                return false;
            }
            world.scheduleAfter(() -> tick(focus, store, range), 250, TimeUnit.MILLISECONDS);
            logger.atInfo().log("Genesis retaming contact STARTED");
            return true;
        } catch (RuntimeException failure) {
            reset(focus, "activation error");
            throw failure;
        }
    }

    private void tick(Focus focus, Store<EntityStore> store, double range) {
        if (live.get(focus.npc()) != focus) return;
        try {
            if (System.nanoTime() - focus.started() >= focus.limitNanos()) reset(focus, "timeout");
            else if (!maintained(focus, store, range)) reset(focus, "state changed");
            else if (focus.attention() != null && focus.attention().lost(facing(store, focus), System.nanoTime()))
                reset(focus, "player looked away");
            else focus.world().scheduleAfter(() -> tick(focus, store, range), 250, TimeUnit.MILLISECONDS);
        } catch (RuntimeException failure) {
            reset(focus, "check error");
            logger.atWarning().withCause(failure).log("Genesis retaming contact check failed");
        }
    }

    private static boolean facing(Store<EntityStore> store, Focus focus) {
        var transform = store.getComponent(focus.target(), TransformComponent.getComponentType());
        var look = TargetUtil.getLook(focus.player(), store);
        return transform != null && look != null && new Vector3d(transform.getPosition()).add(0, 0.5, 0)
                .sub(look.getPosition()).dot(look.getDirection()) >= 0;
    }

    void attacked(NpcIdentity npc, Ref<EntityStore> target, Ref<EntityStore> attacker) {
        var focus = live.get(npc);
        if (focus != null && focus.attention() != null && focus.target() == target && focus.player() == attacker)
            reset(focus, ATTACKED);
    }

    static int targetSlot(MarkedEntitySupport marked) {
        if (marked == null) return -1;
        for (int slot = 0; slot < marked.getMarkedEntitySlotCount(); slot++) {
            if (SLOT.equals(marked.getSlotName(slot))) return slot;
        }
        return -1;
    }

    boolean active(NpcIdentity npc, PlayerRef actor) {
        var focus = live.get(npc);
        if (focus == null || focus.actor() != actor || !focus.target().isValid()) return false;
        return maintained(focus, focus.target().getStore(), focus.range());
    }

    static double distance(Store<EntityStore> store, Ref<EntityStore> target, Ref<EntityStore> player) {
        var a = store.getComponent(target, TransformComponent.getComponentType());
        var b = store.getComponent(player, TransformComponent.getComponentType());
        return a == null || b == null ? Double.NaN : a.getPosition().distance(b.getPosition());
    }

    private static boolean maintained(Focus focus, Store<EntityStore> store, double range) {
        if (!focus.target().isValid() || focus.actor().getReference() != focus.player() || !focus.player().isValid()
                || !withinRange(store, focus.target(), focus.player(), range)
                || !visible(store, focus.target(), focus.player())) return false;
        var npc = store.getComponent(focus.target(), NPCEntity.getComponentType());
        var marked = store.getComponent(focus.target(), MarkedEntitySupport.getComponentType());
        return npc != null && npc.getRole() == focus.role() && marked == focus.marked()
                && stillMarked(focus) && focus.current().getAsBoolean();
    }

    private static boolean withinRange(Store<EntityStore> store, Ref<EntityStore> target, Ref<EntityStore> player, double range) {
        var a = store.getComponent(target, TransformComponent.getComponentType());
        var b = store.getComponent(player, TransformComponent.getComponentType());
        return a != null && b != null && a.getPosition().distanceSquared(b.getPosition()) <= range * range;
    }

    private static boolean visible(Store<EntityStore> store, Ref<EntityStore> target, Ref<EntityStore> player) {
        var transform = store.getComponent(target, TransformComponent.getComponentType());
        var look = TargetUtil.getLook(player, store);
        if (transform == null || look == null) return false;
        var origin = look.getPosition();
        var direction = new Vector3d(transform.getPosition()).add(0, 0.5, 0).sub(origin);
        double length = direction.length();
        if (!Double.isFinite(length)) return false;
        if (length == 0) return true;
        direction.div(length);
        return TargetUtil.getTargetLocation(store.getExternalData().getWorld(), block -> block != 0,
                origin.x(), origin.y(), origin.z(), direction.x(), direction.y(), direction.z(), length) == null;
    }

    boolean cancel(PlayerRef actor, World world) {
        return live.values().stream().filter(focus -> focus.actor() == actor && focus.world() == world).findFirst()
                .map(focus -> reset(focus, "cancelled")).orElse(false);
    }

    void invalidate(NpcIdentity npc, Ref<EntityStore> target, String reason) {
        var focus = live.get(npc);
        if (focus != null && focus.target() == target) reset(focus, reason);
    }

    void shutdown() {
        for (var focus : live.values()) {
            if (focus.target().getStore().isInThread()) reset(focus, "shutdown");
            else if (focus.world().isAlive()) focus.world().execute(() -> reset(focus, "shutdown"));
        }
    }

    private static boolean stillMarked(Focus focus) {
        var targets = focus.marked().getEntityTargets();
        return focus.slot() < targets.length && SLOT.equals(focus.marked().getSlotName(focus.slot()))
                && targets[focus.slot()] == focus.player() && !focus.marked().isRebindSlot(focus.slot());
    }

    private boolean reset(Focus focus, String reason) {
        if (!live.remove(focus.npc(), focus)) return false;
        if (stillMarked(focus)) focus.marked().clearMarkedEntity(focus.slot());
        logger.atInfo().log("Genesis retaming contact RESET (%s)", reason);
        focus.ended().accept(reason);
        return true;
    }
}
