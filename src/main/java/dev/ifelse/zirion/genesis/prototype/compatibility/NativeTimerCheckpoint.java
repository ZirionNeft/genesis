package dev.ifelse.zirion.genesis.prototype.compatibility;

import com.hypixel.hytale.server.npc.components.Timers;
import com.hypixel.hytale.server.npc.util.Timer;
import org.bson.*;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;

/** Lab-only, independent timer memory. No durable checkpoint, elapsed-time policy or adoption qualification. */
final class NativeTimerCheckpoint {
    static final String SERVER_SHA256 = "53c45cdc641b88372d38ac701c437ca5779d5d55ea830c67df4752edab4f848f";
    static final int MAX_BYTES = 65_536;
    private static final int MAX_TIMERS = 64;
    private static final Set<String> ROOT_KEYS = Set.of("Schema", "ServerSha256", "World", "Entity", "Operation", "SourceRole", "Timers");
    private static final Set<String> TIMER_KEYS = Set.of("Value", "MinRestartValue", "MaxValue", "Rate", "Repeating", "State", "Initialised");

    /** Created only after checking the actual native artifact, outside the world thread. */
    static final class VerifiedArtifact { private VerifiedArtifact() { } }

    record Scope(UUID world, UUID entity, UUID operation, RoleProbeProfile profile) {
        Scope { Objects.requireNonNull(world); Objects.requireNonNull(entity); Objects.requireNonNull(operation); Objects.requireNonNull(profile); }
    }

    private record Memory(double value, double minRestartValue, double maxValue, double rate,
                          boolean repeating, Timer.TimerState state, boolean initialised) {
        Memory {
            if (!Double.isFinite(value) || !Double.isFinite(minRestartValue) || !Double.isFinite(maxValue) || !Double.isFinite(rate)
                    || state == null || state == Timer.TimerState.ANY) throw new IllegalArgumentException("Unsupported timer memory");
        }
        static Memory read(Timer timer) {
            return new Memory((double)Fields.VALUE.get(timer), (double)Fields.MIN.get(timer), (double)Fields.MAX.get(timer),
                    (double)Fields.RATE.get(timer), (boolean)Fields.REPEATING.get(timer),
                    (Timer.TimerState)Fields.STATE.get(timer), (boolean)Fields.INITIALISED.get(timer));
        }
        void write(Timer timer) {
            // Preserve the target objects referenced by the newly built instructions; never replace their timers.
            Fields.VALUE.set(timer, value); Fields.MIN.set(timer, minRestartValue); Fields.MAX.set(timer, maxValue);
            Fields.RATE.set(timer, rate); Fields.REPEATING.set(timer, repeating); Fields.STATE.set(timer, state);
            Fields.INITIALISED.set(timer, initialised);
        }
        BsonDocument bson() {
            return new BsonDocument("Value", new BsonDouble(value)).append("MinRestartValue", new BsonDouble(minRestartValue))
                    .append("MaxValue", new BsonDouble(maxValue)).append("Rate", new BsonDouble(rate))
                    .append("Repeating", BsonBoolean.valueOf(repeating)).append("State", new BsonString(state.name()))
                    .append("Initialised", BsonBoolean.valueOf(initialised));
        }
        static Memory decode(BsonDocument doc) {
            if (!TIMER_KEYS.equals(doc.keySet())) throw new IllegalArgumentException("Unknown timer fields");
            return new Memory(doc.getDouble("Value").getValue(), doc.getDouble("MinRestartValue").getValue(),
                    doc.getDouble("MaxValue").getValue(), doc.getDouble("Rate").getValue(), doc.getBoolean("Repeating").getValue(),
                    Timer.TimerState.valueOf(doc.getString("State").getValue()), doc.getBoolean("Initialised").getValue());
        }
    }

    private final Scope scope;
    private final Optional<List<Memory>> memory;

