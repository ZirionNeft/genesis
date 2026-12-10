package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.builtin.npccombatactionevaluator.CombatActionEvaluatorSystems;
import com.hypixel.hytale.builtin.npccombatactionevaluator.NPCCombatActionEvaluatorPlugin;
import com.hypixel.hytale.builtin.npccombatactionevaluator.evaluator.combatactions.CombatActionOption;
import com.hypixel.hytale.component.ArchetypeChunk;
import com.hypixel.hytale.component.CommandBuffer;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.component.dependency.Dependency;
import com.hypixel.hytale.component.dependency.Order;
import com.hypixel.hytale.component.dependency.SystemDependency;
import com.hypixel.hytale.component.query.Query;
import com.hypixel.hytale.component.system.tick.EntityTickingSystem;
import com.hypixel.hytale.protocol.InteractionState;
import com.hypixel.hytale.server.core.entity.InteractionChain;
import com.hypixel.hytale.server.core.modules.entity.damage.DeathComponent;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.components.NPCComponent;
import com.hypixel.hytale.server.npc.role.support.CombatSupport;
import com.hypixel.hytale.server.npc.role.support.MarkedEntitySupport;
import com.hypixel.hytale.server.npc.role.support.StateSupport;
import com.hypixel.hytale.server.npc.systems.RoleSystems;
import com.hypixel.hytale.server.npc.systems.SteeringSystem;

import java.lang.reflect.Field;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Set;
import java.util.function.Predicate;

/** Observes native combat selection and filters tracking of still-concealed players. */
final class NativeBushPursuit {
    private static final Field ACTIVE_ATTACK = openActiveAttack();
    private final BushCamouflage camouflage;

    NativeBushPursuit(BushCamouflage camouflage) {
        this.camouflage = camouflage;
    }

