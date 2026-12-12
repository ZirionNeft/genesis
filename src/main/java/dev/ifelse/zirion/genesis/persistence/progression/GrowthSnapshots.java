package dev.ifelse.zirion.genesis.persistence.progression;

import com.google.gson.Gson;
import com.google.gson.JsonParseException;
import dev.ifelse.zirion.genesis.core.code.ImmutableBytes;
import dev.ifelse.zirion.genesis.core.progression.GrowthClock.Checkpoint;
import dev.ifelse.zirion.genesis.core.progression.GrowthProgress.Stage;
import dev.ifelse.zirion.genesis.core.progression.GrowthProgress.State;
import dev.ifelse.zirion.genesis.core.progression.GrowthRules.Action;
import dev.ifelse.zirion.genesis.core.progression.GrowthRules.Needs;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.Collectors;

/** Closed internal row and operation encodings, distinct from public data and GEN1. */
final class GrowthSnapshots {
    private static final Gson JSON = new Gson();
    private static final int MAX_ROW_BYTES = 16_384;
    private static final int MAX_WORK_DIGITS = 4_096;

    private record Snapshot(UUID creature, String through, boolean absent, Stage stage, BigDecimal work,
                            long activeNanos, Needs needs, int bond, List<String> milestones, Map<String, String> availableAt) {}

    private GrowthSnapshots() {}

    static ImmutableBytes encode(UUID creature, Checkpoint checkpoint) {
        var state = checkpoint.growth();
        checkWork(state.work());
        var availableAt = new TreeMap<String, String>();
        state.availableAt().forEach((action, instant) -> availableAt.put(action.id(), instant.toString()));
        var milestones = state.milestones().stream().map(Action::id).sorted().toList();
        return bytes(new Snapshot(creature, checkpoint.through().toString(), checkpoint.absent(), state.stage(), state.work(),
                state.activeSinceDecay().toNanos(), state.needs(), state.bond(), milestones, availableAt));
    }

    static Checkpoint decode(UUID creature, ImmutableBytes payload) {
        if (payload.size() > MAX_ROW_BYTES) throw new IllegalArgumentException("Growth row too large");
        Snapshot saved;
        try {
            saved = JSON.fromJson(new String(payload.copy(), StandardCharsets.UTF_8), Snapshot.class);
        } catch (JsonParseException malformed) {
            throw new IllegalArgumentException("Malformed growth snapshot", malformed);
        }
        if (saved == null || !creature.equals(saved.creature())) throw new IllegalArgumentException("Growth row identity differs");
        checkWork(saved.work());
        var availableAt = new EnumMap<Action, Instant>(Action.class);
        saved.availableAt().forEach((id, instant) -> availableAt.put(action(id), Instant.parse(instant)));
        var milestones = saved.milestones().stream().map(GrowthSnapshots::action).collect(Collectors.toUnmodifiableSet());
        var state = new State(saved.stage(), saved.work(), Duration.ofNanos(saved.activeNanos()), saved.needs(),
                saved.bond(), milestones, availableAt);
        var checkpoint = new Checkpoint(state, Instant.parse(saved.through()), saved.absent());
        if (!encode(creature, checkpoint).equals(payload)) throw new IllegalArgumentException("Unknown or noncanonical growth snapshot");
        return checkpoint;
    }

    static ImmutableBytes bytes(Object value) {
        return new ImmutableBytes(JSON.toJson(value).getBytes(StandardCharsets.UTF_8));
    }

    static <T> T canonical(ImmutableBytes payload, Class<T> type) {
        var value = JSON.fromJson(new String(payload.copy(), StandardCharsets.UTF_8), type);
        if (value == null || !bytes(value).equals(payload)) throw new IllegalArgumentException("Invalid progression snapshot");
        return value;
    }

    private static void checkWork(BigDecimal work) {
        if (work == null || work.precision() > MAX_WORK_DIGITS || Math.abs((long) work.scale()) > MAX_WORK_DIGITS) {
            throw new IllegalArgumentException("Invalid growth work encoding");
        }
    }

    private static Action action(String id) {
        return Arrays.stream(Action.values()).filter(action -> action.id().equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Unknown care action"));
    }
}
