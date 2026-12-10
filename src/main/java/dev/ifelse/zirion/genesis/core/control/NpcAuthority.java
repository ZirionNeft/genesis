package dev.ifelse.zirion.genesis.core.control;

import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.util.*;

import static dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;

/** Server-owned authority records, not ECS markers. Publishers are capabilities issued during closed startup enrollment. */
public final class NpcAuthority implements AutoCloseable {
    public enum Domain { PROVENANCE, OWNERSHIP, CONTROL }
    public record Controller(ClaimState state, Optional<ContentId> id) {
        public Controller {
            Objects.requireNonNull(state); Objects.requireNonNull(id);
            if ((state == ClaimState.CLAIMED) != id.isPresent()) throw new IllegalArgumentException("Controller state differs");
        }
        public static Controller unknown() { return new Controller(ClaimState.UNKNOWN, Optional.empty()); }
    }
    /** Empty means this source does not cover the domain, never unowned/unclaimed. */
    public record Observation(Optional<Origin> provenance, Optional<Ownership> ownership, Optional<Controller> control,
                              Optional<StateVersion> backendVersion) {
        public Observation(Optional<Origin> provenance, Optional<Ownership> ownership, Optional<Controller> control) {
            this(provenance,ownership,control,Optional.empty());
        }
        public Observation { Objects.requireNonNull(provenance); Objects.requireNonNull(ownership); Objects.requireNonNull(control); Objects.requireNonNull(backendVersion); }
    }
    public final class Publisher {
        private final ContentId id;
        private boolean active = true;
        private Publisher(ContentId id) { this.id = id; }
        public ContentId id() { return id; }
        public StateVersion publish(NpcIdentity npc, StateVersion expected, Observation observation) {
            return NpcAuthority.this.publish(this, npc, expected, observation);
        }
        public StateVersion withdraw(NpcIdentity npc, StateVersion expected) {
            synchronized (NpcAuthority.this) {
                valid(this); Entry entry = entry(npc, expected);
                if (!entry.observations.containsKey(id)) return version(entry);
                long next = Math.incrementExact(entry.revision);
                entry.observations.remove(id); entry.revision = next; return version(entry);
            }
        }
        /** Revoke before a backend is disconnected. Late writes from the old capability are rejected. */
        public void revoke() {
            synchronized (NpcAuthority.this) {
                if (!active) return;
                for (Entry entry : entries.values()) {
                    if (entry.observations.containsKey(id)) Math.incrementExact(entry.revision);
                }
                active = false;
                for (Entry entry : entries.values()) {
                    if (entry.observations.remove(id) != null) entry.revision++;
                }
            }
        }
    }
    /** Only the authority can mint a snapshot; its issuer identity is checked before it is used. */
    public static final class Snapshot {
        private final NpcAuthority issuer;
        private final NpcIdentity npc;
        private final StateVersion version;
        private final Origin provenance;
        private final Ownership ownership;
        private final Gate coverage;
        private final List<ControlClaim> controllers;
        private final Map<ContentId, Observation> observations;
        private Snapshot(NpcAuthority issuer, NpcIdentity npc, StateVersion version, Origin provenance,
                         Ownership ownership, Gate coverage, List<ControlClaim> controllers, Map<ContentId, Observation> observations) {
            this.issuer = issuer; this.npc = npc; this.version = version; this.provenance = provenance;
            this.ownership = ownership; this.coverage = coverage; this.controllers = List.copyOf(controllers);
            this.observations = Map.copyOf(observations);
        }
        public NpcIdentity npc() { return npc; }
        public StateVersion version() { return version; }
        public Origin provenance() { return provenance; }
        public Ownership ownership() { return ownership; }
        public Gate controllerCoverage() { return coverage; }
        public List<ControlClaim> controllers() { return controllers; }
        public Map<ContentId, Observation> observations() { return observations; }
    }
    private static final class Entry {
        long revision;
        final Map<ContentId, Observation> observations = new HashMap<>();
        final Map<ContentId, Origin> historicalOrigins = new HashMap<>();
    }
    private final UUID epoch = UUID.randomUUID();
    private final Map<ContentId, Set<Domain>> required;
    private final Map<ContentId, Publisher> publishers = new HashMap<>();
    private final Map<NpcIdentity, Entry> entries = new HashMap<>();
    private boolean frozen, closed;

