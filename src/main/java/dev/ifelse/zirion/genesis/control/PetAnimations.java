package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.AddReason;
import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.RemoveReason;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.EntityEventSystem;
import com.hypixel.hytale.component.system.RefSystem;
import com.hypixel.hytale.logger.sentry.SkipSentryException;
import com.hypixel.hytale.protocol.AnimationSlot;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.asset.type.itemanimation.config.ItemPlayerAnimations;
import com.hypixel.hytale.server.core.entity.AnimationUtils;
import com.hypixel.hytale.server.core.entity.movement.MovementStatesComponent;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.modules.entity.component.PreventEmotes;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.interaction.InteractionModule;
import com.hypixel.hytale.server.core.modules.interaction.event.InteractionChainStartEvent;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import com.hypixel.hytale.server.core.util.NotificationUtil;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;
import org.joml.Vector3d;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;

/** Low clips play from an animation set rather than registering more emote-wheel entries. */
final class PetAnimations implements AutoCloseable {
    static final String LOOP_EMOTE = "Genesis_Pet_Loop";
    private static final String ANIMATION_SET = "Genesis_Pet";
    private static final String PLAYER_RIG = "Characters/Player.blockymodel";
    private static final long KNEEL_NANOS = TimeUnit.MILLISECONDS.toNanos(3700);
    private static final long PET_CYCLE_NANOS = TimeUnit.MILLISECONDS.toNanos(1800);
    private static final long CHECK_MILLIS = 100;
    private static final double MAX_PLAYER_DRIFT_SQUARED = 0.01;

    private record Pose(Store<EntityStore> store, Ref<EntityStore> target, Vector3d origin, long started, boolean looping) {}
    private static final class Care {
        final PlayerRef actor;
        final Ref<EntityStore> target;
        final GenesisNpcControl owner;
        final NpcControlRuntime.PetCare admission;
        final boolean standing;
        int nextCredit = 1;
        long due = System.nanoTime() + PET_CYCLE_NANOS;
        boolean committing;

        Care(PlayerRef actor, Ref<EntityStore> target, GenesisNpcControl owner, NpcControlRuntime.PetCare admission, boolean standing) {
            this.actor = actor;
            this.target = target;
            this.owner = owner;
            this.admission = admission;
            this.standing = standing;
        }
    }

    private final NpcControlRuntime control;
    private final Map<Ref<EntityStore>, Pose> poses = new ConcurrentHashMap<>();
    private final Map<Ref<EntityStore>, Object> pendingTouches = new ConcurrentHashMap<>();
    private final Map<Ref<EntityStore>, Care> caring = new ConcurrentHashMap<>();

    PetAnimations(NpcControlRuntime control) {
        this.control = control;
    }

    void install(JavaPlugin plugin) {
        var registry = plugin.getEntityStoreRegistry();
        registry.registerSystem(new PlayerRemoval());
        registry.registerSystem(new ActionStart());
    }

    boolean active(Ref<EntityStore> player) {
        return poses.containsKey(player) || pendingTouches.containsKey(player) || caring.containsKey(player);
    }

    /** Returns true when the wheel action was handled as a pet interaction. */
    boolean tryOwnedTouch(PlayerRef actor, Ref<EntityStore> player, Store<EntityStore> store, Runnable denied) {
        double range = control.contactRange();
        var target = range > 0 ? TargetUtil.getTargetEntity(player, (float) range, store) : null;
        return tryOwnedTouch(actor, player, store, target, denied);
    }

