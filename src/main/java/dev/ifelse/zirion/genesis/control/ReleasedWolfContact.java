package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.logger.HytaleLogger;
import com.hypixel.hytale.math.vector.Transform;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.World;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import com.hypixel.hytale.server.npc.role.support.PositionCache;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Transient NPC focus owned by the NPC's world thread. */
final class ReleasedWolfContact {
    static final String SLOT = "GenesisRetamingActor";
    private static final long FOCUS_NANOS = TimeUnit.SECONDS.toNanos(15);
    private static final long LOOK_AWAY_LIMIT = TimeUnit.SECONDS.toNanos(2);
    static final String ATTACKED = "contacting player hit NPC";
    private static final String LOOKED_AWAY = "player looked away";
    private final ConcurrentHashMap<NpcIdentity, Focus> live = new ConcurrentHashMap<>();
    private final HytaleLogger logger;
    private final NpcControlRuntime control;

    ReleasedWolfContact(HytaleLogger logger, NpcControlRuntime control) {
        this.logger = logger;
        this.control = control;
    }

    private record Focus(NpcIdentity npc, World world, Ref<EntityStore> target, PlayerRef actor,
                         Ref<EntityStore> player, MarkedEntitySupport marked, int slot, Object role, NativeWildFocus wild,
                         double range, long started, long limitNanos, BooleanSupplier current, Attention attention,
                         Consumer<String> ended) {}

    static final class Attention {
        private Long awaySince;
        private Long heldUntil;

        boolean lost(boolean facing, long now) {
            if (facing || (heldUntil != null && now - heldUntil < 0)) {
                awaySince = null;
                return false;
            }
            if (awaySince == null) awaySince = now;
            return now - awaySince >= LOOK_AWAY_LIMIT;
        }

        void holdUntil(long deadline) {
            awaySince = null;
            heldUntil = deadline;
        }
    }

    boolean start(NpcIdentity npc, World world, Store<EntityStore> store, Ref<EntityStore> target, PlayerRef actor,
                  double range, BooleanSupplier current) {
        return start(npc, world, store, target, actor, range, FOCUS_NANOS, current, null, ignored -> {}, false);
    }

    boolean startGameplay(NpcIdentity npc, World world, Store<EntityStore> store, Ref<EntityStore> target, PlayerRef actor,
                          double range, BooleanSupplier current, Consumer<String> ended) {
        return start(npc, world, store, target, actor, range, Long.MAX_VALUE, current, new Attention(), ended, false);
    }

    boolean startWild(NpcIdentity npc, World world, Store<EntityStore> store, Ref<EntityStore> target, PlayerRef actor,
                      double range, BooleanSupplier current, Consumer<String> ended) {
        return start(npc, world, store, target, actor, range, Long.MAX_VALUE, current, new Attention(), ended, true);
    }

