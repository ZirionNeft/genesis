package dev.ifelse.zirion.genesis.core.control;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint;

import java.util.*;

/** Internal adoption recovery contract. Native AI may restart normally; persistent and foreign state must survive. */
public final class RestorationPolicy {
    public static final int CONTRACT_VERSION = 2;

    /** Semantic state, not Java object identity or equality of an entire serialized Holder. */
    public enum Domain {
        IDENTITY, LIFE_STATE, CONTROL_AND_PROVENANCE, APPEARANCE_AND_PHYSICS,
        INVENTORY, ATTRIBUTES_AND_MODIFIERS, BEHAVIOUR, TIMERS, SUBSCRIPTIONS, FOREIGN_STATE
    }

    public enum Boundary { BEFORE_DETACH, DETACHED, HOLDER_ADD, REF_REGISTERED, RELOADED }

    /**
     * STANDARD_AI_RESET proves a safe restart of the same NPC's normal native behaviour, including
     * cancellation of contact/old AI actions. It is valid only for BEHAVIOUR (paths, targets, AI-local
     * counters/timers/queues). Persistent deadlines and foreign subscriptions stay in their own domains.
     * REINITIALIZED is an unqualified rebuild and does not prove a safe reset.
     */
    public enum Fidelity { STATE_PRESERVED, STANDARD_AI_RESET, REINITIALIZED, SERIALIZED_ONLY, UNKNOWN }

    public enum Reason {
        CONTRACT_UNSUPPORTED, EXPLICIT_ADOPTION_REQUIRED, REQUEST_MISMATCH, SUBJECT_VERSION_MISMATCH,
        BINDING_MISMATCH, CHECKPOINT_SCOPE_MISMATCH, CAPTURE_UNVERIFIED, DURABILITY_UNVERIFIED,
        COVERAGE_INCOMPLETE, STATE_NOT_PRESERVED
    }

    public record Scope(Request request, StateVersion subjectVersion, RegistryFingerprint binding) {
        public Scope { Objects.requireNonNull(request); Objects.requireNonNull(subjectVersion); Objects.requireNonNull(binding); }
    }

    /** No Holder is detached. The only contact effect is a scoped, non-persistent target slot. */
    public record InPlaceEvidence(Scope scope, StateVersion control, Gate isolatedReset, Gate durableControl, boolean wild) {
        public InPlaceEvidence {
            Objects.requireNonNull(scope); Objects.requireNonNull(control);
            Objects.requireNonNull(isolatedReset); Objects.requireNonNull(durableControl);
        }
        public InPlaceEvidence(Scope scope, StateVersion releasedControl, Gate isolatedReset, Gate durableRelease) {
            this(scope, releasedControl, isolatedReset, durableRelease, false);
        }
    }

    /** A reference to a future provider's checkpoint, not snapshot bytes or proof that they exist. */
    public record Checkpoint(ContentId provider, UUID id, StateVersion version, Scope scope, Gate captured, Gate durable) {
        public Checkpoint {
            Objects.requireNonNull(provider); Objects.requireNonNull(id); Objects.requireNonNull(version);
            Objects.requireNonNull(scope); Objects.requireNonNull(captured); Objects.requireNonNull(durable);
        }
    }

    /**
     * Trusted recovery capability/coverage inputs for this exact binding and captured baseline.
     * Matrix entries describe qualified recovery support, not an already executed rollback.
     */
    public record Evidence(int contractVersion, Request request, StateVersion subjectVersion,
                           RegistryFingerprint binding, Checkpoint checkpoint,
                           Map<Boundary, Map<Domain, Fidelity>> coverage) {
        public Evidence {
            Objects.requireNonNull(request); Objects.requireNonNull(subjectVersion);
            Objects.requireNonNull(binding); Objects.requireNonNull(checkpoint); Objects.requireNonNull(coverage);
            var outer = new EnumMap<Boundary, Map<Domain, Fidelity>>(Boundary.class);
            coverage.forEach((boundary, domains) -> {
                Objects.requireNonNull(boundary); Objects.requireNonNull(domains);
                var inner = new EnumMap<Domain, Fidelity>(Domain.class);
                domains.forEach((domain, fidelity) -> inner.put(Objects.requireNonNull(domain), Objects.requireNonNull(fidelity)));
                outer.put(boundary, Collections.unmodifiableMap(inner));
            });
            coverage = Collections.unmodifiableMap(outer);
        }
    }

    public sealed interface Result permits Denied, Ready { }