    boolean tryOwnedTouch(PlayerRef actor, Ref<EntityStore> player, Store<EntityStore> store, Ref<EntityStore> target, Runnable denied) {
        if (pendingTouches.containsKey(player)) return true;
        var owner = control.projectedPet(target, store);
        if (owner == null) return false;
        stop(player, store);
        if (!owner.owner().equals(actor.getUuid())) {
            denied.run();
            return true;
        }

        var touch = new Object();
        pendingTouches.put(player, touch);
        // Successful verification completes on this world thread; rejected world tasks only discard the token.
        control.verifyPetOwner(owner, target, store).whenComplete((allowed, failure) -> {
            if (!pendingTouches.remove(player, touch) || failure != null) return;
            if (!inStore(player, store) || actor.getReference() != player
                    || store.getComponent(player, PlayerRef.getComponentType()) != actor
                    || store.getComponent(player, DeathComponent.getComponentType()) != null
                    || store.getComponent(player, PreventEmotes.getComponentType()) != null) return;
            double currentRange = control.contactRange();
            if (!allowed || currentRange <= 0 || !ReleasedWolfContact.canTarget(store, target, player, currentRange)
                    || store.getComponent(target, DeathComponent.getComponentType()) != null) {
                denied.run();
                return;
            }
            playTouch(player, target, store);
        });
        return true;
    }

    void playTouch(Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store) {
        if (!playKneel(player, target, store, false)) {
            AnimationUtils.playAnimation(player, AnimationSlot.Emote, ContactReactions.playerEmote(ActionId.GENTLE_TOUCH), true, store);
        }
    }

    void playLoop(PlayerRef actor, Ref<EntityStore> player, Store<EntityStore> store) {
        var old = poses.get(player);
        boolean wasCaring = caring.containsKey(player);
        stop(player, store);
        if (wasCaring || old != null && old.looping()) return;

        double range = control.contactRange();
        var target = range > 0 ? TargetUtil.getTargetVisibleEntity(player, (float) range, NPCComponent.getComponentType(), store) : null;
        var owner = control.projectedPet(target, store);
        if (owner == null || !owner.owner().equals(actor.getUuid())) {
            startLoop(player, target, store);
            return;
        }
        var pending = new Object();
        pendingTouches.put(player, pending);
        control.preparePetCare(owner, target, store).whenCompleteAsync((prepared, failure) -> {
            if (!pendingTouches.remove(player, pending) || !canKeepPetting(actor, player, target, store)) return;
            if (failure != null || prepared.isEmpty()) {
                tell(actor, Message.translation("server.genesis.emote.unavailable"));
                return;
            }
            var admission = prepared.orElseThrow();
            if (!control.isCurrentPet(owner, target, store, admission.backend())) return;
            var remaining = admission.start().cooldown();
            if (!remaining.isZero()) {
                tell(actor, Message.translation("server.genesis.emote.petCooldown").param("seconds", remaining.toSeconds()
                        + (remaining.getNano() == 0 ? 0 : 1)));
                return;
            }
            var care = new Care(actor, target, owner, admission, startLoop(player, target, store));
            caring.put(player, care);
            scheduleCareCheck(player, care, store);
        }, store.getExternalData().getWorld());
    }

    /** True when the loop uses the standing Emote slot. */
    private boolean startLoop(Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store) {
        if (playKneel(player, target, store, true)) return false;
        AnimationUtils.playAnimation(player, AnimationSlot.Emote, LOOP_EMOTE, true, store);
        return true;
    }

    private boolean canKeepPetting(PlayerRef actor, Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store) {
        double range = control.contactRange();
        return actor.getReference() == player && inStore(player, store) && canKneel(player, store)
                && !playingItemAction(player, store) && range > 0
                && ReleasedWolfContact.canTarget(store, target, player, range)
                && store.getComponent(target, DeathComponent.getComponentType()) == null;
    }

    private void scheduleCareCheck(Ref<EntityStore> player, Care care, Store<EntityStore> store) {
        try {
            control.scheduleOnWorld(store.getExternalData().getWorld(), () -> checkCare(player, care, store),
                    CHECK_MILLIS, TimeUnit.MILLISECONDS);
        } catch (SkipSentryException | RejectedExecutionException stopping) {
            if (caring.get(player) == care) stop(player, store);
        }
    }

    private void checkCare(Ref<EntityStore> player, Care care, Store<EntityStore> store) {
        if (caring.get(player) != care) return;
        if (!canKeepPetting(care.actor, player, care.target, store)
                || !control.isCurrentPet(care.owner, care.target, store, care.admission.backend())) {
            stop(player, store);
            return;
        }
        if (!care.committing && System.nanoTime() - care.due >= 0) credit(player, care, store);
        scheduleCareCheck(player, care, store);
    }

