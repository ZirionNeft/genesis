package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.AddReason;
import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.RemoveReason;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.SystemGroup;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.Order;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.EntityEventSystem;
import com.hypixel.hytale.component.system.RefSystem;
import com.hypixel.hytale.component.system.tick.EntityTickingSystem;
import com.hypixel.hytale.logger.sentry.SkipSentryException;
import com.hypixel.hytale.protocol.AnimationSlot;
import com.hypixel.hytale.protocol.ApplyLookType;
import com.hypixel.hytale.protocol.ClientCameraView;
import com.hypixel.hytale.protocol.ComponentUpdate;
import com.hypixel.hytale.protocol.Direction;
import com.hypixel.hytale.protocol.EntityUpdate;
import com.hypixel.hytale.protocol.ModelTransform;
import com.hypixel.hytale.protocol.PositionDistanceOffsetType;
import com.hypixel.hytale.protocol.RotationType;
import com.hypixel.hytale.protocol.ServerCameraSettings;
import com.hypixel.hytale.protocol.TransformUpdate;
import com.hypixel.hytale.protocol.packets.camera.SetServerCamera;
import com.hypixel.hytale.protocol.packets.entities.EntityUpdates;
import com.hypixel.hytale.server.core.Message;
import com.hypixel.hytale.server.core.asset.type.itemanimation.config.ItemPlayerAnimations;
import com.hypixel.hytale.server.core.entity.AnimationUtils;
import com.hypixel.hytale.server.core.entity.movement.MovementStatesComponent;
import com.hypixel.hytale.server.core.modules.entity.component.HeadRotation;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.modules.entity.component.PreventEmotes;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.entity.damage.Damage;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageEventSystem;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageModule;
import com.hypixel.hytale.server.core.modules.entity.damage.DamageSystems;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.modules.entity.player.PlayerInput;
import com.hypixel.hytale.server.core.modules.entity.player.PlayerSystems;
import com.hypixel.hytale.server.core.modules.entity.teleport.PendingTeleport;
import com.hypixel.hytale.server.core.modules.entity.tracker.NetworkId;
import com.hypixel.hytale.server.core.modules.interaction.InteractionModule;
import com.hypixel.hytale.server.core.modules.interaction.event.InteractionChainStartEvent;
import com.hypixel.hytale.server.core.plugin.JavaPlugin;
import com.hypixel.hytale.server.core.universe.PlayerRef;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.core.util.TargetUtil;
import com.hypixel.hytale.server.core.util.NotificationUtil;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import com.hypixel.hytale.server.npc.systems.AvoidanceSystem;
import com.hypixel.hytale.server.npc.systems.RoleSystems;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;
import org.joml.Vector3d;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/** Low clips play from an animation set rather than registering more emote-wheel entries. */
final class PetAnimations implements AutoCloseable {
    static final String LOOP_EMOTE = "Genesis_Pet_Loop";
    private static final String ANIMATION_SET = "Genesis_Pet";
    private static final String PLAYER_RIG = "Characters/Player.blockymodel";
    private static final long KNEEL_NANOS = TimeUnit.MILLISECONDS.toNanos(3700);
    private static final long STANDING_NANOS = TimeUnit.SECONDS.toNanos(2);
    private static final long PET_CYCLE_NANOS = TimeUnit.MILLISECONDS.toNanos(1800);
    private static final long WILD_PET_NANOS = TimeUnit.MILLISECONDS.toNanos(3600);
    private static final long WILD_CHECK_MILLIS = 500;
    private static final long CHECK_MILLIS = 100;
    private static final double MAX_PLAYER_DRIFT_SQUARED = 0.01;

    private record Pose(Store<EntityStore> store, Ref<EntityStore> target, Vector3d origin, long started, long duration,
                        AnimationSlot slot, boolean petting, boolean looping, BooleanSupplier willing, BodyFacing facing) {}

    private static final class BodyFacing {
        final Direction locked;
        Direction requested;
        boolean orbit;

