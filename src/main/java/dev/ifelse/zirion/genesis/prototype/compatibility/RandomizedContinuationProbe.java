package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.component.Ref;
import com.hypixel.hytale.component.Store;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import com.hypixel.hytale.server.npc.NPCPlugin;
import com.hypixel.hytale.server.npc.asset.builder.BuilderSupport;
import com.hypixel.hytale.server.npc.corecomponents.timer.SensorTimer;
import com.hypixel.hytale.server.npc.corecomponents.timer.builders.BuilderSensorTimer;
import com.hypixel.hytale.server.npc.instructions.*;
import com.hypixel.hytale.server.npc.instructions.builders.*;
import com.hypixel.hytale.server.npc.util.IAnnotatedComponent;
import com.hypixel.hytale.server.npc.util.Timer;
import com.hypixel.hytale.server.npc.util.expression.ExecutionContext;

import java.util.*;

/** Detached, actionless native instructions in the opt-in lab. Requires the real NPC plugin; never substitutes one in JUnit. */
final class RandomizedContinuationProbe {
    private RandomizedContinuationProbe() { }
    record Evidence(int selected, double before, double after, boolean targetHolderRebound, int rejectedBindings) { }

    static Evidence run(NativeTimerCheckpoint.VerifiedArtifact artifact, Ref<EntityStore> ref, Store<EntityStore> store) {
        var execution = new ExecutionSupport(); execution.populateFromEntity(ref, store);
        var debug = execution.getDebugSupport();
        if (debug.isTraceFail() || debug.isTraceSensorFails()) throw new IllegalArgumentException("Probe requires non-mutating debug settings");
        var source = instruction(true, 4, 4, 1, 3); var sourceView = read(artifact, source);
        new NativeRandomizedState.Snapshot(sourceView.snapshot().graph(), sourceView.snapshot().bindings(), List.of(new NativeRandomizedState.Memory(1, 3.75)))
                .prepareRestore(sourceView).run();
        source.execute(ref, execution, 0.25, store);
        var saved = NativeRandomizedState.Snapshot.decode(read(artifact, source).snapshot().bson());
        require(saved.memory().equals(List.of(new NativeRandomizedState.Memory(1, 3.5))), "Source native countdown/selection changed");
        var target = instruction(true, 4, 4, 1, 3); var targetView = read(artifact, target);
        require(targetView.snapshot().memory().equals(List.of(new NativeRandomizedState.Memory(-1, 0))), "New target was not initial");
        saved.prepareRestore(targetView).run();
        require(saved.equals(read(artifact, target).snapshot()), "Selected holder not rebound");
        boolean rebound = sourceView.holders().getFirst().get(1) != targetView.holders().getFirst().get(1);
        require(rebound, "Source holder reused on target");
        target.execute(ref, execution, 0.25, store);
        var after = read(artifact, target).snapshot().memory().getFirst();
        require(after.equals(new NativeRandomizedState.Memory(1, 3.25)), "Native execution reselected/reset instead of continuing");
        require(saved.equals(read(artifact, source).snapshot()), "Target execution changed source");
        target.clearOnce();
        require(read(artifact, target).snapshot().memory().getFirst().equals(new NativeRandomizedState.Memory(-1, 3.25)), "Native reset changed timeout");
        int rejected = 0;
        for (var changed : List.of(instruction(false, 4, 4, 1, 3), instruction(true, 4, 5, 1, 3), instruction(true, 4, 4, 2, 3))) {
            var view = read(artifact, changed);
            boolean denied = false;
            try { saved.prepareRestore(view); } catch (IllegalArgumentException expected) { denied = true; }
            require(denied && view.snapshot().equals(read(artifact, changed).snapshot()), "Changed binding was not rejected before writing"); rejected++;
        }
        var keep = instruction(false, 4, 4, 1, 3); var keepView = read(artifact, keep);
        new NativeRandomizedState.Snapshot(keepView.snapshot().graph(), keepView.snapshot().bindings(), List.of(new NativeRandomizedState.Memory(1, 3.5)))
                .prepareRestore(keepView).run();
        keep.clearOnce(); require(read(artifact, keep).snapshot().memory().getFirst().selected() == 1, "Reset=false lost selected branch");
        for (double[] weights : List.of(new double[0], new double[]{7})) {
            var simple = read(artifact, instruction(true, 4, 4, weights)).snapshot();
            require(simple.equals(NativeRandomizedState.Snapshot.decode(simple.bson())), "Native empty/singleton map round trip failed");
        }
        return new Evidence(after.selected(), saved.memory().getFirst().timeout(), after.timeout(), rebound, rejected);
    }
    private static InstructionRandomized instruction(boolean reset, double min, double max, double... weights) {
        var builder = new BuilderInstructionRandomized() {
            @Override public boolean getResetOnStateChange(BuilderSupport ignored) { return reset; }
            @Override public double[] getExecuteFor(BuilderSupport ignored) { return new double[]{min, max}; }
            @Override public double getChance(BuilderSupport ignored) { return 1; }
            @Override public boolean isInvertTreeModeResult(BuilderSupport ignored) { return false; }
        };
        var support = new BuilderSupport(NPCPlugin.get().getBuilderManager(), null, new ExecutionContext(), builder, null);
        var children = new Instruction[weights.length];
        for (int i = 0; i < weights.length; i++) {
            final double weight = weights[i];
            var child = new BuilderInstruction() {
                @Override public double getChance(BuilderSupport ignored) { return weight; }
                @Override public boolean isInvertTreeModeResult(BuilderSupport ignored) { return false; }
            };
            children[i] = new Instruction(child, rejectingSensor(), Instruction.EMPTY_ARRAY, support);
        }
        return new InstructionRandomized(builder, rejectingSensor(), children, support);
    }
    private static SensorTimer rejectingSensor() {
        return new SensorTimer(new BuilderSensorTimer() {
            @Override public Timer getTimer(BuilderSupport ignored) { return new Timer(); }
            @Override public double[] getRemainingTimeRange(BuilderSupport ignored) { return new double[]{0, Double.MAX_VALUE}; }
            @Override public Timer.TimerState getTimerState() { return Timer.TimerState.RUNNING; }
        }, null);
    }
    private static NativeRandomizedState.View read(NativeTimerCheckpoint.VerifiedArtifact artifact, InstructionRandomized node) {
        var roots = new TreeMap<String, IAnnotatedComponent>(); roots.put("main", node); roots.put("interaction", null); roots.put("death", null);
        return NativeRandomizedState.read(artifact, roots);
    }
    private static void require(boolean condition, String message) { if (!condition) throw new IllegalStateException(message); }
}
