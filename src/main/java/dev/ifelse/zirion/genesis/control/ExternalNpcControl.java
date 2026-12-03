package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.NpcAuthority;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.util.*;

/** Startup enrollment of qualified read-only integrations. Missing coverage never means a free NPC. */
public final class ExternalNpcControl implements AutoCloseable {
    public static final ContentId UNCONFIGURED = ContentId.parse("genesis:external_owner_controller_backend");
    public enum Failure {
        NOT_FROZEN, CLOSED, MISSING_SOURCE, SOURCE_ERROR, UNKNOWN_VERSION, STALE_SOURCE, WRONG_SUBJECT,
        UNKNOWN_OWNER, UNKNOWN_CONTROLLER, OWNER_CONFLICT, CONTROLLER_CONFLICT
    }
    public record Reading(NpcIdentity npc, Optional<StateVersion> version, Ownership ownership, NpcAuthority.Controller controller) {
        public Reading {
            Objects.requireNonNull(npc);
            Objects.requireNonNull(version);
            Objects.requireNonNull(ownership);
            Objects.requireNonNull(controller);
        }
    }
    /** A trusted adapter reads a complete view for its scope on the world executor without I/O, waiting or mutations. */
    public interface Source {
        Reading read(NpcIdentity npc);

        /** Also checks plugin lifetime and the authoritative version. Equal field values alone are insufficient. */
        boolean isCurrent(Reading reading);
    }
    public record Review(Ownership ownership, NpcAuthority.Controller controller, Optional<StateVersion> version,
                         Map<ContentId, Reading> sources, Set<Failure> failures) {
        public Review {
            sources = Map.copyOf(sources);
            failures = Set.copyOf(failures);
        }
    }
    public final class Registration implements AutoCloseable {
        private boolean active = true;
        private Registration() {}
        @Override public void close() {
            synchronized (ExternalNpcControl.this) {
                active = false;
                retained.clear();
            }
        }
    }
    private record Binding(Source source, Registration registration) {}
    private record Retained(Map<ContentId, Reading> readings, StateVersion version) {}

    private final List<ContentId> required;
    private final Map<ContentId, Binding> sources = new HashMap<>();
    private final LinkedHashMap<NpcIdentity, Retained> retained = new LinkedHashMap<>();
    private final UUID epoch = UUID.randomUUID();
    private long revision;
    private boolean frozen;
    private boolean closed;

    public ExternalNpcControl(Set<ContentId> required) {
        if (required.isEmpty()) throw new IllegalArgumentException("Explicit nonempty coverage required");
        this.required = required.stream().sorted().toList();
    }

    public synchronized Registration register(ContentId id, Source source) {
        if (frozen || closed || !required.contains(id) || sources.containsKey(id)) {
            throw new IllegalStateException("External source enrollment denied");
        }
        var registration = new Registration();
        sources.put(id, new Binding(Objects.requireNonNull(source), registration));
        return registration;
    }

    synchronized boolean needsSource(ContentId id) {
        return !frozen && !closed && required.contains(id) && !sources.containsKey(id);
    }

    synchronized void freeze() {
        if (closed) throw new IllegalStateException("Registry closed");
        frozen = true;
    }

    public synchronized Review collect(NpcIdentity npc) {
        Objects.requireNonNull(npc);
        var failures = EnumSet.noneOf(Failure.class);
        var readings = new LinkedHashMap<ContentId, Reading>();
        if (closed) failures.add(Failure.CLOSED);
        if (!frozen) failures.add(Failure.NOT_FROZEN);
        if (!failures.isEmpty()) return incomplete(npc, readings, failures);

        var owners = new HashSet<UUID>();
        var controllers = new HashSet<ContentId>();
        for (var id : required) {
            var binding = sources.get(id);
            if (binding == null || !binding.registration().active) {
                failures.add(Failure.MISSING_SOURCE);
                continue;
            }
            try {
                var reading = Objects.requireNonNull(binding.source().read(npc));
                readings.put(id, reading);
                if (!npc.equals(reading.npc())) failures.add(Failure.WRONG_SUBJECT);
                if (reading.version().isEmpty()) failures.add(Failure.UNKNOWN_VERSION);
                if (reading.ownership().state() == OwnerState.UNKNOWN) failures.add(Failure.UNKNOWN_OWNER);
                if (reading.ownership().state() == OwnerState.CONFLICT) failures.add(Failure.OWNER_CONFLICT);
                if (reading.controller().state() == ClaimState.UNKNOWN) failures.add(Failure.UNKNOWN_CONTROLLER);
            } catch (RuntimeException | LinkageError unavailable) {
                failures.add(Failure.SOURCE_ERROR);
            }
        }
        if (!failures.isEmpty()) return incomplete(npc, readings, failures);

        // Verify each version after all sources have been read. A slower source can invalidate an earlier read.
        for (var entry : readings.entrySet()) {
            var binding = sources.get(entry.getKey());
            var reading = entry.getValue();
            try {
                if (!binding.registration().active || !binding.source().isCurrent(reading)) {
                    failures.add(Failure.STALE_SOURCE);
                    continue;
                }
                reading.ownership().ownerId().ifPresent(owners::add);
                reading.controller().id().ifPresent(controllers::add);
            } catch (RuntimeException | LinkageError unavailable) {
                failures.add(Failure.SOURCE_ERROR);
            }
        }
        if (closed) failures.add(Failure.CLOSED);
        if (sources.values().stream().anyMatch(binding -> !binding.registration().active)) failures.add(Failure.STALE_SOURCE);
        if (owners.size() > 1) failures.add(Failure.OWNER_CONFLICT);
        if (controllers.size() > 1) failures.add(Failure.CONTROLLER_CONFLICT);
        if (!failures.isEmpty()) return incomplete(npc, readings, failures);

        var owner = owners.isEmpty() ? new Ownership(OwnerState.UNOWNED, Optional.empty())
                : new Ownership(OwnerState.OWNED, Optional.of(owners.iterator().next()));
        var controller = controllers.isEmpty() ? new NpcAuthority.Controller(ClaimState.UNCLAIMED, Optional.empty())
                : new NpcAuthority.Controller(ClaimState.CLAIMED, Optional.of(controllers.iterator().next()));
        return new Review(owner, controller, Optional.of(version(npc, readings)), readings, failures);
    }

    private StateVersion version(NpcIdentity npc, Map<ContentId, Reading> readings) {
        var previous = retained.get(npc);
        if (previous != null && previous.readings().equals(readings)) return previous.version();
        revision = Math.incrementExact(revision);
        var version = new StateVersion(epoch, revision);
        if (previous == null && retained.size() >= 4096) retained.pollFirstEntry();
        retained.put(npc, new Retained(Map.copyOf(readings), version));
        return version;
    }

    private Review incomplete(NpcIdentity npc, Map<ContentId, Reading> readings, Set<Failure> failures) {
        retained.remove(npc);
        var ownerState = failures.contains(Failure.OWNER_CONFLICT) ? OwnerState.CONFLICT : OwnerState.UNKNOWN;
        return new Review(new Ownership(ownerState, Optional.empty()), NpcAuthority.Controller.unknown(),
                Optional.empty(), readings, failures);
    }

    @Override public synchronized void close() {
        closed = true;
        sources.values().forEach(binding -> binding.registration().active = false);
        retained.clear();
    }
}