    public record Denied(Set<Reason> reasons) implements Result {
        public Denied {
            if (reasons.isEmpty()) throw new IllegalArgumentException("Missing denial reason");
            reasons = Collections.unmodifiableSet(EnumSet.copyOf(reasons));
        }
    }

    /** Retained evidence, not authorization, a lease, a transaction, or a completed restoration. */
    public static final class Ready implements Result {
        private final Evidence evidence;
        private final InPlaceEvidence inPlace;
        private Ready(Evidence evidence) { this.evidence = evidence; this.inPlace = null; }
        private Ready(InPlaceEvidence inPlace) { this.evidence = null; this.inPlace = inPlace; }
        public Evidence evidence() { return Objects.requireNonNull(evidence, "Detached restoration evidence required"); }
        public Optional<InPlaceEvidence> inPlace() { return Optional.ofNullable(inPlace); }
        public Request request() { return inPlace == null ? evidence.request() : inPlace.scope().request(); }
        public StateVersion subjectVersion() { return inPlace == null ? evidence.subjectVersion() : inPlace.scope().subjectVersion(); }
        public RegistryFingerprint binding() { return inPlace == null ? evidence.binding() : inPlace.scope().binding(); }
        @Override public boolean equals(Object other) { return other instanceof Ready ready
                && Objects.equals(evidence, ready.evidence) && Objects.equals(inPlace, ready.inPlace); }
        @Override public int hashCode() { return Objects.hash(evidence, inPlace); }
    }

    public Result qualifyInPlace(Scope expected, InPlaceEvidence proof) {
        var reasons = EnumSet.noneOf(Reason.class);
        if (expected.request().intent() != Intent.ADOPT) reasons.add(Reason.EXPLICIT_ADOPTION_REQUIRED);
        if (!expected.equals(proof.scope())) reasons.add(Reason.CHECKPOINT_SCOPE_MISMATCH);
        if (proof.isolatedReset() != Gate.PASS) reasons.add(Reason.STATE_NOT_PRESERVED);
        if (proof.durableControl() != Gate.PASS) reasons.add(Reason.DURABILITY_UNVERIFIED);
        return reasons.isEmpty() ? new Ready(proof) : new Denied(reasons);
    }

    public Result qualify(Request expectedRequest, StateVersion expectedVersion, RegistryFingerprint expectedBinding, Evidence evidence) {
        Objects.requireNonNull(expectedRequest); Objects.requireNonNull(expectedVersion);
        Objects.requireNonNull(expectedBinding); Objects.requireNonNull(evidence);
        var reasons = EnumSet.noneOf(Reason.class);
        if (evidence.contractVersion() != CONTRACT_VERSION) reasons.add(Reason.CONTRACT_UNSUPPORTED);
        if (expectedRequest.intent() != Intent.ADOPT || evidence.request().intent() != Intent.ADOPT) reasons.add(Reason.EXPLICIT_ADOPTION_REQUIRED);
        if (!expectedRequest.equals(evidence.request())) reasons.add(Reason.REQUEST_MISMATCH);
        if (!expectedVersion.equals(evidence.subjectVersion())) reasons.add(Reason.SUBJECT_VERSION_MISMATCH);
        if (!expectedBinding.equals(evidence.binding())) reasons.add(Reason.BINDING_MISMATCH);
        if (!new Scope(evidence.request(), evidence.subjectVersion(), evidence.binding()).equals(evidence.checkpoint().scope())) {
            reasons.add(Reason.CHECKPOINT_SCOPE_MISMATCH);
        }
        if (evidence.checkpoint().captured() != Gate.PASS) reasons.add(Reason.CAPTURE_UNVERIFIED);
        if (evidence.checkpoint().durable() != Gate.PASS) reasons.add(Reason.DURABILITY_UNVERIFIED);
        for (var boundary : Boundary.values()) {
            var domains = evidence.coverage().get(boundary);
            if (domains == null) { reasons.add(Reason.COVERAGE_INCOMPLETE); continue; }
            for (var domain : Domain.values()) {
                var fidelity = domains.get(domain);
                if (fidelity == null) {
                    reasons.add(Reason.COVERAGE_INCOMPLETE);
                } else if (fidelity != Fidelity.STATE_PRESERVED
                        && !(domain == Domain.BEHAVIOUR && fidelity == Fidelity.STANDARD_AI_RESET)) {
                    reasons.add(Reason.STATE_NOT_PRESERVED);
                }
            }
        }
        return reasons.isEmpty() ? new Ready(evidence) : new Denied(reasons);
    }
}
