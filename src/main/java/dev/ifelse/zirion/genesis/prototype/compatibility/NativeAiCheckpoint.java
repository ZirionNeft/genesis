package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.role.Role;
import com.hypixel.hytale.server.npc.role.support.StateSupport;
import com.hypixel.hytale.server.npc.role.support.EntitySupport;
import org.bson.*;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** One laboratory capture/preflight for SELECTED AI fields. Not a complete AI rollback or durable checkpoint. */
record NativeAiCheckpoint(BoundTimerCheckpoint timers, NativeTransitionCheckpoint transitions,
                          NativeStateCore.Snapshot state, NativeInstructionFlags.Snapshot instructions, NativeActionQueues.Snapshot queues, NativeActionDelays.Snapshot delays, NativeMotionState.Snapshot motion, NativeRandomizedState.Snapshot randomized, NativeBindingContext.Snapshot context, NativeParameterPins.Snapshot parameters) {
    static final int MAX_BYTES = 2_097_152;
    NativeAiCheckpoint {
        Objects.requireNonNull(timers); Objects.requireNonNull(transitions); Objects.requireNonNull(state); Objects.requireNonNull(instructions); Objects.requireNonNull(queues); Objects.requireNonNull(delays); Objects.requireNonNull(motion); Objects.requireNonNull(randomized); Objects.requireNonNull(context); Objects.requireNonNull(parameters);
        if (!timers.memory().scope().equals(transitions.scope()) || !timers.layout().graphSha256().equals(instructions.graph()) || !instructions.graph().equals(queues.graph()) || !instructions.graph().equals(delays.graph()) || !instructions.graph().equals(motion.graph()) || !instructions.graph().equals(randomized.graph()) || !instructions.graph().equals(context.graph())) {
            throw new IllegalArgumentException("Mixed AI checkpoint scope/graph");
        }
        queues.validateTransitions(transitions);
        parameters.validateContext(context);
    }
    static NativeAiCheckpoint capture(NativeTimerCheckpoint.VerifiedArtifact artifact, NativeTimerCheckpoint.Scope scope,
                                      Role role, StateSupport support, Timers timers, EntitySupport entitySupport) {
        Objects.requireNonNull(support);
        var roots = NativeTimerLayout.roots(artifact, role, support.getStateTransitionController());
        var context = NativeBindingContext.read(artifact, roots, Map.of("role", role));
        return new NativeAiCheckpoint(new BoundTimerCheckpoint(NativeTimerLayout.inspect(artifact, roots, timers), NativeTimerCheckpoint.capture(artifact, scope, timers)),
                NativeTransitionCheckpoint.capture(artifact, scope, support.getStateTransitionController()), NativeStateCore.capture(artifact, support),
                NativeInstructionFlags.read(artifact, roots).snapshot(), NativeActionQueues.read(artifact, roots).snapshot(), NativeActionDelays.read(artifact, roots, entitySupport).snapshot(), NativeMotionState.read(artifact, roots).snapshot(), NativeRandomizedState.read(artifact, roots).snapshot(), context.snapshot(), NativeParameterPins.read(artifact, context, Map.of("role", role)));
    }
    void restore(NativeTimerCheckpoint.VerifiedArtifact artifact, NativeTimerCheckpoint.Scope scope,
                 Role role, StateSupport support, Timers targetTimers, EntitySupport entitySupport) {
        if (!transitions.scope().equals(scope)) throw new IllegalArgumentException("AI checkpoint scope mismatch");
        var roots = NativeTimerLayout.roots(artifact, role, support.getStateTransitionController());
        var targetContext = NativeBindingContext.read(artifact, roots, Map.of("role", role));
        // No writes until ALL ten preflights succeed. These ephemeral closures are executed immediately in the same world callback.
        applyAfterPreflight(List.of(
                () -> { context.requireMatch(targetContext.snapshot()); return () -> { }; },
                () -> { parameters.requireMatch(NativeParameterPins.read(artifact, targetContext, Map.of("role", role))); return () -> { }; },
                () -> state.prepareRestore(artifact, support),
                () -> transitions.prepareRestore(artifact, scope, support.getStateTransitionController()),
                () -> timers.prepareRestore(scope, NativeTimerLayout.inspect(artifact, roots, targetTimers), targetTimers),
                () -> instructions.prepareRestore(NativeInstructionFlags.read(artifact, roots)),
                () -> queues.prepareRestore(NativeActionQueues.read(artifact, roots)),
                () -> delays.prepareRestore(NativeActionDelays.read(artifact, roots, entitySupport)),
                () -> motion.prepareRestore(NativeMotionState.read(artifact, roots)),
                () -> randomized.prepareRestore(NativeRandomizedState.read(artifact, roots))));
    }
    static void applyAfterPreflight(List<java.util.function.Supplier<Runnable>> preflights) {
        var writes = preflights.stream().map(java.util.function.Supplier::get).map(Objects::requireNonNull).toList();
        writes.forEach(Runnable::run);
    }
    String encode() {
        var json = new BsonDocument("Schema", new BsonInt32(12)).append("Timers", BsonDocument.parse(timers.encode()))
                .append("Transitions", BsonDocument.parse(transitions.encode())).append("State", state.bson()).append("Instructions", instructions.bson()).append("Queues", queues.bson()).append("Delays", delays.bson()).append("Motion", motion.bson()).append("Randomized", randomized.bson()).append("Context", context.bson()).append("Parameters", parameters.bson()).toJson();
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Oversized AI checkpoint");
        return json;
    }
    static NativeAiCheckpoint decode(NativeTimerCheckpoint.VerifiedArtifact artifact, String json) {
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Missing/oversized AI checkpoint");
        try {
            var doc = BsonDocument.parse(json); NativeTransitionGraph.keys(doc, "Schema", "Timers", "Transitions", "State", "Instructions", "Queues", "Delays", "Motion", "Randomized", "Context", "Parameters");
            if (doc.getInt32("Schema").getValue() != 12) throw new IllegalArgumentException("Unknown AI checkpoint schema");
            return new NativeAiCheckpoint(BoundTimerCheckpoint.decode(artifact, doc.getDocument("Timers").toJson()),
                    NativeTransitionCheckpoint.decode(artifact, doc.getDocument("Transitions").toJson()), NativeStateCore.Snapshot.decode(doc.getDocument("State")),
                    NativeInstructionFlags.Snapshot.decode(doc.getDocument("Instructions")), NativeActionQueues.Snapshot.decode(doc.getDocument("Queues")), NativeActionDelays.Snapshot.decode(doc.getDocument("Delays")), NativeMotionState.Snapshot.decode(doc.getDocument("Motion")), NativeRandomizedState.Snapshot.decode(doc.getDocument("Randomized")), NativeBindingContext.Snapshot.decode(doc.getDocument("Context")), NativeParameterPins.Snapshot.decode(doc.getDocument("Parameters")));
        } catch (RuntimeException error) { throw new IllegalArgumentException("Invalid AI checkpoint", error); }
    }
}