        BodyFacing(TransformComponent transform, Direction initial) {
            var current = bodyDirection(transform);
            locked = initial == null ? current : initial;
            if (!locked.equals(current)) requested = current;
        }
    }

    private static final class Care {
        final PlayerRef actor;
        final Ref<EntityStore> target;
        final GenesisNpcControl owner;
        final NpcControlRuntime.PetCare admission;
        int nextCredit = 1;
        long due = System.nanoTime() + PET_CYCLE_NANOS;
        boolean committing;

        Care(PlayerRef actor, Ref<EntityStore> target, GenesisNpcControl owner, NpcControlRuntime.PetCare admission) {
            this.actor = actor;
            this.target = target;
            this.owner = owner;
            this.admission = admission;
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
        registry.registerSystem(new PlayerDamage());
        registry.registerSystem(new LockBodyFacing());
        registry.registerSystem(new PetApproach());
        registry.registerSystem(new PetHandAppearance(this));
    }

    boolean active(Ref<EntityStore> player) {
        return poses.containsKey(player) || pendingTouches.containsKey(player) || caring.containsKey(player);
    }

    /** Returns true when the wheel action was handled as a pet interaction. */
    boolean tryOwnedTouch(PlayerRef actor, Ref<EntityStore> player, Store<EntityStore> store, Ref<EntityStore> selected, Runnable denied) {
        if (pendingTouches.containsKey(player)) return true;
        double range = control.contactRange();
        var target = selected != null ? selected : range > 0 ? TargetUtil.getTargetEntity(player, (float) range, store) : null;
        var owner = control.projectedPet(target, store);
        if (owner == null) return false;
        stop(player, store);
        if (!owner.owner().equals(actor.getUuid())) {
            denied.run();
            return true;
        }

        var facing = captureFacing(player, store);
        var touch = new Object();
        pendingTouches.put(player, touch);
        // Successful verification completes on this world thread; rejected world tasks only discard the token.
        control.verifyPetOwner(owner, target, store).whenComplete((allowed, failure) -> {
            if (!pendingTouches.remove(player, touch) || failure != null) return;
            if (!inStore(player, store) || actor.getReference() != player
                    || store.getComponent(player, PlayerRef.getComponentType()) != actor
                    || !canPetSafely(player, store)) return;
            double currentRange = control.contactRange();
            if (!allowed || currentRange <= 0 || !ReleasedWolfContact.canTarget(store, target, player, currentRange)
                    || store.getComponent(target, DeathComponent.getComponentType()) != null) {
                denied.run();
                return;
            }
            playTouch(player, target, store, facing);
        });
        return true;
    }

    long playTouch(Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store, Direction facing) {
        var pose = startPose(player, target, store, false, null, facing);
        return pose == null ? 0 : pose.duration();
    }

    void playLoop(PlayerRef actor, Ref<EntityStore> player, Store<EntityStore> store, RetamingGameplay game, Ref<EntityStore> selected) {
        var old = poses.get(player);
        boolean wasCaring = caring.containsKey(player);
        stop(player, store);
        if (wasCaring || old != null && old.looping()) return;

        double range = control.contactRange();
        if (range <= 0) return;
        var target = selected != null ? selected
                : TargetUtil.getTargetVisibleEntity(player, (float) range, NPCComponent.getComponentType(), store);
        if (!canStartLoop(actor, player, target, store, range)) return;
        var owner = control.projectedPet(target, store);
        if (owner == null) {
            BooleanSupplier willing = () -> game.wantsTouch(actor, player, target, store);
            if (!willing.getAsBoolean() || startPose(player, target, store, true, willing, null) == null) {
                tell(actor, Message.translation("server.genesis.emote.petDeclined"));
            }
            return;
        }
        startCare(actor, player, target, store, owner);
    }