    final class BeforeBehaviour extends PursuitTick {
        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.AFTER, BushCamouflage.EquipmentTick.class),
                    new SystemDependency<>(Order.BEFORE, CombatActionEvaluatorSystems.EvaluatorTick.class),
                    new SystemDependency<>(Order.BEFORE, RoleSystems.BehaviourTickSystem.class));
        }
    }

    final class AfterBehaviour extends PursuitTick {
        @Override public Set<Dependency<EntityStore>> getDependencies() {
            return Set.of(new SystemDependency<>(Order.AFTER, RoleSystems.BehaviourTickSystem.class),
                    new SystemDependency<>(Order.BEFORE, SteeringSystem.class));
        }
    }

    private abstract class PursuitTick extends EntityTickingSystem<EntityStore> {
        @Override public Query<EntityStore> getQuery() { return NPCComponent.getComponentType(); }
        @Override public boolean isParallel(int archetypeIndex, int size) { return false; }

        @Override public void tick(float dt, int index, ArchetypeChunk<EntityStore> chunk, Store<EntityStore> store,
                                   CommandBuffer<EntityStore> buffer) {
            if (!camouflage.hasActiveWearers(store) || !canPursue(chunk, index)) return;
            updatePursuit(chunk.getReferenceTo(index), store);
        }
    }

    void updatePursuit(Ref<EntityStore> npc, Store<EntityStore> store) {
        anyCombatTarget(npc, store, target -> {
            camouflage.leaveStealthForCombat(store, target);
            return false; // Visit all selected targets before applying the range filter.
        });
        if (camouflage.hasActiveWearers(store)) loseHiddenTargets(npc, store);
    }

    static boolean isCombatTarget(Store<EntityStore> store, Ref<EntityStore> actor) {
        // Check the live selection on keypress: an NPC can acquire a target between equipment ticks.
        Predicate<Ref<EntityStore>> matches = actor::equals;
        return store.forEachChunk(NPCComponent.getComponentType(), (chunk, buffer) -> {
            for (int index = 0; index < chunk.size(); index++) {
                if (canPursue(chunk, index) && anyCombatTarget(chunk.getReferenceTo(index), store, matches)) return true;
            }
            return false;
        });
    }

    private static boolean canPursue(ArchetypeChunk<EntityStore> chunk, int index) {
        if (chunk.getComponent(index, DeathComponent.getComponentType()) != null) return false;
        var role = chunk.getComponent(index, NPCComponent.getComponentType()).getRole();
        return role != null && !role.isRoleChangeRequested() && NativeWildFocus.ordinaryRoot(role) == role.getRootInstruction();
    }

    private static boolean anyCombatTarget(Ref<EntityStore> npc, Store<EntityStore> store,
                                           Predicate<Ref<EntityStore>> matches) {
        var state = store.getComponent(npc, StateSupport.getComponentType());
        var plugin = NPCCombatActionEvaluatorPlugin.get();
        var type = plugin == null ? null : plugin.getCombatActionEvaluatorComponentType();
        var evaluator = type == null ? null : store.getComponent(npc, type);
        var action = evaluator == null ? null : evaluator.getCurrentAction();
        var actionTarget = action == null ? null : action.getOption().getActionTarget();
        if (state != null && evaluator != null && state.inState(evaluator.getRunInState())) {
            if (matches.test(evaluator.getBasicAttackTarget())
                    || actionTarget == CombatActionOption.Target.Hostile
                    && matches.test(action.getOptionTarget())) return true;
        }
        if (matches.test(attackTarget(npc, store))) return true;
        if (!isAttackingState(state)) return false;
        var marked = store.getComponent(npc, MarkedEntitySupport.getComponentType());
        if (marked == null) return false;
        int evaluatorSlot = evaluator == null ? -1 : evaluator.getMarkedTargetSlot();
        var friendlyTarget = actionTarget == CombatActionOption.Target.Friendly ? action.getOptionTarget() : null;
        for (int slot = 0; slot < marked.getMarkedEntitySlotCount(); slot++) {
            if (marked.isRebindSlot(slot) || !pursuitSlot(marked.getSlotName(slot), slot, evaluatorSlot)) continue;
            var target = marked.getMarkedEntityRef(slot);
            if (target != null && !target.equals(friendlyTarget) && matches.test(target)) return true;
        }
        return false;
    }

    private static boolean isAttackingState(StateSupport state) {
        if (state == null || state.getStateIndex() < 0) return false;
        var states = state.getStateHelper();
        // Predators enter Combat before chasing; neutral animals can attack from a separate substate.
        return "Combat".equals(states.getStateName(state.getStateIndex()))
                || "Attack".equals(states.getSubStateName(state.getStateIndex(), state.getSubStateIndex()));
    }

    void loseHiddenTargets(Ref<EntityStore> npc, Store<EntityStore> store) {
        var plugin = NPCCombatActionEvaluatorPlugin.get();
        var evaluatorType = plugin == null ? null : plugin.getCombatActionEvaluatorComponentType();
        var evaluator = evaluatorType == null ? null : store.getComponent(npc, evaluatorType);
        int combatSlot = evaluator == null ? -1 : evaluator.getMarkedTargetSlot();
        var marked = store.getComponent(npc, MarkedEntitySupport.getComponentType());
        boolean lost = false;
        boolean hasTarget = false;
        if (marked != null) {
            for (int slot = 0; slot < marked.getMarkedEntitySlotCount(); slot++) {
                if (!pursuitSlot(marked.getSlotName(slot), slot, combatSlot)) continue;
                var target = marked.getMarkedEntityRef(slot);
                if (target == null) continue;
                if (marked.isRebindSlot(slot) || !camouflage.concealsActively(store, npc, target)) {
                    hasTarget = true;
                    continue;
                }
                marked.clearMarkedEntity(slot);
                lost = true;
            }
        }

        if (evaluator != null) {
            if (camouflage.concealsActively(store, npc, evaluator.getBasicAttackTarget())) {
                evaluator.clearCurrentBasicAttack();
                lost = true;
            }
            if (camouflage.concealsActively(store, npc, evaluator.getPrimaryTarget())) {
                evaluator.clearPrimaryTarget();
                lost = true;
            }
            hasTarget |= evaluator.getPrimaryTarget() != null || evaluator.getBasicAttackTarget() != null;
        }
        var memoryType = plugin == null ? null : plugin.getTargetMemoryComponentType();
        var memory = memoryType == null ? null : store.getComponent(npc, memoryType);
        if (memory != null && memory.getClosestHostile() != null) {
            if (camouflage.concealsActively(store, npc, memory.getClosestHostile())) {
                // Only the selected candidate is cleared. The native memory lists and timers stay intact.
                memory.setClosestHostile(null);
            } else {
                hasTarget = true;
            }
        }
        if (lost && !hasTarget) returnHomeIfSupported(npc, store);
    }

    private static Ref<EntityStore> attackTarget(Ref<EntityStore> npc, Store<EntityStore> store) {
        if (ACTIVE_ATTACK == null) return null;
        var combat = store.getComponent(npc, CombatSupport.getComponentType());
        if (combat == null) return null;
        try {
            var chain = (InteractionChain) ACTIVE_ATTACK.get(combat);
            return chain != null && chain.getServerState() == InteractionState.NotFinished
                    ? chain.getContext().getTargetEntity() : null;
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException("Pinned native NPC attack became inaccessible", failure);
        }
    }

    private static Field openActiveAttack() {
        try (var bytes = CombatSupport.class.getResourceAsStream("CombatSupport.class")) {
            if (bytes == null || !HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes.readAllBytes()))
                    .equals("529a68113aa05df8adea67a8a3de04650d50bc82094f367b35fefde1e8642caa")) return null;
            var field = CombatSupport.class.getDeclaredField("activeAttack");
            return field.trySetAccessible() ? field : null;
        } catch (Exception | LinkageError unavailable) {
            return null;
        }
    }

    static boolean pursuitSlot(String slotName, int slot, int evaluatorSlot) {
        return MarkedEntitySupport.DEFAULT_TARGET_SLOT.equals(slotName) || slot >= 0 && slot == evaluatorSlot;
    }

    static boolean isTransientPursuitSlot(Ref<EntityStore> npc, MarkedEntitySupport marked, int slot,
                                          Store<EntityStore> store) {
        if (slot < 0 || slot >= marked.getMarkedEntitySlotCount() || marked.isRebindSlot(slot)) return false;
        if (pursuitSlot(marked.getSlotName(slot), slot, -1)) return true;
        var plugin = NPCCombatActionEvaluatorPlugin.get();
        var type = plugin == null ? null : plugin.getCombatActionEvaluatorComponentType();
        var evaluator = type == null ? null : store.getComponent(npc, type);
        return evaluator != null && slot == evaluator.getMarkedTargetSlot();
    }

    private static void returnHomeIfSupported(Ref<EntityStore> npc, Store<EntityStore> store) {
        var state = store.getComponent(npc, StateSupport.getComponentType());
        if (state == null || state.isRunningTransitionActions()) return;
        var current = WildObservationPage.Cue.fromNativeState(state.getStateName());
        if (current != WildObservationPage.Cue.ALERT && current != WildObservationPage.Cue.COMBAT
                && current != WildObservationPage.Cue.SEARCHING) return;
        var states = state.getStateHelper();
        int returnHome = states.getStateIndex("ReturnHome");
        if (returnHome >= 0 && states.getSubStateIndex(returnHome, "Default") >= 0) {
            state.setState(npc, "ReturnHome", "Default", store);
        }
    }
}
