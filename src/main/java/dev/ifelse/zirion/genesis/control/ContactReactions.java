package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.protocol.AnimationSlot;
import com.hypixel.hytale.server.core.entity.AnimationUtils;
import com.hypixel.hytale.server.core.modules.entity.component.ActiveAnimationComponent;
import com.hypixel.hytale.server.core.modules.entity.component.PreventEmotes;
import com.hypixel.hytale.server.core.modules.entity.component.ModelComponent;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.universe.world.ParticleUtil;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.animations.NPCAnimationSlot;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.role.support.StateSupport;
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
    private static final AnimationSlot STATUS = NPCAnimationSlot.Status.getMappedSlot();
    private static final Map<Ref<EntityStore>, Pose> POSES = Collections.synchronizedMap(new WeakHashMap<>());

    private record Pose(Role role, String animation) {}

    private ContactReactions() {}

    static String particle(TamingResolver.Turn turn) {
        return switch (turn.band()) {
            case SUCCESS -> "Hearts";
            case SAFE -> null;
            case MISMATCH -> "Alerted";
        };
    }

    static String playerEmote(ActionId action) {
        return switch (action) {
            case OFFER_FOOD, GENTLE_TOUCH -> "Genesis_Tame_Gentle_Touch";
            case PLAY_INVITE -> "Genesis_Tame_Play_Invite";
            case SOFT_VOICE, GENTLE_APPROACH -> "Genesis_Tame_Soft_Voice";
            case GIVE_SPACE -> "Genesis_Tame_Give_Space";
        };
    }

    static String animalAnimation(TamingResolver.Turn turn, String role) {
        if (turn.band() == Band.MISMATCH) return "Alerted";
        return "Fox".equals(role) ? "TiltHead" : "Track";
    }

    static void show(NpcControlRuntime control, TamingResolver.Turn turn, Ref<EntityStore> npc,
                     Ref<EntityStore> player, Store<EntityStore> store) {
        if (player != null && player.isValid() && player.getStore() == store
                && store.getComponent(player, PreventEmotes.getComponentType()) == null) {
            AnimationUtils.playAnimation(player, AnimationSlot.Emote, null, playerEmote(turn.action()), true, store);
        }
        if (!npc.isValid()) return;
        var entity = store.getComponent(npc, NPCComponent.getComponentType());
        var model = store.getComponent(npc, ModelComponent.getComponentType());
        var transform = store.getComponent(npc, TransformComponent.getComponentType());
        if (entity == null || entity.getRoleName() == null || model == null || model.getModel() == null || transform == null) return;
        var reaction = particle(turn);
        if (reaction != null) ParticleUtil.spawnParticleEffect(reaction, new Vector3d(transform.getPosition())
                .add(0, model.getModel().getEyeHeight() + 0.3, 0), store);
        if (turn.after().outcome() != TamingResolver.Outcome.ACTIVE || !PredatorFoodCue.idle(npc, store)) return;
        var animation = animalAnimation(turn, entity.getRoleName());
        var active = store.getComponent(npc, ActiveAnimationComponent.getComponentType());
        if (active == null || !model.getModel().getAnimationSetMap().containsKey(animation)) return;
        var previous = POSES.get(npc);
        var current = active.getActiveAnimations()[STATUS.ordinal()];
        if (current != null && !ownsPose(entity, active, previous) && !finishedWake(npc, entity, current, store)) return;
        var pose = new Pose(entity.getRole(), animation);
        control.scheduleOnWorld(store.getExternalData().getWorld(), () -> {
            if (POSES.get(npc) == pose) clearStatus(npc, store);
        }, STATUS_SECONDS, TimeUnit.SECONDS);
        entity.playAnimation(npc, STATUS, animation, false, store);
        POSES.put(npc, pose);
    }

    /** World thread. Clears only the pose installed by Genesis on this role. */
    static void clearStatus(Ref<EntityStore> npc, Store<EntityStore> store) {
        var pose = POSES.remove(npc);
        if (pose == null || !npc.isValid() || npc.getStore() != store) return;
        var entity = store.getComponent(npc, NPCComponent.getComponentType());
        var active = store.getComponent(npc, ActiveAnimationComponent.getComponentType());
        if (ownsPose(entity, active, pose)) entity.playAnimation(npc, STATUS, null, store);
    }

    private static boolean ownsPose(NPCComponent entity, ActiveAnimationComponent active, Pose pose) {
        return pose != null && entity != null && entity.getRole() == pose.role() && active != null
                && pose.animation().equals(active.getActiveAnimations()[STATUS.ordinal()]);
    }

    private static boolean finishedWake(Ref<EntityStore> npc, NPCComponent entity, String animation, Store<EntityStore> store) {
        if (!"Wake".equals(animation) || !PredatorFoodCue.acceptsMeat(entity.getRoleName())) return false;
        var state = store.getComponent(npc, StateSupport.getComponentType());
        var transition = state == null ? null : state.getStateTransitionController();
        return transition != null && !transition.isRunningTransitionActions();
    }
}
