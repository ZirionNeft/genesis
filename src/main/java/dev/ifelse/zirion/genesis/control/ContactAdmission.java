package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.NpcAuthority;
import dev.ifelse.zirion.genesis.core.control.RestorationPolicy;
import dev.ifelse.zirion.genesis.core.control.WildAdoptionPolicy;
import dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;

/** Server admission orchestrator only; no role changes, resources, lease, adopt commit or ECS/store transaction. */
public final class ContactAdmission {
    public record Conditions(NpcIdentity npc, Optional<StateVersion> subjectVersion, Gate available, Gate unreserved, Gate bindingSupported,
                             Optional<RegistryFingerprint> binding, Optional<RestorationPolicy.Ready> restoration,
                             Gate initialAgeResolved, Gate durableCommitSupported, boolean diagnosticTarget, boolean releasedGenesis) {
        public Conditions(NpcIdentity npc, Optional<StateVersion> subjectVersion, Gate available, Gate unreserved,
                          Gate bindingSupported, Optional<RegistryFingerprint> binding, Optional<RestorationPolicy.Ready> restoration,
                          Gate initialAgeResolved, Gate durableCommitSupported, boolean diagnosticTarget) {
            this(npc, subjectVersion, available, unreserved, bindingSupported, binding, restoration,
                    initialAgeResolved, durableCommitSupported, diagnosticTarget, false);
        }
        public Conditions {
            Objects.requireNonNull(npc); Objects.requireNonNull(subjectVersion); Objects.requireNonNull(available); Objects.requireNonNull(unreserved);
            Objects.requireNonNull(bindingSupported); Objects.requireNonNull(binding); Objects.requireNonNull(restoration);
            Objects.requireNonNull(initialAgeResolved); Objects.requireNonNull(durableCommitSupported);
        }
        public NpcFacts facts(NpcAuthority.Snapshot authority) {
            var origin = authority.provenance();
            if (releasedGenesis && origin != Origin.ADMIN_FIXTURE && origin != Origin.CONFLICT) origin = Origin.GENESIS;
            return new NpcFacts(npc, subjectVersion, origin, authority.ownership(),
                    authority.controllerCoverage(), authority.controllers(), available, unreserved, bindingSupported, binding,
                    restoration, initialAgeResolved, durableCommitSupported, diagnosticTarget, releasedGenesis);
        }
    }
    /** A collector must read these on the world thread, binding the actual server actor and configuration. */
    public record Frame(NpcAuthority.Snapshot authority, Conditions conditions, Authorization authorization,
                        Optional<StateVersion> configurationVersion, Gate tamingEnabled) {
        public Frame {
            Objects.requireNonNull(authority); Objects.requireNonNull(conditions); Objects.requireNonNull(authorization);
            Objects.requireNonNull(configurationVersion); Objects.requireNonNull(tamingEnabled);
        }
    }
    public enum Failure { POLICY_DENIED, UNTRUSTED_AUTHORITY, SUBJECT_MISMATCH, CONFIGURATION_UNVERIFIED,
                          TAMING_DISABLED, BEFORE_DENIED, COLLECTOR_ERROR, STATE_CHANGED, CONFIGURATION_CHANGED }
    public sealed interface Result permits Denied, Passed {}
    public record Denied(Set<Failure> failures, Set<WildAdoptionPolicy.Reason> policyReasons,
                         Optional<BeforeContactChecks.Outcome> beforeOutcome) implements Result {
        public Denied { failures = Set.copyOf(failures); policyReasons = Set.copyOf(policyReasons); Objects.requireNonNull(beforeOutcome); }
    }
    /** Retained baseline only. Revalidate again before mutation; this is not a bearer token or controller lease. */
    public static final class Passed implements Result {
        private final ContactAdmission issuer;
        private final Request request;
        private final Frame frame;
        private final WildAdoptionPolicy.Ready policy;
        private Passed(ContactAdmission issuer, Request request, Frame frame, WildAdoptionPolicy.Ready policy) {
            this.issuer = issuer; this.request = request; this.frame = frame; this.policy = policy;
        }
        public Request request() { return request; }
        public Frame frame() { return frame; }
    }
    private final NpcAuthority authority;
    private final BeforeContactChecks before;
    private final WildAdoptionPolicy policy = new WildAdoptionPolicy();
    public ContactAdmission(NpcAuthority authority, BeforeContactChecks before) { this.authority = Objects.requireNonNull(authority); this.before = Objects.requireNonNull(before); }

