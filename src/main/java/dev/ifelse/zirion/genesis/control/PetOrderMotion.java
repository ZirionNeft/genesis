package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.protocol.AnimationSlot;
import com.hypixel.hytale.server.core.modules.entity.component.ActiveAnimationComponent;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.modules.physics.util.PhysicsMath;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.movement.controllers.ProbeMoveData;
import org.joml.Vector3d;

import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/** Adjusts the native steering for one verified order. It never sets an entity position directly. */
final class PetOrderMotion {
    private static final double ENTER_COMPANION_ZONE = 5;
    private static final double LEAVE_COMPANION_ZONE = 7;
    private static final double TOUCH_BUFFER = 3.2;
    private static final double ATTENTION_RANGE = 9;
    private static final double CATCH_UP_RANGE = 18;
    private static final long IDLE_POSE_NANOS = TimeUnit.MILLISECONDS.toNanos(1800);
    private static final long LAY_DOWN_NANOS = TimeUnit.SECONDS.toNanos(1);
    private static final long ROAM_NANOS = TimeUnit.SECONDS.toNanos(3);

    private final ProbeMoveData probe = new ProbeMoveData();
    private final Vector3d destination = new Vector3d();
    private final Vector3d direction = new Vector3d();
    private boolean nearby;
    private boolean wandering;
    private long nextRoam;
    private long roamUntil;
    private String pose;
    private long poseStarted;

    static double catchUpSpeed(double distance) {
        double progress = Math.clamp((distance - ENTER_COMPANION_ZONE) / (CATCH_UP_RANGE - ENTER_COMPANION_ZONE), 0, 1);
        return 0.30 + 0.70 * progress;
    }

    void follow(Ref<EntityStore> target, Ref<EntityStore> player, NPCComponent npc, Store<EntityStore> store,
                Vector3d position, Vector3d ownerPosition, boolean petting, long now) {
        var role = npc.getRole();
        var steering = role.getBodySteering();
        var controller = role.getActiveMotionController();
        if (pose != null && now - poseStarted >= IDLE_POSE_NANOS) clearPose(target, npc, store);
        double distance = position.distance(ownerPosition);
        boolean keepNearby = distance <= (nearby ? LEAVE_COMPANION_ZONE : ENTER_COMPANION_ZONE)
                && Math.abs(ownerPosition.y - position.y) <= 1.5 && controller.onGround()
                && ReleasedWolfContact.visible(store, target, player);
        if (!keepNearby) {
            nearby = false;
            wandering = false;
            clearPose(target, npc, store);
            if (steering.getSpeed() > 0) {
                steering.setTranslationRelativeSpeed(Math.min(steering.getSpeed(), catchUpSpeed(distance)));
            }
            return;
        }

        steering.clear();
        if (!nearby) {
            nearby = true;
            pause(now);
        }
        if (petting || distance < TOUCH_BUFFER) {
            if (wandering) pause(now);
            if (petting) clearPose(target, npc, store);
            lookAt(target, player, npc, store, position, ownerPosition);
            return;
        }
        if (!wandering && now - nextRoam >= 0) chooseNearbyActivity(target, npc, store, position, ownerPosition, now);
        if (!wandering) return;

        direction.set(destination).sub(position).setComponent(1, 0);
        if (direction.lengthSquared() <= 0.35 * 0.35 || now - roamUntil >= 0 || controller.isObstructed()
                || destination.distanceSquared(ownerPosition) > LEAVE_COMPANION_ZONE * LEAVE_COMPANION_ZONE) {
            pause(now);
        } else {
            steering.setTranslation(direction.normalize(0.20));
        }
    }