    private boolean start(NpcIdentity npc, World world, Store<EntityStore> store, Ref<EntityStore> target, PlayerRef actor,
                          double range, long limitNanos, BooleanSupplier current, Attention attention, Consumer<String> ended,
                          boolean wild) {
        var player = actor.getReference();
        if (!canTarget(store, target, player, range)) return false;
        var entity = store.getComponent(target, NPCComponent.getComponentType());
        if (entity == null || entity.getRole() == null || live.containsKey(npc)
                || live.values().stream().anyMatch(focus -> focus.world() == world && focus.actor() == actor)) return false;
        var marked = wild ? null : store.getComponent(target, MarkedEntitySupport.getComponentType());
        int slot = targetSlot(marked);
        if (!wild && (NpcTamingCatalog.bundled().forControlled(entity.getRoleName()) == null
                || slot < 0 || marked.getEntityTargets()[slot] != null || marked.isRebindSlot(slot))) return false;
        if (wild && !control.prepareFoodContact(target)) return false;
        var lease = wild ? NativeWildFocus.install(entity, player) : null;
        if (wild && lease == null) return false;
        var focus = new Focus(npc, world, target, actor, player, marked, slot, entity.getRole(), lease, range,
                System.nanoTime(), limitNanos, current, attention, ended);
        if (live.putIfAbsent(npc, focus) != null) {
            if (lease != null) lease.reset();
            return false;
        }
        try {
            if (marked != null) marked.setMarkedEntity(slot, player); // This overload does not persist a rebind UUID.
            if (!maintained(focus, store, range)) {
                reset(focus, "activation rejected");
                return false;
            }
            control.scheduleOnWorld(world, () -> tick(focus, store, range), 250, TimeUnit.MILLISECONDS);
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
            if (System.nanoTime() - focus.started() >= focus.limitNanos()) {
                reset(focus, "timeout");
            } else if (!maintained(focus, store, range)) {
                reset(focus, "state changed");
            } else if (focus.attention() != null
                    && focus.attention().lost(control.petAnimations().petting(focus.player(), focus.target())
                            || facing(store, focus.target(), focus.player()), System.nanoTime())) {
                if (focus.wild() != null) {
                    provoke(focus, LOOKED_AWAY);
                } else {
                    reset(focus, LOOKED_AWAY);
                }
            } else {
                control.scheduleOnWorld(focus.world(), () -> tick(focus, store, range), 250, TimeUnit.MILLISECONDS);
            }
        } catch (RuntimeException failure) {
            reset(focus, "check error");
            logger.atWarning().withCause(failure).log("Genesis retaming contact check failed");
        }
    }

    /** The player of a wild taming contact with this animal, or null. World thread. */
    Ref<EntityStore> wildPlayer(Ref<EntityStore> target) {
        for (var focus : live.values()) {
            if (focus.wild() != null && focus.target().equals(target)) return focus.player();
        }
        return null;
    }

    static boolean facing(Store<EntityStore> store, Ref<EntityStore> target, Ref<EntityStore> player) {
        var transform = store.getComponent(target, TransformComponent.getComponentType());
        var look = TargetUtil.getLook(player, store);
        if (transform == null || look == null) return false;
        var position = look.getPosition();
        return facing(transform.getPosition().x() - position.x(), transform.getPosition().z() - position.z(),
                look.getRotation().yaw());
    }

    static boolean facing(double x, double z, float yaw) {
        var direction = Transform.getDirection(0, yaw);
        return x * direction.x() + z * direction.z() >= 0;
    }

    void damaged(NpcIdentity npc, Ref<EntityStore> target, Ref<EntityStore> attacker) {
        var focus = live.get(npc);
        if (focus == null || focus.attention() == null || focus.target() != target) return;
        if (focus.player() == attacker) {
            if (focus.wild() != null) {
                provoke(focus, ATTACKED);
            } else {
                reset(focus, ATTACKED);
            }
        } else if (focus.wild() != null) {
            reset(focus, "NPC damaged");
        }
    }

    void eating(Ref<EntityStore> player, String item, String root, Store<EntityStore> store) {
        for (var focus : live.values()) {
            if (focus.wild() != null && focus.player() == player && focus.target().isValid()
                    && control.eatingTamingFood(store.getComponent(focus.target(), NPCComponent.getComponentType()), item, root)) {
                provoke(focus, ATTACKED);
                return;
            }
        }
    }

    private void provoke(Focus focus, String reason) {
        if (reset(focus, reason)) control.provokeWildPredator(focus.target(), focus.player(), focus.target().getStore());
    }

    static int targetSlot(MarkedEntitySupport marked) {
        return targetSlot(marked, SLOT);
    }

    static int targetSlot(MarkedEntitySupport marked, String name) {
        if (marked == null) return -1;
        for (int slot = 0; slot < marked.getMarkedEntitySlotCount(); slot++) {
            if (name.equals(marked.getSlotName(slot))) return slot;
        }
        return -1;
    }

    boolean active(NpcIdentity npc, PlayerRef actor) {
        var focus = live.get(npc);
        if (focus == null || focus.actor() != actor || !focus.target().isValid()) return false;
        return maintained(focus, focus.target().getStore(), focus.range());
    }

