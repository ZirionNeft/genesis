package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.role.support.StateSupport;
import com.hypixel.hytale.server.npc.asset.builder.StateMappingHelper;
import it.unimi.dsi.fastutil.ints.Int2IntMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import org.bson.*;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.*;

/** Selected StateSupport memory only. Interaction refs, busy rules and other subsystems are outside this codec. */
final class NativeStateCore {
    private NativeStateCore() { }
    record State(int id, String name, List<String> subStates) {
        State {
            subStates = List.copyOf(subStates);
            if (id < 0 || id > 65535 || name == null || name.isBlank() || name.length() > 256
                    || subStates.size() > 128 || new HashSet<>(subStates).size() != subStates.size()
                    || subStates.stream().anyMatch(s -> s.isBlank() || s.length() > 256)) throw new IllegalArgumentException("Invalid native state mapping");
        }
    }
    record Shape(List<State> states, int start, int startSub, Optional<Integer> localDefault,
                 List<Integer> localKeys, boolean resetPresent, List<Integer> resetKeys) {
        Shape {
            states = List.copyOf(states); localKeys = List.copyOf(localKeys); resetKeys = List.copyOf(resetKeys); Objects.requireNonNull(localDefault);
            if (states.isEmpty() || states.size() > 128 || localKeys.size() > 256 || resetKeys.size() > 256
                    || new HashSet<>(states.stream().map(State::id).toList()).size() != states.size()
                    || new HashSet<>(states.stream().map(State::name).toList()).size() != states.size()
                    || !sortedUnique(localKeys) || !sortedUnique(resetKeys)
                    || (!localDefault.isPresent() && !localKeys.isEmpty()) || (!resetPresent && !resetKeys.isEmpty())
                    || !localKeys.containsAll(resetKeys)) throw new IllegalArgumentException("Invalid StateSupport shape");
            if (!states.stream().map(State::id).toList().equals(states.stream().map(State::id).sorted().toList())) throw new IllegalArgumentException("Unsorted state mapping");
            validateState(states, start, startSub);
        }
    }
    record Memory(int state, int subState, Map<Integer, Integer> locals, boolean clearOnce, boolean clearHead, boolean clearBody) {
        Memory {
            locals = Collections.unmodifiableMap(new TreeMap<>(locals));
            if (locals.size() > 256 || locals.values().stream().anyMatch(Objects::isNull)) throw new IllegalArgumentException("Invalid local-state values");
        }
    }
    record Snapshot(Shape shape, Memory memory) {
        Snapshot {
            Objects.requireNonNull(shape); Objects.requireNonNull(memory); validateState(shape.states, memory.state, memory.subState);
            if (!memory.locals.keySet().equals(new HashSet<>(shape.localKeys))) throw new IllegalArgumentException("Local-state keys mismatch");
        }
        BsonDocument bson() {
            return new BsonDocument("States", new BsonArray(shape.states.stream().map(s -> new BsonDocument("Id", new BsonInt32(s.id))
                    .append("Name", new BsonString(s.name)).append("Subs", new BsonArray(s.subStates.stream().map(BsonString::new).toList()))).toList()))
                    .append("Start", new BsonInt32(shape.start)).append("StartSub", new BsonInt32(shape.startSub))
                    .append("LocalDefault", shape.localDefault.<BsonValue>map(BsonInt32::new).orElse(BsonNull.VALUE))
                    .append("LocalKeys", ints(shape.localKeys)).append("ResetPresent", BsonBoolean.valueOf(shape.resetPresent)).append("ResetKeys", ints(shape.resetKeys))
                    .append("State", new BsonInt32(memory.state)).append("Sub", new BsonInt32(memory.subState))
                    .append("Locals", new BsonArray(memory.locals.entrySet().stream().map(e -> new BsonDocument("Key", new BsonInt32(e.getKey())).append("Value", new BsonInt32(e.getValue()))).toList()))
                    .append("ClearOnce", BsonBoolean.valueOf(memory.clearOnce)).append("ClearHead", BsonBoolean.valueOf(memory.clearHead)).append("ClearBody", BsonBoolean.valueOf(memory.clearBody));
        }
        static Snapshot decode(BsonDocument doc) {
            NativeTransitionGraph.keys(doc, "States", "Start", "StartSub", "LocalDefault", "LocalKeys", "ResetPresent", "ResetKeys", "State", "Sub", "Locals", "ClearOnce", "ClearHead", "ClearBody");
            var states = doc.getArray("States").stream().map(v -> {
                var s = v.asDocument(); NativeTransitionGraph.keys(s, "Id", "Name", "Subs");
                return new State(s.getInt32("Id").getValue(), s.getString("Name").getValue(), s.getArray("Subs").stream().map(BsonValue::asString).map(BsonString::getValue).toList());
            }).toList();
            var locals = new TreeMap<Integer, Integer>();
            for (var value : doc.getArray("Locals")) {
                var e = value.asDocument(); NativeTransitionGraph.keys(e, "Key", "Value");
                if (locals.put(e.getInt32("Key").getValue(), e.getInt32("Value").getValue()) != null) throw new IllegalArgumentException("Duplicate local-state key");
            }
            return new Snapshot(new Shape(states, doc.getInt32("Start").getValue(), doc.getInt32("StartSub").getValue(),
                    doc.isNull("LocalDefault") ? Optional.empty() : Optional.of(doc.getInt32("LocalDefault").getValue()),
                    readInts(doc, "LocalKeys"), doc.getBoolean("ResetPresent").getValue(), readInts(doc, "ResetKeys")),
                    new Memory(doc.getInt32("State").getValue(), doc.getInt32("Sub").getValue(), locals,
                            doc.getBoolean("ClearOnce").getValue(), doc.getBoolean("ClearHead").getValue(), doc.getBoolean("ClearBody").getValue()));
        }
        Runnable prepareRestore(NativeTimerCheckpoint.VerifiedArtifact artifact, StateSupport target) {
            if (!shape.equals(capture(artifact, target).shape)) throw new IllegalArgumentException("State mapping/local layout changed");
            var locals = (Int2IntMap)Access.LOCALS.get(target);
            return () -> {
                // skipTransition=true: no actions/events and no implicit clearOnce. Restore the pending flag exactly afterwards.
                target.setState(memory.state, memory.subState, false, true);
                if (locals != null) memory.locals.forEach((key, value) -> locals.put(key.intValue(), value.intValue()));
                Access.CLEAR_ONCE.set(target, memory.clearOnce);
                target.setClearHeadMotion(memory.clearHead); target.setClearBodyMotion(memory.clearBody);
            };
        }
    }
    static Snapshot capture(NativeTimerCheckpoint.VerifiedArtifact artifact, StateSupport state) {
        Objects.requireNonNull(artifact);
        if (state == null || state.getClass() != StateSupport.class) throw new IllegalArgumentException("Missing/unknown StateSupport");
        var helper = state.getStateHelper(); var ids = helper.getAllMainStates();
        if (helper.getClass() != StateMappingHelper.class) throw new IllegalArgumentException("Unknown state mapping helper");
        if (ids == null || ids.length > 128) throw new IllegalArgumentException("State mapping not compiled/bounded");
        var states = new ArrayList<State>();
        var subMaps = (Int2ObjectOpenHashMap<?>)Access.SUB_MAPS.get(helper);
        for (int id : Arrays.stream(ids).sorted().toArray()) {
            if (subMaps == null || !subMaps.containsKey(id)) { states.add(new State(id, helper.getStateName(id), List.of())); continue; }
            int highest = helper.getHighestSubStateIndex(id);
            if (highest < 0 || highest >= 128) throw new IllegalArgumentException("Unsupported substate mapping");
            var subs = new ArrayList<String>(); for (int i = 0; i <= highest; i++) subs.add(helper.getSubStateName(id, i));
            states.add(new State(id, helper.getStateName(id), subs));
        }
        var locals = (Int2IntMap)Access.LOCALS.get(state); var memory = new TreeMap<Integer, Integer>();
        if (locals != null) {
            if (locals.size() > 256) throw new IllegalArgumentException("Too many component-local states");
            locals.forEach((key, value) -> memory.put(key, value));
        }
        var reset = (BitSet)Access.RESET.get(state);
        if (reset != null && reset.length() > 65536) throw new IllegalArgumentException("Unsupported reset-state bitmap");
        var shape = new Shape(states, (int)Access.START.get(state), (int)Access.START_SUB.get(state),
                locals == null ? Optional.empty() : Optional.of(locals.defaultReturnValue()), List.copyOf(memory.keySet()),
                reset != null, reset == null ? List.of() : reset.stream().boxed().toList());
        return new Snapshot(shape, new Memory(state.getStateIndex(), state.getSubStateIndex(), memory,
                (boolean)Access.CLEAR_ONCE.get(state), state.isClearHeadMotion(), state.isClearBodyMotion()));
    }
    static void verifyAccess(NativeTimerCheckpoint.VerifiedArtifact artifact) throws IOException {
        Objects.requireNonNull(artifact);
        try { Objects.requireNonNull(Access.CLEAR_ONCE); Objects.requireNonNull(Access.START_SUB); }
        catch (RuntimeException | LinkageError failure) { throw new IOException("Native StateSupport access unavailable", failure); }
    }
    static void seedFixture(NativeTimerCheckpoint.VerifiedArtifact artifact, StateSupport state) {
        var before = capture(artifact, state);
        state.setClearBodyMotion(true); state.setClearHeadMotion(true); Access.CLEAR_ONCE.set(state, true);
        // Component-local values are left intact: their per-component symbolic schemas are not yet captured.
        var next = before.shape.states.stream().filter(s -> s.id != before.memory.state && !s.subStates.isEmpty()).findFirst();
        if (next.isPresent()) {
            var alternate = next.orElseThrow();
            state.setState(alternate.id, 0, false, true);
            if (state.getStateTransitionController() != null) state.getStateTransitionController().initiateStateTransition(before.memory.state, alternate.id);
        }
    }
    private static boolean sortedUnique(List<Integer> keys) {
        return keys.stream().allMatch(k -> k != null && k >= 0 && k <= 65535) && keys.equals(keys.stream().distinct().sorted().toList());
    }
    private static void validateState(List<State> states, int state, int subState) {
        var found = states.stream().filter(s -> s.id == state).findFirst().orElseThrow(() -> new IllegalArgumentException("Unknown state index"));
        if (subState < 0 || subState >= found.subStates.size()) throw new IllegalArgumentException("Unknown substate index");
    }
    private static BsonArray ints(List<Integer> values) { return new BsonArray(values.stream().map(BsonInt32::new).toList()); }
    private static List<Integer> readInts(BsonDocument doc, String key) { return doc.getArray(key).stream().map(BsonValue::asInt32).map(BsonInt32::getValue).toList(); }
    private static final class Access {
        static final VarHandle LOCALS = field("componentLocalStateMachines", Int2IntMap.class), RESET = field("localStateMachineAutoResetStates", BitSet.class),
                CLEAR_ONCE = field("needClearOnce", boolean.class), START = field("startState", int.class), START_SUB = field("startSubState", int.class);
        static final VarHandle SUB_MAPS = field(StateMappingHelper.class, "subStateMap", Int2ObjectOpenHashMap.class);
        static VarHandle field(String name, Class<?> type) {
            return field(StateSupport.class, name, type);
        }
        static VarHandle field(Class<?> owner, String name, Class<?> type) {
            if (!owner.getProtectionDomain().getCodeSource().getLocation().equals(com.hypixel.hytale.server.npc.util.Timer.class.getProtectionDomain().getCodeSource().getLocation())) {
                throw new IllegalStateException("Mixed StateSupport artifacts");
            }
            try { return MethodHandles.privateLookupIn(owner, MethodHandles.lookup()).findVarHandle(owner, name, type); }
            catch (ReflectiveOperationException error) { throw new ExceptionInInitializerError(error); }
        }
    }
}
