package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.core.asset.type.attitude.Attitude;
import com.hypixel.hytale.server.npc.asset.builder.BuilderSupport;
import com.hypixel.hytale.server.npc.asset.builder.ComponentContext;
import com.hypixel.hytale.server.npc.corecomponents.IEntityFilter;
import com.hypixel.hytale.server.npc.corecomponents.ISensorEntityCollector;
import com.hypixel.hytale.server.npc.corecomponents.ISensorEntityPrioritiser;
import com.hypixel.hytale.server.npc.corecomponents.entity.SensorEntity;
import com.hypixel.hytale.server.npc.corecomponents.entity.builders.BuilderSensorEntity;
import com.hypixel.hytale.server.npc.corecomponents.entity.filters.EntityFilterAttitude;
import com.hypixel.hytale.server.npc.corecomponents.entity.prioritisers.SensorEntityPrioritiserAttitude;
import com.hypixel.hytale.server.npc.corecomponents.entity.prioritisers.builders.BuilderSensorEntityPrioritiserAttitude;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.util.Timer;
import com.hypixel.hytale.builtin.encountermanager.npc.EncounterMemberCollector;
import com.hypixel.hytale.builtin.npccombatactionevaluator.corecomponents.CombatTargetCollector;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;

/** Standalone native objects in the marked laboratory only; never runs a sensor or changes the fixture. */
final class SensorSelectionProbe {
    private SensorSelectionProbe() { }
    record Evidence(boolean sameContext, boolean sameScalarPins, boolean sameParameters, int sourceHostilePriority,
                    int targetHostilePriority, boolean equivalentAccepted, boolean mismatchRejectedBeforeWrite, boolean collectorChangesRejected) { }
    static Evidence run(NativeTimerCheckpoint.VerifiedArtifact artifact) {
        var sourcePrioritiser = prioritiser(Attitude.HOSTILE, Attitude.NEUTRAL);
        var targetPrioritiser = prioritiser(Attitude.NEUTRAL, Attitude.HOSTILE);
        var source = sensor(sourcePrioritiser); var target = sensor(targetPrioritiser);
        var sourceContext = NativeBindingContext.read(artifact, roots(source), Map.of());
        var targetContext = NativeBindingContext.read(artifact, roots(target), Map.of());
        var sourcePins = NativeParameterPins.read(artifact, sourceContext, Map.of());
        var targetPins = NativeParameterPins.read(artifact, targetContext, Map.of());
        sourcePins.requireMatch(pins(artifact, sensor(prioritiser(Attitude.HOSTILE, Attitude.NEUTRAL))));
        boolean rejected = rejectBeforeWrite(artifact, sourcePins, targetPins);
        var collectorA = pins(artifact, sensor(sourcePrioritiser, new EncounterMemberCollector(12)));
        var collectorB = pins(artifact, sensor(sourcePrioritiser, new EncounterMemberCollector(24)));
        boolean collectorsRejected = rejectBeforeWrite(artifact, collectorA, collectorB)
                && rejectBeforeWrite(artifact, sourcePins, pins(artifact, sensor(sourcePrioritiser, new CombatTargetCollector())));
        var evidence = new Evidence(sourceContext.snapshot().equals(targetContext.snapshot()),
                sourcePins.objects().get("node/0").fields().equals(targetPins.objects().get("node/0").fields()),
                sourcePins.equals(targetPins), hostilePriority(sourcePrioritiser), hostilePriority(targetPrioritiser), true, rejected, collectorsRejected);
        if (!evidence.sameContext || !evidence.sameScalarPins || evidence.sameParameters || evidence.sourceHostilePriority != 0
                || evidence.targetHostilePriority != 1 || !rejected || !collectorsRejected) throw new IllegalStateException("Native sensor configuration guard failed");
        return evidence;
    }
    private static boolean rejectBeforeWrite(NativeTimerCheckpoint.VerifiedArtifact artifact, NativeParameterPins.Snapshot source, NativeParameterPins.Snapshot target) {
        var timer = new Timer(); timer.start(37, 37, 12, 80, 2, false); var timers = new Timers(new Timer[]{timer});
        var scope = new NativeTimerCheckpoint.Scope(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID(), RoleProbeProfile.FOX);
        var checkpoint = NativeTimerCheckpoint.capture(artifact, scope, timers); timer.setValue(4);
        try {
            NativeAiCheckpoint.applyAfterPreflight(List.of(() -> checkpoint.prepareRestore(scope, timers), () -> { source.requireMatch(target); return () -> { }; }));
            return false;
        } catch (IllegalArgumentException expected) { return timer.getValue() == 4; }
    }
    private static NativeParameterPins.Snapshot pins(NativeTimerCheckpoint.VerifiedArtifact artifact, SensorEntity sensor) {
        return NativeParameterPins.read(artifact, NativeBindingContext.read(artifact, roots(sensor), Map.of()), Map.of());
    }
    private static int hostilePriority(SensorEntityPrioritiserAttitude object) {
        try {
            var field = SensorEntityPrioritiserAttitude.class.getDeclaredField("attitudeToPriority"); field.setAccessible(true);
            return ((int[])field.get(object))[Attitude.HOSTILE.ordinal()];
        } catch (ReflectiveOperationException failure) { throw new IllegalArgumentException("Cannot inspect native priority", failure); }
    }
    private static SensorEntityPrioritiserAttitude prioritiser(Attitude... configuredOrder) {
        return new SensorEntityPrioritiserAttitude(new BuilderSensorEntityPrioritiserAttitude() {
            @Override public Attitude[] getPrioritisedAttitudes(BuilderSupport ignored) { return configuredOrder; }
        }, null);
    }
    private static SensorEntity sensor(ISensorEntityPrioritiser configuredPrioritiser) {
        return sensor(configuredPrioritiser, ISensorEntityCollector.DEFAULT);
    }
    private static SensorEntity sensor(ISensorEntityPrioritiser configuredPrioritiser, ISensorEntityCollector configuredCollector) {
        return new SensorEntity(new BuilderSensorEntity() {
            @Override public ISensorEntityPrioritiser getPrioritiser(BuilderSupport ignored) { return configuredPrioritiser; }
            @Override public ISensorEntityCollector getCollector(BuilderSupport ignored) { return configuredCollector; }
            @Override public IEntityFilter[] getFilters(BuilderSupport ignored, ISensorEntityPrioritiser p, ComponentContext context) {
                return new IEntityFilter[]{new EntityFilterAttitude(new Attitude[]{Attitude.HOSTILE, Attitude.NEUTRAL})};
            }
            @Override public boolean getOnce() { return false; }
            @Override public double getRange(BuilderSupport ignored) { return 20; }
            @Override public double getMinRange(BuilderSupport ignored) { return 0; }
            @Override public boolean isLockOnTarget(BuilderSupport ignored) { return false; }
            @Override public boolean isLockRebind(BuilderSupport ignored) { return false; }
            @Override public boolean isMultiTarget(BuilderSupport ignored) { return false; }
            @Override public boolean isAutoUnlockTarget(BuilderSupport ignored) { return false; }
            @Override public boolean isOnlyLockedTarget(BuilderSupport ignored) { return false; }
            @Override public boolean isUseProjectedDistance(BuilderSupport ignored) { return false; }
            @Override public int getLockedTargetSlot(BuilderSupport ignored) { return Integer.MIN_VALUE; }
            @Override public int getIgnoredTargetSlot(BuilderSupport ignored) { return Integer.MIN_VALUE; }
            @Override public boolean isGetPlayers(BuilderSupport ignored) { return true; }
            @Override public boolean isGetNPCs(BuilderSupport ignored) { return true; }
            @Override public boolean isExcludeOwnType(BuilderSupport ignored) { return false; }
        }, null);
    }
    private static Map<String, IAnnotatedComponent> roots(IAnnotatedComponent node) {
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", node); roots.put("interaction", null); roots.put("death", null); return roots;
    }
}