    private NativeTimerCheckpoint(Scope scope, Optional<List<Memory>> memory) {
        this.scope = Objects.requireNonNull(scope);
        this.memory = memory.map(List::copyOf);
        if (this.memory.isPresent() && this.memory.get().size() > MAX_TIMERS) throw new IllegalArgumentException("Too many timers");
    }

    int slotCount() { return memory.map(List::size).orElse(0); }
    Scope scope() { return scope; }

    static VerifiedArtifact verifyArtifact() throws IOException {
        try {
            var source = Timer.class.getProtectionDomain().getCodeSource().getLocation();
            if (!source.equals(Timers.class.getProtectionDomain().getCodeSource().getLocation())) throw new IOException("Mixed native artifacts");
            var file = Path.of(source.toURI());
            var digest = MessageDigest.getInstance("SHA-256");
            try (var input = Files.newInputStream(file)) {
                byte[] buffer = new byte[65_536];
                for (int n; (n = input.read(buffer)) != -1;) digest.update(buffer, 0, n);
            }
            if (!SERVER_SHA256.equals(HexFormat.of().formatHex(digest.digest()))) throw new IOException("Unqualified native artifact");
            Fields.check();
            return new VerifiedArtifact();
        } catch (java.net.URISyntaxException | NoSuchAlgorithmException | LinkageError error) {
            throw new IOException("Native timer access unavailable", error);
        }
    }

    static NativeTimerCheckpoint capture(VerifiedArtifact verified, Scope scope, Timers timers) {
        Objects.requireNonNull(verified);
        var targets = targets(timers);
        return new NativeTimerCheckpoint(scope, targets.map(list -> list.stream().map(Memory::read).toList()));
    }

    /** Caller must enforce world-thread, same NPC, current source-role build and exclusive lab operation. */
    void restore(Scope expected, Timers timers) {
        prepareRestore(expected, timers).run();
    }

    Runnable prepareRestore(Scope expected, Timers timers) {
        if (!scope.equals(expected)) throw new IllegalArgumentException("Timer checkpoint scope mismatch");
        var target = targets(timers);
        if (memory.isPresent() != target.isPresent()
                || (memory.isPresent() && memory.get().size() != target.orElseThrow().size())) {
            throw new IllegalArgumentException("Timer layout mismatch");
        }
        // Validate the WHOLE layout before touching any field. No claim of an ECS transaction.
        return () -> { if (memory.isPresent()) for (int i = 0; i < memory.get().size(); i++) memory.get().get(i).write(target.orElseThrow().get(i)); };
    }

    Set<Integer> differences(NativeTimerCheckpoint current) {
        if (!scope.equals(current.scope)) throw new IllegalArgumentException("Timer checkpoint scope mismatch");
        if (memory.isPresent() != current.memory.isPresent()
                || (memory.isPresent() && memory.get().size() != current.memory.orElseThrow().size())) {
            throw new IllegalArgumentException("Timer layout mismatch");
        }
        var changed = new TreeSet<Integer>();
        if (memory.isPresent()) for (int i = 0; i < memory.get().size(); i++) {
            if (!memory.get().get(i).equals(current.memory.orElseThrow().get(i))) changed.add(i);
        }
        return Collections.unmodifiableSet(changed);
    }