    public NpcAuthority(Map<ContentId, Set<Domain>> requiredSources) {
        var copy = new TreeMap<ContentId, Set<Domain>>();
        requiredSources.forEach((id, domains) -> {
            if (domains.isEmpty()) throw new IllegalArgumentException("Empty source domains");
            copy.put(Objects.requireNonNull(id), Set.copyOf(domains));
        });
        required = Map.copyOf(copy);
    }
    public synchronized Publisher enroll(ContentId source) {
        if (frozen || closed || !required.containsKey(source) || publishers.containsKey(source)) throw new IllegalStateException("Source enrollment denied");
        var publisher = new Publisher(source); publishers.put(source, publisher); return publisher;
    }
    public synchronized void freeze() { if (closed) throw new IllegalStateException("Authority closed"); frozen = true; }
    public synchronized boolean isCurrent(Snapshot snapshot) {
        return !closed && frozen && snapshot != null && snapshot.issuer == this && snapshot.version.equals(read(snapshot.npc).version);
    }
    public synchronized Snapshot read(NpcIdentity npc) {
        Objects.requireNonNull(npc);
        Entry entry = entries.get(npc); Map<ContentId, Observation> observations = entry == null || closed || !frozen ? Map.of() : Map.copyOf(entry.observations);
        var origins = new HashSet<Origin>(); var owners = new HashSet<UUID>(); var controllers = new ArrayList<ControlClaim>();
        boolean provenanceComplete = false, ownershipComplete = false, controlComplete = false, ownerConflict = false;
        for (Domain domain : Domain.values()) {
            boolean any = false, complete = true;
            for (var source : new TreeMap<>(required).entrySet()) {
                if (!source.getValue().contains(domain)) continue; any = true;
                Observation value = observations.get(source.getKey());
                switch (domain) {
                    case PROVENANCE -> {
                        Origin origin = value == null ? Origin.UNKNOWN : value.provenance().orElse(Origin.UNKNOWN);
                        if (origin == Origin.UNKNOWN) {
                            complete = false;
                        } else {
                            origins.add(origin);
                        }
                    }
                    case OWNERSHIP -> {
                        Ownership owner = value == null ? new Ownership(OwnerState.UNKNOWN, Optional.empty())
                                : value.ownership().orElse(new Ownership(OwnerState.UNKNOWN, Optional.empty()));
                        if (owner.state() == OwnerState.UNKNOWN) complete = false;
                        if (owner.state() == OwnerState.CONFLICT) ownerConflict = true;
                        owner.ownerId().ifPresent(owners::add);
                    }
                    case CONTROL -> {
                        Controller controller = value == null ? Controller.unknown() : value.control().orElse(Controller.unknown());
                        controllers.add(new ControlClaim(source.getKey(), controller.state(), controller.id()));
                        if (controller.state() == ClaimState.UNKNOWN) complete = false;
                    }
                }
            }
            switch (domain) {
                case PROVENANCE -> provenanceComplete = any && complete;
                case OWNERSHIP -> ownershipComplete = any && complete;
                case CONTROL -> controlComplete = any && complete;
            }
        }
        Origin origin = origins.contains(Origin.CONFLICT) || origins.size() > 1 ? Origin.CONFLICT
                : provenanceComplete && origins.size() == 1 ? origins.iterator().next() : Origin.UNKNOWN;
        // An observed owner vetoes adoption even if other required sources cannot be read.
        Ownership owner = ownerConflict || owners.size() > 1 ? new Ownership(OwnerState.CONFLICT, Optional.empty())
                : !owners.isEmpty() ? new Ownership(OwnerState.OWNED, Optional.of(owners.iterator().next()))
                : new Ownership(ownershipComplete ? OwnerState.UNOWNED : OwnerState.UNKNOWN, Optional.empty());
        return new Snapshot(this, npc, entry == null ? new StateVersion(epoch, 0) : version(entry), origin, owner,
                controlComplete ? Gate.PASS : Gate.UNKNOWN, controllers, observations);
    }
    private synchronized StateVersion publish(Publisher publisher, NpcIdentity npc, StateVersion expected, Observation observation) {
        valid(publisher); Objects.requireNonNull(observation);
        Set<Domain> domains = required.get(publisher.id);
        if (observation.provenance().isPresent() && !domains.contains(Domain.PROVENANCE)
                || observation.ownership().isPresent() && !domains.contains(Domain.OWNERSHIP)
                || observation.control().isPresent() && !domains.contains(Domain.CONTROL)) throw new IllegalArgumentException("Source cannot assert this domain");
        Entry entry = entry(npc, expected);
        Origin origin = observation.provenance().orElse(Origin.UNKNOWN), old = entry.historicalOrigins.get(publisher.id);
        if (old != null && origin != old && origin != Origin.UNKNOWN && origin != Origin.CONFLICT) throw new IllegalArgumentException("Known provenance is immutable; withdrawal cannot erase history");
        if (observation.equals(entry.observations.get(publisher.id))) return version(entry);
        long next = Math.incrementExact(entry.revision);
        if (origin != Origin.UNKNOWN && origin != Origin.CONFLICT) entry.historicalOrigins.put(publisher.id, origin);
        entry.observations.put(publisher.id, observation); entry.revision = next; return version(entry);
    }
    private Entry entry(NpcIdentity npc, StateVersion expected) {
        Objects.requireNonNull(npc); Objects.requireNonNull(expected);
        Entry current = entries.get(npc);
        if (!expected.equals(current == null ? new StateVersion(epoch, 0) : version(current))) throw new IllegalStateException("Stale authority write");
        return entries.computeIfAbsent(npc, ignored -> new Entry());
    }
    private void valid(Publisher publisher) {
        if (!frozen || closed || !publisher.active || publishers.get(publisher.id) != publisher) throw new IllegalStateException("Unregistered or revoked publisher");
    }
    private StateVersion version(Entry entry) { return new StateVersion(epoch, entry.revision); }
    @Override public synchronized void close() { closed = true; publishers.values().forEach(p -> p.active = false); entries.clear(); }
}
