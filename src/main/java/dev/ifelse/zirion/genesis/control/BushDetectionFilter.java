package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.builtin.npccombatactionevaluator.NPCCombatActionEvaluatorPlugin;
import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.modules.entity.component.TransformComponent;
import com.hypixel.hytale.server.core.modules.entitystats.EntityStatMap;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.corecomponents.EntityFilterBase;
import com.hypixel.hytale.server.npc.instructions.ExecutionSupport;

/**
 * Filter for a qualified initial-detection sensor. Never attach to arbitrary entity queries:
 * these also implement interaction, following and other non-detection behaviour.
 */
final class BushDetectionFilter extends EntityFilterBase {
    static final String DETECTION_RANGE_STAT = "Genesis_DetectionRange";
    private final BushCamouflage camouflage;
    private final double range;
    private final boolean projected;

    BushDetectionFilter(BushCamouflage camouflage, double range, boolean projected) {
        if (!Double.isFinite(range) || range < 0) throw new IllegalArgumentException("Invalid sensor range");
        this.camouflage = camouflage;
        this.range = range;
        this.projected = projected;
    }

    @Override public int cost() { return MID_COST; }

    @Override
    public boolean matchesEntity(Ref<EntityStore> npc, Ref<EntityStore> target, ExecutionSupport support,
                                 Store<EntityStore> store) {
        if (!target.isValid() || target.getStore() != store || !camouflage.wearsBush(store, target)) return true;

        var marked = support.getMarkedEntitySupport();
        if (marked != null && marked.getEntityTargets() != null) {
            for (var remembered : marked.getEntityTargets()) if (target.equals(remembered)) return true;
        }
        var world = support.getWorldSupport();
        if (world != null && world.getOverriddenAttitude(target) != null) return true;
        var evaluator = NPCCombatActionEvaluatorPlugin.get();
        var memoryType = evaluator == null ? null : evaluator.getTargetMemoryComponentType();
        var memory = memoryType == null ? null : store.getComponent(npc, memoryType);
        if (memory != null && (memory.getKnownHostilesList().contains(target)
                || memory.getKnownFriendliesList().contains(target))) return true;

        var origin = store.getComponent(npc, TransformComponent.getComponentType());
        var destination = store.getComponent(target, TransformComponent.getComponentType());
        if (origin == null || destination == null) return true;
        double distance;
        if (projected) {
            var motion = support.getMotionContextSupport();
            var controller = motion == null ? null : motion.getActiveMotionController();
            if (controller == null) return true;
            distance = controller.getSquaredDistance(origin.getPosition(), destination.getPosition(), true);
        } else {
            distance = origin.getPosition().distanceSquared(destination.getPosition());
        }
        var stats = store.getComponent(target, EntityStatMap.getComponentType());
        var stat = stats == null ? null : stats.get(DETECTION_RANGE_STAT);
        return withinRange(range, distance, stat == null ? Double.NaN : stat.getMax());
    }

    static boolean withinRange(double range, double distanceSquared, double percent) {
        if (!Double.isFinite(distanceSquared) || distanceSquared < 0
                || !Double.isFinite(percent) || percent < 0 || percent > 100) return true;
        double scaled = range * percent / 100;
        return distanceSquared <= scaled * scaled;
    }
}