    private void credit(Ref<EntityStore> player, Care care, Store<EntityStore> store) {
        care.committing = true;
        care.admission.backend().useGentlePlay(repo -> repo.credit(care.admission.start().session(), care.nextCredit))
                .whenCompleteAsync((credited, failure) -> {
                    if (caring.get(player) != care) return;
                    if (failure != null || credited.isEmpty()) {
                        stop(player, store);
                        tell(care.actor, Message.translation("server.genesis.emote.unavailable"));
                        return;
                    }
                    var progress = credited.orElseThrow();
                    tell(care.actor, Message.translation("server.genesis.emote.petProgress")
                            .param("comfort", progress.comfort()).param("bond", progress.bond()));
                    if (progress.finished()) {
                        stop(player, store);
                        return;
                    }
                    care.nextCredit++;
                    care.due = System.nanoTime() + PET_CYCLE_NANOS;
                    care.committing = false;
                }, store.getExternalData().getWorld());
    }

    private static void tell(PlayerRef actor, Message message) {
        if (actor.isValid()) NotificationUtil.sendNotification(actor.getPacketHandler(), message);
    }

    private boolean playKneel(Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store, boolean looping) {
        if (!canKneel(player, store) || playingItemAction(player, store)) return false;
        var playerTransform = store.getComponent(player, TransformComponent.getComponentType());
        if (playerTransform == null) return false;
        var origin = new Vector3d(playerTransform.getPosition());
        if (!lowTarget(player, target, origin, store)) return false;

        var animation = looping ? "Genesis_Pet_Kneel_Loop" : "Genesis_Pet_Kneel";
        var asset = ItemPlayerAnimations.getAssetMap().getAsset(ANIMATION_SET);
        if (asset == null || !asset.getAnimations().containsKey(animation)) return false;

        AnimationUtils.stopAnimation(player, AnimationSlot.Emote, true, store);
        AnimationUtils.playAnimation(player, AnimationSlot.Action, ANIMATION_SET, animation, true, store);
        var pose = new Pose(store, target, origin, System.nanoTime(), looping);
        poses.put(player, pose);
        scheduleCheck(player, pose);
        return true;
    }

    private void scheduleCheck(Ref<EntityStore> player, Pose pose) {
        try {
            control.scheduleOnWorld(pose.store().getExternalData().getWorld(),
                    () -> check(player, pose), CHECK_MILLIS, TimeUnit.MILLISECONDS);
        } catch (SkipSentryException | RejectedExecutionException stopping) {
            if (poses.remove(player, pose)) clear(player, pose.store());
        }
    }

    private void check(Ref<EntityStore> player, Pose pose) {
        if (poses.get(player) != pose) return;
        var store = pose.store();
        if (!inStore(player, store)) {
            poses.remove(player, pose);
            return;
        }
        var transform = store.getComponent(player, TransformComponent.getComponentType());
        if (!canKneel(player, store) || playingItemAction(player, store) || transform == null
                || transform.getPosition().distanceSquared(pose.origin()) > MAX_PLAYER_DRIFT_SQUARED
                || !lowTarget(player, pose.target(), transform.getPosition(), store)
                || (!pose.looping() && System.nanoTime() - pose.started() >= KNEEL_NANOS)) {
            stop(player, store);
            return;
        }
        scheduleCheck(player, pose);
    }

    void stop(Ref<EntityStore> player, Store<EntityStore> store) {
        pendingTouches.remove(player);
        var care = caring.remove(player);
        if (care != null && care.standing && inStore(player, store)) {
            AnimationUtils.stopAnimation(player, AnimationSlot.Emote, true, store);
        }
        var pose = poses.get(player);
        if (pose != null && pose.store() == store && poses.remove(player, pose)) clear(player, store);
    }

    private static void clear(Ref<EntityStore> player, Store<EntityStore> store) {
        // A newly started item interaction already owns Action.
        if (inStore(player, store) && !playingItemAction(player, store)) {
            AnimationUtils.stopAnimation(player, AnimationSlot.Action, true, store);
        }
    }