    private void startCare(PlayerRef actor, Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store,
                           GenesisNpcControl owner) {
        if (!owner.owner().equals(actor.getUuid())) {
            tell(actor, Message.translation("server.genesis.emote.unavailable"));
            return;
        }
        var facing = captureFacing(player, store);
        var pending = new Object();
        pendingTouches.put(player, pending);
        control.preparePetCare(owner, target, store).whenCompleteAsync((prepared, failure) -> {
            if (!pendingTouches.remove(player, pending) || !canStartLoop(actor, player, target, store, control.contactRange())) return;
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
            if (startPose(player, target, store, true, null, facing) == null) return;
            var care = new Care(actor, target, owner, admission);
            caring.put(player, care);
            scheduleCareCheck(player, care, store);
        }, store.getExternalData().getWorld());
    }

    private boolean canStartLoop(PlayerRef actor, Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store,
                                 double range) {
        return target != null && canKeepPetting(actor, player, target, store)
                && TargetUtil.getTargetEntity(player, (float) range, store) == target;
    }

    private boolean canKeepPetting(PlayerRef actor, Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store) {
        double range = control.contactRange();
        return actor.getReference() == player && inStore(player, store) && canPetSafely(player, store) && staysStill(player, store)
                && !playingItemAction(player, store) && range > 0
                && ReleasedWolfContact.canReach(store, target, player, range)
                && store.getComponent(target, DeathComponent.getComponentType()) == null
                && PredatorFoodCue.nativeCue(target, store) != WildObservationPage.Cue.COMBAT;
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
        if (!poses.containsKey(player) || !canKeepPetting(care.actor, player, care.target, store)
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

    private Pose startPose(Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store,
                           boolean looping, BooleanSupplier willing, Direction facing) {
        var playerTransform = poseTransform(player, target, store);
        if (playerTransform == null) return null;
        var origin = new Vector3d(playerTransform.getPosition());
        String kneeClip = looping ? "Genesis_Pet_Kneel_Loop" : "Genesis_Pet_Kneel";
        var asset = ItemPlayerAnimations.getAssetMap().getAsset(ANIMATION_SET);
        boolean kneeling = asset != null && asset.getAnimations().containsKey(kneeClip)
                && canKneel(player, store) && lowTarget(player, target, origin, store);
        var slot = kneeling ? AnimationSlot.Action : AnimationSlot.Emote;
        String animation = kneeling ? kneeClip : looping ? LOOP_EMOTE : ContactReactions.playerEmote(ActionId.GENTLE_TOUCH);
        long length = looping ? (willing == null ? Long.MAX_VALUE : WILD_PET_NANOS)
                : kneeling ? KNEEL_NANOS : STANDING_NANOS;
        var pose = new Pose(store, target, origin, System.nanoTime(), length, slot, true, looping, willing,
                new BodyFacing(playerTransform, facing));
        if (kneeling) AnimationUtils.stopAnimation(player, AnimationSlot.Emote, true, store);
        playPose(player, playerTransform, pose, kneeling ? ANIMATION_SET : null, animation);
        return pose;
    }

    long playContactEmote(Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store,
                          String emote, long duration, Direction facing) {
        var transform = poseTransform(player, target, store);
        if (transform == null) return 0;
        var pose = new Pose(store, target, new Vector3d(transform.getPosition()), System.nanoTime(), duration,
                AnimationSlot.Emote, false, false, null, new BodyFacing(transform, facing));
        playPose(player, transform, pose, null, emote);
        return duration;
    }

    private static TransformComponent poseTransform(Ref<EntityStore> player, Ref<EntityStore> target, Store<EntityStore> store) {
        if (!canPetSafely(player, store) || !inStore(target, store) || playingItemAction(player, store)
                || store.getComponent(target, DeathComponent.getComponentType()) != null
                || store.getComponent(player, PendingTeleport.getComponentType()) != null) return null;
        return store.getComponent(player, TransformComponent.getComponentType());
    }

    static Direction captureFacing(Ref<EntityStore> player, Store<EntityStore> store) {
        var transform = inStore(player, store) ? store.getComponent(player, TransformComponent.getComponentType()) : null;
        return transform == null ? null : bodyDirection(transform);
    }

    private static Direction bodyDirection(TransformComponent transform) {
        var rotation = transform.getRotation();
        return new Direction(rotation.yaw(), rotation.pitch(), rotation.roll());
    }

    private void playPose(Ref<EntityStore> player, TransformComponent transform, Pose pose, String animationSet, String animation) {
        control.dismissPetWheel(player);
        AnimationUtils.playAnimation(player, pose.slot(), animationSet, animation, true, pose.store());
        var previous = poses.put(player, pose);
        if (previous != null && previous.facing().orbit) {
            pose.facing().orbit = true;
        } else {
            startOrbit(player, pose);
        }
        if (pose.facing().requested != null) {
            var locked = pose.facing().locked;
            transform.getRotation().set(locked.pitch, locked.yaw, locked.roll);
            if (pose.facing().orbit) syncBodyFacing(player, pose.store(), locked);
        }
        scheduleCheck(player, pose);
    }

    private void scheduleCheck(Ref<EntityStore> player, Pose pose) {
        try {
            control.scheduleOnWorld(pose.store().getExternalData().getWorld(),
                    () -> check(player, pose), pose.willing() == null ? CHECK_MILLIS : WILD_CHECK_MILLIS, TimeUnit.MILLISECONDS);
        } catch (SkipSentryException | RejectedExecutionException stopping) {
            if (poses.remove(player, pose)) clear(player, pose);
        }
    }

    private void check(Ref<EntityStore> player, Pose pose) {
        if (poses.get(player) != pose) return;
        var store = pose.store();
        if (!inStore(player, store)) {
            poses.remove(player, pose);
            return;
        }
        if (System.nanoTime() - pose.started() >= pose.duration() || !keepsPose(player, pose, store)) {
            stop(player, store);
            return;
        }
        scheduleCheck(player, pose);
    }

    private boolean keepsPose(Ref<EntityStore> player, Pose pose, Store<EntityStore> store) {
        if (!inStore(pose.target(), store)) return false;
        if (pose.looping()) {
            var actor = store.getComponent(player, PlayerRef.getComponentType());
            if (actor == null || !canKeepPetting(actor, player, pose.target(), store)
                    || pose.willing() != null && !pose.willing().getAsBoolean()) return false;
        } else if (!canPetSafely(player, store) || playingItemAction(player, store)
                || store.getComponent(pose.target(), DeathComponent.getComponentType()) != null) {
            return false;
        }
        var transform = store.getComponent(player, TransformComponent.getComponentType());
        if (transform == null || transform.getPosition().distanceSquared(pose.origin()) > MAX_PLAYER_DRIFT_SQUARED) return false;
        return pose.slot() == AnimationSlot.Emote || canKneel(player, store)
                && lowTarget(player, pose.target(), transform.getPosition(), store);
    }

    void stopWildLoop(Ref<EntityStore> player, Store<EntityStore> store) {
        var pose = poses.get(player);
        if (pose != null && pose.willing() != null) stop(player, store);
    }

    boolean petting(Ref<EntityStore> player, Ref<EntityStore> target) {
        var pose = poses.get(player);
        return pose != null && pose.petting() && pose.target() == target;
    }

    boolean hidesHand(Ref<EntityStore> player) {
        var pose = poses.get(player);
        return pose != null && pose.petting();
    }

    void stop(Ref<EntityStore> player, Store<EntityStore> store) {
        pendingTouches.remove(player);
        caring.remove(player);
        var pose = poses.get(player);
        if (pose != null && pose.store() == store && poses.remove(player, pose)) clear(player, pose);
    }

    private static void clear(Ref<EntityStore> player, Pose pose) {
        var store = pose.store();
        if (!inStore(player, store)) return;
        var facing = pose.facing();
        var transform = store.getComponent(player, TransformComponent.getComponentType());
        try {
            if (facing.requested != null && !facing.locked.equals(facing.requested) && transform != null
                    && store.getComponent(player, PendingTeleport.getComponentType()) == null) {
                var rotation = transform.getRotation();
                var locked = facing.locked;
                if (rotation.yaw() == locked.yaw && rotation.pitch() == locked.pitch && rotation.roll() == locked.roll) {
                    var requested = facing.requested;
                    rotation.set(requested.pitch, requested.yaw, requested.roll);
                    if (facing.orbit) syncBodyFacing(player, store, requested);
                }
            }
            if (pose.slot() != AnimationSlot.Action || !playingItemAction(player, store)) {
                AnimationUtils.stopAnimation(player, pose.slot(), true, store);
            }
        } finally {
            endOrbit(player, pose);
        }
    }

    private static void startOrbit(Ref<EntityStore> player, Pose pose) {
        var actor = pose.store().getComponent(player, PlayerRef.getComponentType());
        var head = pose.store().getComponent(player, HeadRotation.getComponentType());
        if (actor == null || head == null || !actor.getPacketHandler().stillActive()) return;
        var look = head.getRotation();
        if (!Float.isFinite(look.yaw()) || !Float.isFinite(look.pitch()) || !Float.isFinite(look.roll())) return;
        var camera = orbitCamera(new Direction(look.yaw(), look.pitch(), look.roll()));
        actor.getPacketHandler().writeNoCache(new SetServerCamera(ClientCameraView.Custom, true, camera));
        pose.facing().orbit = true;
    }

    static ServerCameraSettings orbitCamera(Direction look) {
        // The native follow camera puts mouse input into its own rotation instead of turning the player.
        var camera = new ServerCameraSettings();
        camera.followAttachedEntity = true;
        camera.eyeOffset = true;
        camera.isFirstPerson = false;
        camera.positionDistanceOffsetType = PositionDistanceOffsetType.DistanceOffsetRaycast;
        camera.distance = 4;
        camera.rotationType = RotationType.Custom;
        camera.applyLookType = ApplyLookType.Rotation;
        camera.allowPitchControls = true;
        camera.rotation = look;
        return camera;
    }

    private static void endOrbit(Ref<EntityStore> player, Pose pose) {
        if (!pose.facing().orbit) return;
        var actor = pose.store().getComponent(player, PlayerRef.getComponentType());
        if (actor != null && actor.getPacketHandler().stillActive()) {
            actor.getPacketHandler().writeNoCache(new SetServerCamera(ClientCameraView.Custom, false, null));
        }
    }

    private static void syncBodyFacing(Ref<EntityStore> player, Store<EntityStore> store, Direction facing) {
        var actor = store.getComponent(player, PlayerRef.getComponentType());
        var network = store.getComponent(player, NetworkId.getComponentType());
        if (actor == null || network == null) return;
        // The tracker skips the local player. Align the body once on entry or exit, while the orbit is independent.
        var update = new TransformUpdate(new ModelTransform(null, facing, null));
        actor.getPacketHandler().writeNoCache(new EntityUpdates(null,
                new EntityUpdate[]{new EntityUpdate(network.getId(), null, new ComponentUpdate[]{update})}));
    }

    static boolean canPetSafely(Ref<EntityStore> player, Store<EntityStore> store) {
        return inStore(player, store) && store.getComponent(player, DeathComponent.getComponentType()) == null
                && store.getComponent(player, PreventEmotes.getComponentType()) == null
                && !BushCamouflage.inCombat(store, player) && !NativeBushPursuit.isCombatTarget(store, player);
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
        return model != null && model.getModel() != null && PLAYER_RIG.equals(model.getModel().getModel())
                && staysStill(player, store);
    }

    private static boolean staysStill(Ref<EntityStore> player, Store<EntityStore> store) {
        var movementComponent = store.getComponent(player, MovementStatesComponent.getComponentType());
        var movement = movementComponent == null ? null : movementComponent.getMovementStates();
        return movement != null && movement.onGround && movement.horizontalIdle && !movement.crouching
                && !movement.forcedCrouching && !movement.inFluid && !movement.sitting && !movement.sleeping
                && !movement.mounting && !movement.passenger;
    }

    private static boolean inStore(Ref<EntityStore> ref, Store<EntityStore> store) {
        return ref != null && ref.isValid() && ref.getStore() == store;
    }

    private final class LockBodyFacing extends EntityTickingSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() {
            return Query.and(PlayerRef.getComponentType(), PlayerInput.getComponentType(), TransformComponent.getComponentType());
        }

        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.BEFORE, PlayerSystems.ProcessPlayerInput.class));
        }