    String encode() {
        var timers = memory.<BsonValue>map(list -> new BsonArray(list.stream().map(Memory::bson).toList())).orElse(BsonNull.VALUE);
        var json = new BsonDocument("Schema", new BsonInt32(1)).append("ServerSha256", new BsonString(SERVER_SHA256))
                .append("World", new BsonString(scope.world.toString())).append("Entity", new BsonString(scope.entity.toString()))
                .append("Operation", new BsonString(scope.operation.toString())).append("SourceRole", new BsonString(scope.profile.sourceRole()))
                .append("Timers", timers).toJson();
        if (json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Oversized timer checkpoint");
        return json;
    }

    static NativeTimerCheckpoint decode(VerifiedArtifact verified, String json) {
        Objects.requireNonNull(verified);
        if (json == null || json.getBytes(StandardCharsets.UTF_8).length > MAX_BYTES) throw new IllegalArgumentException("Missing or oversized timer checkpoint");
        try {
            var doc = BsonDocument.parse(json);
            if (!ROOT_KEYS.equals(doc.keySet()) || doc.getInt32("Schema").getValue() != 1
                    || !SERVER_SHA256.equals(doc.getString("ServerSha256").getValue())) throw new IllegalArgumentException("Timer checkpoint contract mismatch");
            var scope = new Scope(uuid(doc, "World"), uuid(doc, "Entity"), uuid(doc, "Operation"),
                    RoleProbeProfile.fromSourceRole(doc.getString("SourceRole").getValue()));
            var memory = doc.isNull("Timers") ? Optional.<List<Memory>>empty()
                    : Optional.of(doc.getArray("Timers").stream().map(value -> Memory.decode(value.asDocument())).toList());
            return new NativeTimerCheckpoint(scope, memory);
        } catch (RuntimeException error) {
            throw new IllegalArgumentException("Invalid timer checkpoint", error);
        }
    }

    private static UUID uuid(BsonDocument doc, String key) {
        var text = doc.getString(key).getValue(); var uuid = UUID.fromString(text);
        if (!uuid.toString().equals(text)) throw new IllegalArgumentException("Noncanonical checkpoint UUID");
        return uuid;
    }

    private static Optional<List<Timer>> targets(Timers component) {
        if (component == null) return Optional.empty();
        if (component.getClass() != Timers.class) throw new IllegalArgumentException("Unknown Timers implementation");
        var timers = component.getTimers();
        if (timers == null || timers.length > MAX_TIMERS) throw new IllegalArgumentException("Unsupported timer layout");
        var result = new ArrayList<Timer>(timers.length);
        var identities = Collections.newSetFromMap(new IdentityHashMap<Timer, Boolean>());
        for (var timer : timers) {
            if (timer == null || timer.getClass() != Timer.class || !identities.add((Timer)timer)) throw new IllegalArgumentException("Unknown or aliased timer slot");
            result.add((Timer)timer);
        }
        return Optional.of(List.copyOf(result));
    }

    /** Private access is deliberately restricted to this pinned laboratory artifact; no general reflective copier. */
    private static final class Fields {
        static final VarHandle VALUE, MIN, MAX, RATE, REPEATING, STATE, INITIALISED;
        static {
            try {
                var actual = new HashMap<String, Class<?>>();
                for (var field : Timer.class.getDeclaredFields()) {
                    if (!Modifier.isStatic(field.getModifiers())) actual.put(field.getName(), field.getType());
                }
                if (!actual.equals(Map.of("value", double.class, "minRestartValue", double.class, "maxValue", double.class, "rate", double.class,
                        "repeating", boolean.class, "state", Timer.TimerState.class, "initialised", boolean.class))) throw new IllegalStateException("Native timer fields changed");
                var lookup = MethodHandles.privateLookupIn(Timer.class, MethodHandles.lookup());
                VALUE = lookup.findVarHandle(Timer.class, "value", double.class);
                MIN = lookup.findVarHandle(Timer.class, "minRestartValue", double.class);
                MAX = lookup.findVarHandle(Timer.class, "maxValue", double.class);
                RATE = lookup.findVarHandle(Timer.class, "rate", double.class);
                REPEATING = lookup.findVarHandle(Timer.class, "repeating", boolean.class);
                STATE = lookup.findVarHandle(Timer.class, "state", Timer.TimerState.class);
                INITIALISED = lookup.findVarHandle(Timer.class, "initialised", boolean.class);
            } catch (ReflectiveOperationException error) { throw new ExceptionInInitializerError(error); }
        }
        static void check() { Objects.requireNonNull(INITIALISED); }
    }
}