    private static boolean playingItemAction(Ref<EntityStore> player, Store<EntityStore> store) {
        var manager = store.getComponent(player, InteractionModule.get().getInteractionManagerComponent());
        return manager != null && !manager.getChains().isEmpty();
    }

    private boolean lowTarget(Ref<EntityStore> player, Ref<EntityStore> target, Vector3d playerPosition, Store<EntityStore> store) {
        if (!inStore(target, store) || store.getComponent(target, NPCComponent.getComponentType()) == null
                || store.getComponent(target, DeathComponent.getComponentType()) != null) return false;
        double range = control.contactRange();
        var model = store.getComponent(target, ModelComponent.getComponentType());
        var transform = store.getComponent(target, TransformComponent.getComponentType());
        if (model == null || model.getModel() == null || transform == null || range <= 0) return false;
        var targetPosition = transform.getPosition();
        float eyeHeight = model.getModel().getEyeHeight();
        float relativeHeight = (float) (targetPosition.y - playerPosition.y + eyeHeight);
        return ContactReactions.petHeight(eyeHeight) == ContactReactions.PetHeight.LOW
                && ContactReactions.petHeight(relativeHeight) == ContactReactions.PetHeight.LOW
                && targetPosition.distanceSquared(playerPosition) <= range * range
                && ReleasedWolfContact.visible(store, target, player);
    }

    private static boolean canKneel(Ref<EntityStore> player, Store<EntityStore> store) {
        var model = store.getComponent(player, ModelComponent.getComponentType());
        var movementComponent = store.getComponent(player, MovementStatesComponent.getComponentType());
        var movement = movementComponent == null ? null : movementComponent.getMovementStates();
        return model != null && model.getModel() != null && PLAYER_RIG.equals(model.getModel().getModel())
                && movement != null && movement.onGround && movement.horizontalIdle && !movement.crouching
                && !movement.forcedCrouching && !movement.inFluid && !movement.sitting && !movement.sleeping
                && !movement.mounting && !movement.passenger
                && store.getComponent(player, PreventEmotes.getComponentType()) == null
                && store.getComponent(player, DeathComponent.getComponentType()) == null;
    }

    private static boolean inStore(Ref<EntityStore> ref, Store<EntityStore> store) {
        return ref != null && ref.isValid() && ref.getStore() == store;
    }

    private final class PlayerRemoval extends RefSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return PlayerRef.getComponentType(); }

        @Override public void onEntityAdded(Ref<EntityStore> ref, AddReason reason, Store<EntityStore> store,
                                            CommandBuffer<EntityStore> buffer) {}

        @Override public void onEntityRemove(Ref<EntityStore> ref, RemoveReason reason, Store<EntityStore> store,
                                             CommandBuffer<EntityStore> buffer) {
            pendingTouches.remove(ref);
            poses.remove(ref);
            caring.remove(ref);
        }
    }

    private final class ActionStart extends EntityEventSystem<EntityStore, InteractionChainStartEvent> {
        ActionStart() { super(InteractionChainStartEvent.class); }

        @Override public Query<EntityStore> getQuery() { return PlayerRef.getComponentType(); }

        @Override public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                     CommandBuffer<EntityStore> buffer, InteractionChainStartEvent event) {
            if (!event.isCancelled()) stop(chunk.getReferenceTo(index), store);
        }
    }

    @Override public void close() {
        pendingTouches.clear();
        caring.forEach((player, care) -> {
            if (!caring.remove(player, care) || !care.standing || !player.isValid()) return;
            var store = player.getStore();
            try {
                store.getExternalData().getWorld().execute(() -> {
                    if (inStore(player, store)) AnimationUtils.stopAnimation(player, AnimationSlot.Emote, true, store);
                });
            } catch (SkipSentryException | RejectedExecutionException stopping) {
                // A stopped world has no client animation to clear.
            }
        });
        poses.forEach((player, pose) -> {
            if (!poses.remove(player, pose) || !inStore(player, pose.store())) return;
            try {
                pose.store().getExternalData().getWorld().execute(() -> clear(player, pose.store()));
            } catch (SkipSentryException | RejectedExecutionException stopping) {
                // A stopped world has no client animation to clear.
            }
        });
    }
}
