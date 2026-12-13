package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.protocol.AnimationSlot;
import com.hypixel.hytale.protocol.Direction;
import com.hypixel.hytale.server.core.modules.entity.component.ActiveAnimationComponent;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.universe.world.ParticleUtil;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.role.support.StateSupport;
import dev.ifelse.zirion.genesis.config.NpcTamingCatalog;
import dev.ifelse.zirion.genesis.core.taming.TamingResolver;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.ActionId;
import dev.ifelse.zirion.genesis.core.taming.TamingRules.Band;
import org.joml.Vector3d;

import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Emotional answer of a wild canid to an accepted taming turn: one vanilla emotion particle and one status animation.
 * Purely cosmetic: the turn, its food debit and the contact outcome are already stored when a reaction is shown.
 */
final class ContactReactions {
    private static final long STATUS_SECONDS = 2;
    // Both vanilla canids fall in Mid on 0.8.0, including their random scale.
    private static final float PET_MID_MIN_EYE_HEIGHT = 0.70f;
    private static final float PET_HIGH_MIN_EYE_HEIGHT = 1.05f;
    private static final String PET_MID_EMOTE = "Genesis_Tame_Gentle_Touch";
    private static final Map<Ref<EntityStore>, Pose> POSES = Collections.synchronizedMap(new WeakHashMap<>());

    enum PetHeight { LOW, MID, HIGH }

    private record Pose(Role role, String animation) {}

    private ContactReactions() {}

    static String particle(TamingResolver.Turn turn) {
        return switch (turn.band()) {
            case SUCCESS -> "Hearts";
            case SAFE -> null;
            case MISMATCH -> "Alerted";
        };
    }

    static PetHeight petHeight(float eyeHeight) {
        if (!Float.isFinite(eyeHeight) || eyeHeight <= 0) return PetHeight.MID;
        if (eyeHeight < PET_MID_MIN_EYE_HEIGHT) return PetHeight.LOW;
        return eyeHeight < PET_HIGH_MIN_EYE_HEIGHT ? PetHeight.MID : PetHeight.HIGH;
    }

    static String playerEmote(ActionId action) {
        return switch (action) {
            // Presenting food and gentle touch share the player's reaching gesture.
            case OFFER_FOOD, GENTLE_TOUCH -> PET_MID_EMOTE;
            case PLAY_INVITE -> "Genesis_Tame_Play_Invite";
            case SOFT_VOICE, GENTLE_APPROACH -> "Genesis_Tame_Soft_Voice";
            case GIVE_SPACE -> "Genesis_Tame_Give_Space";
        };
    }

    static String animalAnimation(TamingResolver.Turn turn, String role) {
        if (turn.band() == Band.MISMATCH) return "Alerted";
        var binding = NpcTamingCatalog.bundled().forSource(role);
        return binding == null ? "Track" : binding.calmReaction();
    }

    /** Returns the time the visible reaction needs before a normal contact close or role change. */
    static long show(NpcControlRuntime control, TamingResolver.Turn turn, Ref<EntityStore> npc,
                     Ref<EntityStore> player, Store<EntityStore> store, Direction facing) {
        long playerNanos = showPlayer(control, turn, npc, player, store, facing);
        long animalNanos = showAnimal(control, turn, npc, store);
        return Math.max(playerNanos, animalNanos);
    }

    private static long showPlayer(NpcControlRuntime control, TamingResolver.Turn turn, Ref<EntityStore> npc,
                                    Ref<EntityStore> player, Store<EntityStore> store, Direction facing) {
        if (player == null || !player.isValid() || player.getStore() != store) return 0;
        var pet = control.petAnimations();
        pet.stop(player, store);
        if (turn.action() == ActionId.GENTLE_TOUCH) {
            return turn.band() == Band.MISMATCH ? 0 : pet.playTouch(player, npc, store, facing);
        }
        // Lengths of the registered 60 Hz emote clips, rounded up to milliseconds.
        long duration = TimeUnit.MILLISECONDS.toNanos(switch (turn.action()) {
            case OFFER_FOOD, GENTLE_TOUCH -> 2000;
            case PLAY_INVITE -> 1150;
            case SOFT_VOICE, GENTLE_APPROACH -> 2167;
            case GIVE_SPACE -> 1800;
        });
        return pet.playContactEmote(player, npc, store, playerEmote(turn.action()), duration, facing);
    }

    private static long showAnimal(NpcControlRuntime control, TamingResolver.Turn turn, Ref<EntityStore> npc,
                                   Store<EntityStore> store) {
        if (!npc.isValid()) return 0;
        var model = store.getComponent(npc, ModelComponent.getComponentType());
        var target = model == null ? null : model.getModel();
        var entity = store.getComponent(npc, NPCComponent.getComponentType());
        var transform = store.getComponent(npc, TransformComponent.getComponentType());
        if (entity == null || entity.getRoleName() == null || target == null || transform == null) return 0;
        var reaction = particle(turn);
        if (reaction != null) ParticleUtil.spawnParticleEffect(reaction, new Vector3d(transform.getPosition())
                .add(0, target.getEyeHeight() + 0.3, 0), store);
        if (!PredatorFoodCue.canHoldFocus(npc, store)) return 0;
        var animation = animalAnimation(turn, entity.getRoleName());
        var active = store.getComponent(npc, ActiveAnimationComponent.getComponentType());
        if (active == null || !target.getAnimationSetMap().containsKey(animation)) return 0;
        var previous = POSES.get(npc);
        var current = active.getActiveAnimations()[AnimationSlot.Status.ordinal()];
        if (current != null && !ownsPose(entity, active, previous) && !finishedWake(npc, entity, current, store)) return 0;
        var pose = new Pose(entity.getRole(), animation);
        control.scheduleOnWorld(store.getExternalData().getWorld(), () -> {
            if (POSES.get(npc) == pose) clearStatus(npc, store);
        }, STATUS_SECONDS, TimeUnit.SECONDS);
        entity.playAnimation(npc, AnimationSlot.Status, animation, false, store);
        POSES.put(npc, pose);
        return TimeUnit.SECONDS.toNanos(STATUS_SECONDS);
    }

    /** World thread. Clears only the pose installed by Genesis on this role. */
    static void clearStatus(Ref<EntityStore> npc, Store<EntityStore> store) {
        var pose = POSES.remove(npc);
        if (pose == null || !npc.isValid() || npc.getStore() != store) return;
        var entity = store.getComponent(npc, NPCComponent.getComponentType());
        var active = store.getComponent(npc, ActiveAnimationComponent.getComponentType());
        if (ownsPose(entity, active, pose)) entity.playAnimation(npc, AnimationSlot.Status, null, store);
    }

    private static boolean ownsPose(NPCComponent entity, ActiveAnimationComponent active, Pose pose) {
        return pose != null && entity != null && entity.getRole() == pose.role() && active != null
                && pose.animation().equals(active.getActiveAnimations()[AnimationSlot.Status.ordinal()]);
    }

    private static boolean finishedWake(Ref<EntityStore> npc, NPCComponent entity, String animation, Store<EntityStore> store) {
        if (!"Wake".equals(animation) || !PredatorFoodCue.acceptsMeat(entity.getRoleName())) return false;
        var state = store.getComponent(npc, StateSupport.getComponentType());
        var transition = state == null ? null : state.getStateTransitionController();
        return transition != null && !transition.isRunningTransitionActions();
    }
}
