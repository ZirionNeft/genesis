package dev.ifelse.zirion.genesis.core.progression;

import java.time.Duration;
import java.time.Instant;
import java.util.Objects;

/** Persistent clock transitions for §19. Active time is evidence supplied by the server, not inferred from wall time. */
public final class GrowthClock {
    public record Checkpoint(GrowthProgress.State growth, Instant through, boolean absent) {
        public Checkpoint {
            Objects.requireNonNull(growth);
            Objects.requireNonNull(through);
        }
    }

    public sealed interface Step permits Played, Leave, Return {}

    /** A confirmed interval ending at {@code through}; any uncredited portion advances neither age nor needs. */
    public record Played(Instant through, Duration active) implements Step {
        public Played {
            Objects.requireNonNull(through);
            if (active.isNegative()) throw new IllegalArgumentException("Negative active time");
        }
    }

    /** Opens an absence at the last durable checkpoint. */
    public record Leave() implements Step {}

    /** Closes the entire absence in one transition. */
    public record Return(Instant through) implements Step {
        public Return { Objects.requireNonNull(through); }
    }

    private GrowthClock() {}

    public static Checkpoint apply(GrowthProgress growth, Checkpoint before, Step step) {
        return switch (step) {
            case Played played -> played(growth, before, played);
            case Leave ignored -> {
                if (before.absent()) throw new IllegalStateException("Absence already open");
                yield new Checkpoint(before.growth(), before.through(), true);
            }
            case Return returned -> {
                if (!before.absent()) throw new IllegalStateException("No absence to close");
                var elapsed = elapsed(before, returned.through());
                yield new Checkpoint(growth.advanceOffline(before.growth(), elapsed), returned.through(), false);
            }
        };
    }

    private static Checkpoint played(GrowthProgress growth, Checkpoint before, Played played) {
        if (before.absent() || played.active().compareTo(elapsed(before, played.through())) > 0) {
            throw new IllegalStateException("Active interval is not confirmed by the checkpoint");
        }
        return new Checkpoint(growth.advanceActive(before.growth(), played.active()), played.through(), false);
    }

    private static Duration elapsed(Checkpoint before, Instant through) {
        if (through.isBefore(before.through())) throw new IllegalArgumentException("Growth clock moved backwards");
        return Duration.between(before.through(), through);
    }
}