    private void chooseNearbyActivity(Ref<EntityStore> target, NPCComponent npc, Store<EntityStore> store,
                                      Vector3d position, Vector3d ownerPosition, long now) {
        pause(now);
        var random = ThreadLocalRandom.current();
        if (random.nextInt(3) == 0) {
            String idle = hasAnimation(target, "SniffAir", store) ? "SniffAir" : "TiltHead";
            showPose(target, npc, idle, store, now);
            return;
        }
        double angle = random.nextDouble(Math.TAU);
        double step = random.nextDouble(1.3, 2.7);
        destination.set(position).add(Math.cos(angle) * step, 0, Math.sin(angle) * step);
        if (destination.distanceSquared(ownerPosition) > 5.8 * 5.8
                || destination.distanceSquared(ownerPosition) < TOUCH_BUFFER * TOUCH_BUFFER) return;
        var controller = npc.getRole().getActiveMotionController();
        probe.setPosition(position).setTargetPosition(destination);
        if (probe.canAdvance(target, controller, 0.95, store) && !probe.edgeBlocked) {
            clearPose(target, npc, store);
            wandering = true;
            roamUntil = now + ROAM_NANOS;
        }
    }

    private void pause(long now) {
        wandering = false;
        nextRoam = now + TimeUnit.MILLISECONDS.toNanos(ThreadLocalRandom.current().nextLong(2500, 5500));
    }

    void stay(Ref<EntityStore> target, Ref<EntityStore> player, NPCComponent npc, Store<EntityStore> store,
              Vector3d position, Vector3d ownerPosition, long now) {
        var role = npc.getRole();
        role.getBodySteering().clear();
        var controller = role.getActiveMotionController();
        if (!controller.onGround() || controller.inWater() || controller.isForcePushed() || controller.getCurrentSpeed() > 0.25) {
            clearPose(target, npc, store);
            return;
        }
        if (pose != null && !pose.equals(status(target, store))) pose = null;
        if (pose == null) {
            showPose(target, npc, hasAnimation(target, "Sit", store) ? "Sit" : "Laydown", store, now);
        } else if (pose.equals("Laydown") && now - poseStarted >= LAY_DOWN_NANOS) {
            showPose(target, npc, "Sleep", store, now);
        }
        if (position.distanceSquared(ownerPosition) <= ATTENTION_RANGE * ATTENTION_RANGE
                && ReleasedWolfContact.visible(store, target, player)) {
            lookAt(target, player, npc, store, position, ownerPosition);
        }
    }

    private static void lookAt(Ref<EntityStore> target, Ref<EntityStore> player, NPCComponent npc, Store<EntityStore> store,
                               Vector3d position, Vector3d ownerPosition) {
        double x = ownerPosition.x - position.x;
        double z = ownerPosition.z - position.z;
        if (x * x + z * z < 1e-6) return;
        double y = ownerPosition.y - position.y + eyeHeight(player, store) - eyeHeight(target, store);
        var head = npc.getRole().getHeadSteering();
        head.setYaw(PhysicsMath.normalizeTurnAngle(PhysicsMath.headingFromDirection(x, z)));
        head.setPitch(PhysicsMath.pitchFromDirection(x, y, z));
        head.setRelativeTurnSpeed(0.65);
    }

    private static float eyeHeight(Ref<EntityStore> ref, Store<EntityStore> store) {
        var component = store.getComponent(ref, ModelComponent.getComponentType());
        return component == null || component.getModel() == null ? 0 : component.getModel().getEyeHeight();
    }

    private static boolean hasAnimation(Ref<EntityStore> target, String animation, Store<EntityStore> store) {
        var component = store.getComponent(target, ModelComponent.getComponentType());
        return component != null && component.getModel() != null && component.getModel().getAnimationSetMap().containsKey(animation);
    }

    private void showPose(Ref<EntityStore> target, NPCComponent npc, String animation, Store<EntityStore> store, long now) {
        String current = status(target, store);
        if (current != null && !current.equals(pose)) {
            pose = null;
            return;
        }
        if (!hasAnimation(target, animation, store)) return;
        npc.playAnimation(target, AnimationSlot.Status, animation, store);
        pose = animation;
        poseStarted = now;
    }

    void clearPose(Ref<EntityStore> target, NPCComponent npc, Store<EntityStore> store) {
        if (pose != null && pose.equals(status(target, store))) {
            npc.playAnimation(target, AnimationSlot.Status, null, store);
        }
        pose = null;
    }

    private static String status(Ref<EntityStore> target, Store<EntityStore> store) {
        var component = store.getComponent(target, ActiveAnimationComponent.getComponentType());
        return component == null ? null : component.getActiveAnimations()[AnimationSlot.Status.ordinal()];
    }
}