    /** Initial collector runs on caller's world thread; the completion collector is dispatched back to that world. */
    public CompletableFuture<Result> prepare(Request request, Supplier<Frame> collector, Executor world, Duration budget) {
        Objects.requireNonNull(request); Objects.requireNonNull(collector); Objects.requireNonNull(world);
        final Frame initial;
        try { initial = collector.get(); }
        catch (RuntimeException failure) { return CompletableFuture.completedFuture(denied(Failure.COLLECTOR_ERROR)); }
        var blocked = inspect(request, initial, false);
        if (blocked != null) return CompletableFuture.completedFuture(blocked);
        return before.evaluate(request, budget).thenApplyAsync(outcome -> {
            if (outcome != BeforeContactChecks.Outcome.PASS) return new Denied(Set.of(Failure.BEFORE_DENIED), Set.of(), Optional.of(outcome));
            final Frame fresh;
            try { fresh = collector.get(); }
            catch (RuntimeException failure) { return denied(Failure.COLLECTOR_ERROR); }
            var veto = inspect(request, fresh, true); if (veto != null) return veto;
            if (!initial.configurationVersion().equals(fresh.configurationVersion())) return denied(Failure.CONFIGURATION_CHANGED);
            if (!same(initial, fresh)) return denied(Failure.STATE_CHANGED);
            var checked = policy.begin(request, fresh.conditions().facts(fresh.authority()), authorized(fresh, Gate.PASS));
            if (checked instanceof WildAdoptionPolicy.Denied rejected) return new Denied(Set.of(Failure.POLICY_DENIED), rejected.reasons(), Optional.of(outcome));
            return new Passed(this, request, fresh, (WildAdoptionPolicy.Ready) checked);
        }, world).exceptionally(failure -> denied(Failure.COLLECTOR_ERROR));
    }
    public CompletableFuture<Result> revalidate(Passed passed, Supplier<Frame> collector, Executor world, Duration budget) {
        Objects.requireNonNull(passed);
        if (passed.issuer != this) return CompletableFuture.completedFuture(denied(Failure.UNTRUSTED_AUTHORITY));
        // Run Before checks again. A retained Passed is never a reusable authorization token.
        return prepare(passed.request, collector, world, budget).thenApply(result -> {
            if (!(result instanceof Passed fresh)) return result;
            return confirm(passed, fresh.frame);
        });
    }

    Result confirm(Passed passed, Frame fresh) {
        if (passed.issuer != this) return denied(Failure.UNTRUSTED_AUTHORITY);
        var veto = inspectFrame(passed.request, fresh);
        if (veto != null) return veto;
        if (!passed.frame.configurationVersion().equals(fresh.configurationVersion())) return denied(Failure.CONFIGURATION_CHANGED);
        if (!same(passed.frame, fresh)) return denied(Failure.STATE_CHANGED);
        var checked = policy.revalidate(passed.policy, fresh.conditions().facts(fresh.authority()), authorized(fresh, Gate.PASS));
        return checked instanceof WildAdoptionPolicy.Ready ready ? new Passed(this, passed.request, fresh, ready)
                : new Denied(Set.of(Failure.POLICY_DENIED), ((WildAdoptionPolicy.Denied) checked).reasons(), Optional.empty());
    }

    CompletableFuture<BeforeContactChecks.Outcome> beforeFocus(Request request, Duration budget) {
        return before.evaluate(request, budget);
    }

    Optional<Denied> inspectReleasedFocus(Request request, Frame frame, Gate beforeGate) {
        var blocked = inspectFrame(request, frame);
        if (blocked != null) return Optional.of(blocked);
        var reasons = EnumSet.noneOf(WildAdoptionPolicy.Reason.class);
        reasons.addAll(policy.inspectReleasedFocus(request, frame.conditions().facts(frame.authority()), authorized(frame, beforeGate)));
        if (beforeGate == Gate.UNKNOWN) reasons.remove(WildAdoptionPolicy.Reason.BEFORE_CHECKS_NOT_PASSED);
        return reasons.isEmpty() ? Optional.empty() : Optional.of(new Denied(Set.of(Failure.POLICY_DENIED), reasons, Optional.empty()));
    }

    static boolean sameReleasedFocus(Frame initial, Frame fresh) {
        return initial.configurationVersion().equals(fresh.configurationVersion()) && same(initial, fresh);
    }

    private Denied inspect(Request request, Frame frame, boolean beforeCompleted) {
        var blocked = inspectFrame(request, frame);
        if (blocked != null) return blocked;
        var checked = policy.begin(request, frame.conditions().facts(frame.authority()), authorized(frame, beforeCompleted ? Gate.PASS : Gate.UNKNOWN));
        if (checked instanceof WildAdoptionPolicy.Denied denied) {
            var reasons = EnumSet.copyOf(denied.reasons());
            if (!beforeCompleted) reasons.remove(WildAdoptionPolicy.Reason.BEFORE_CHECKS_NOT_PASSED);
            if (!reasons.isEmpty()) return new Denied(Set.of(Failure.POLICY_DENIED), reasons, Optional.empty());
        }
        return null;
    }

    private Denied inspectFrame(Request request, Frame frame) {
        if (frame == null) return denied(Failure.COLLECTOR_ERROR);
        if (!authority.isCurrent(frame.authority())) return denied(Failure.UNTRUSTED_AUTHORITY);
        if (!request.npc().equals(frame.authority().npc()) || !request.npc().equals(frame.conditions().npc())) return denied(Failure.SUBJECT_MISMATCH);
        if (frame.configurationVersion().isEmpty()) return denied(Failure.CONFIGURATION_UNVERIFIED);
        if (frame.tamingEnabled() != Gate.PASS) return denied(Failure.TAMING_DISABLED);
        return null;
    }
    private static Authorization authorized(Frame frame, Gate before) {
        var auth = frame.authorization();
        // Caller-supplied Before flags are intentionally ignored; only this registry can approve them.
        return new Authorization(auth.request(), auth.version(), auth.permission(), before);
    }
    private static boolean same(Frame first, Frame next) {
        return first.authority().version().equals(next.authority().version()) && first.conditions().equals(next.conditions())
                && authorized(first, Gate.UNKNOWN).equals(authorized(next, Gate.UNKNOWN)) && first.tamingEnabled() == next.tamingEnabled();
    }
    private static Denied denied(Failure failure) { return new Denied(Set.of(failure), Set.of(), Optional.empty()); }
}