    void holdAttention(NpcIdentity npc, PlayerRef actor, long deadline) {
        var focus = live.get(npc);
        if (focus != null && focus.actor() == actor && focus.attention() != null) focus.attention().holdUntil(deadline);
    }

    static boolean canTarget(Store<EntityStore> store, Ref<EntityStore> target, Ref<EntityStore> player, double range) {
        return canReach(store, target, player, range) && TargetUtil.getTargetEntity(player, (float) range, store) == target;
    }

    static boolean canReach(Store<EntityStore> store, Ref<EntityStore> target, Ref<EntityStore> player, double range) {
        return target != null && target.isValid() && target.getStore() == store && player != null && player.isValid()
                && player.getStore() == store && withinRange(store, target, player, range)
                && visible(store, target, player);
    }

    static double distance(Store<EntityStore> store, Ref<EntityStore> target, Ref<EntityStore> player) {
        return Math.sqrt(distanceSquared(store, target, player));
    }

    static double distanceSquared(Store<EntityStore> store, Ref<EntityStore> target, Ref<EntityStore> player) {
        var a = store.getComponent(target, TransformComponent.getComponentType());
        var b = store.getComponent(player, TransformComponent.getComponentType());
        return a == null || b == null ? Double.NaN : a.getPosition().distanceSquared(b.getPosition());
    }

    private static boolean maintained(Focus focus, Store<EntityStore> store, double range) {
        if (!focus.target().isValid() || focus.actor().getReference() != focus.player() || !focus.player().isValid()
                || store.getComponent(focus.player(), DeathComponent.getComponentType()) != null
                || store.getComponent(focus.target(), DeathComponent.getComponentType()) != null
                || !withinRange(store, focus.target(), focus.player(), range)
                || !visible(store, focus.target(), focus.player())) return false;
        var npc = store.getComponent(focus.target(), NPCComponent.getComponentType());
        return npc != null && npc.getRole() == focus.role() && (focus.wild() != null
                 ? focus.wild().current() && PredatorFoodCue.canHoldFocus(focus.target(), store)
                : store.getComponent(focus.target(), MarkedEntitySupport.getComponentType()) == focus.marked() && stillMarked(focus))
                && focus.current().getAsBoolean();
    }

    private static boolean withinRange(Store<EntityStore> store, Ref<EntityStore> target, Ref<EntityStore> player, double range) {
        return distanceSquared(store, target, player) <= range * range;
    }

    static boolean visible(Store<EntityStore> store, Ref<EntityStore> target, Ref<EntityStore> player) {
        var sight = store.getComponent(target, PositionCache.getComponentType());
        return sight != null && sight.hasLineOfSight(target, player, store);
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
            if (focus.target().getStore().isInThread()) {
                reset(focus, "shutdown");
            } else if (focus.world().isAlive()) {
                focus.world().execute(() -> reset(focus, "shutdown"));
            }
        }
    }

    private static boolean stillMarked(Focus focus) {
        var targets = focus.marked().getEntityTargets();
        return focus.slot() < targets.length && SLOT.equals(focus.marked().getSlotName(focus.slot()))
                && targets[focus.slot()] == focus.player() && !focus.marked().isRebindSlot(focus.slot());
    }

    private boolean reset(Focus focus, String reason) {
        if (!live.remove(focus.npc(), focus)) return false;
        try {
            if (focus.wild() != null) {
                focus.wild().reset();
            } else if (stillMarked(focus)) {
                focus.marked().clearMarkedEntity(focus.slot());
            }
            var store = focus.target().getStore();
            control.offerFood().withdraw(focus.target(), store);
            ContactReactions.clearStatus(focus.target(), store);
            PredatorFoodCue.clearSleepStatus(focus.target(), store);
            logger.atInfo().log("Genesis contact RESET (%s)", reason);
        } finally {
            focus.ended().accept(reason);
        }
        return true;
    }
}