        @Override public void tick(float seconds, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                   CommandBuffer<EntityStore> buffer) {
            var player = chunk.getReferenceTo(index);
            var pose = poses.get(player);
            if (pose == null) return;
            if (chunk.getComponent(index, PendingTeleport.getComponentType()) != null
                    || System.nanoTime() - pose.started() >= pose.duration()) {
                stop(player, store);
                return;
            }
            var facing = pose.facing();
            var queue = chunk.getComponent(index, PlayerInput.getComponentType()).getMovementUpdateQueue();
            var inputs = queue.iterator();
            Direction requested = null;
            while (inputs.hasNext()) {
                if (inputs.next() instanceof PlayerInput.SetBody body) {
                    requested = body.direction();
                    inputs.remove();
                }
            }
            if (requested != null) facing.requested = requested;
        }
    }

    /** Keep native separation from pushing a Genesis pet away from its approaching owner. */
    private final class PetApproach extends EntityTickingSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return NPCComponent.getComponentType(); }

        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.AFTER, RoleSystems.BehaviourTickSystem.class),
                    new SystemDependency<>(Order.BEFORE, AvoidanceSystem.class));
        }

        @Override public void tick(float seconds, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                   CommandBuffer<EntityStore> buffer) {
            var npc = chunk.getComponent(index, NPCComponent.getComponentType());
            var role = npc.getRole();
            if (role == null || role.isRoleChangeRequested() || NpcTamingCatalog.bundled().forControlled(npc.getRoleName()) == null
                    || chunk.getComponent(index, DeathComponent.getComponentType()) != null) return;
            var target = chunk.getReferenceTo(index);
            var owner = control.projectedPet(target, store);
            var marked = chunk.getComponent(index, MarkedEntitySupport.getComponentType());
            int slot = ReleasedWolfContact.targetSlot(marked);
            var player = owner != null ? store.getExternalData().getRefFromUUID(owner.owner())
                    : slot < 0 ? null : marked.getMarkedEntityRef(slot);
            double range = control.contactRange();
            if (range > 0 && ReleasedWolfContact.canReach(store, target, player, range)
                    && store.getComponent(player, DeathComponent.getComponentType()) == null) {
                role.getIgnoredEntitiesForAvoidance().add(player);
            }
        }
    }

    private final class PlayerRemoval extends RefSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return PlayerRef.getComponentType(); }

        @Override public void onEntityAdded(Ref<EntityStore> ref, AddReason reason, Store<EntityStore> store,
                                            CommandBuffer<EntityStore> buffer) {}

        @Override public void onEntityRemove(Ref<EntityStore> ref, RemoveReason reason, Store<EntityStore> store,
                                             CommandBuffer<EntityStore> buffer) {
            pendingTouches.remove(ref);
            var pose = poses.remove(ref);
            if (pose != null) endOrbit(ref, pose);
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

    private final class PlayerDamage extends DamageEventSystem {
        @Override public Query<EntityStore> getQuery() { return PlayerRef.getComponentType(); }
        @Override public SystemGroup<EntityStore> getGroup() { return DamageModule.get().getInspectDamageGroup(); }
        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.AFTER, DamageSystems.ApplyDamage.class));
        }
        @Override public void handle(int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                     CommandBuffer<EntityStore> buffer, Damage damage) {
            var player = chunk.getReferenceTo(index);
            if (!damage.isCancelled() && Float.isFinite(damage.getAmount()) && damage.getAmount() > 0 && active(player)) {
                stop(player, store);
            }
        }
    }

    @Override public void close() {
        pendingTouches.clear();
        caring.clear();
        poses.forEach((player, pose) -> {
            if (!poses.remove(player, pose) || !inStore(player, pose.store())) return;
            try {
                pose.store().getExternalData().getWorld().execute(() -> clear(player, pose));
            } catch (SkipSentryException | RejectedExecutionException stopping) {
                // A stopped world has no client animation to clear.
            }
        });
    }
}
