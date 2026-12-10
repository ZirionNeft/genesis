package dev.ifelse.zirion.genesis.core.control;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.RestorationPolicy.*;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class RestorationPolicyTest {
    private static final NpcIdentity NPC = new NpcIdentity(ContentId.parse("test:npc"), UUID.randomUUID(), UUID.randomUUID());
    private static final Request REQUEST = new Request(UUID.randomUUID(), UUID.randomUUID(), NPC, Intent.ADOPT);
    private static final StateVersion VERSION = new StateVersion(UUID.randomUUID(), 4);
    private final RestorationPolicy policy = new RestorationPolicy();

    @Test
    void inPlaceProofRequiresTheCurrentScopeADurableReleaseAndASafeReset() {
        var scope = new Scope(REQUEST, VERSION, RestorationFixtures.BINDING);
        var release = new StateVersion(UUID.randomUUID(), 3);
        var proof = new InPlaceEvidence(scope, release, Gate.PASS, Gate.PASS);
        var ready = assertInstanceOf(Ready.class, policy.qualifyInPlace(scope, proof));
        assertEquals(proof, ready.inPlace().orElseThrow());
        assertEquals(scope.request(), ready.request());
        var moved = new Scope(REQUEST, new StateVersion(VERSION.epoch(), 5), RestorationFixtures.BINDING);
        denied(policy.qualifyInPlace(moved, proof), Reason.CHECKPOINT_SCOPE_MISMATCH);
        denied(policy.qualifyInPlace(scope, new InPlaceEvidence(scope, release, Gate.UNKNOWN, Gate.PASS)), Reason.STATE_NOT_PRESERVED);
        denied(policy.qualifyInPlace(scope, new InPlaceEvidence(scope, release, Gate.PASS, Gate.UNKNOWN)), Reason.DURABILITY_UNVERIFIED);
    }

    @Test
    void completeEvidenceCreatesAnImmutableValueBaselineButDoesNotExecuteRestoration() {
        var evidence = RestorationFixtures.evidence(REQUEST, VERSION);
        var ready = assertInstanceOf(Ready.class, qualify(evidence));
        assertEquals(ready, RestorationFixtures.ready(REQUEST, VERSION));
        assertEquals(ready.hashCode(), RestorationFixtures.ready(REQUEST, VERSION).hashCode());
        assertEquals(evidence, ready.evidence());
    }
    @Test
    void verifiedNormalBehaviourResetIsEnoughWithoutRestoringTheOldPathTargetOrAiTimers() {
        var coverage = RestorationFixtures.coverage();
        for (var boundary : Boundary.values()) assertEquals(Fidelity.STANDARD_AI_RESET, coverage.get(boundary).get(Domain.BEHAVIOUR));
        var ready = assertInstanceOf(Ready.class, withCoverage(coverage));
        assertEquals(coverage, ready.evidence().coverage());
        coverage = RestorationFixtures.coverage();
        for (var domains : coverage.values()) domains.put(Domain.BEHAVIOUR, Fidelity.STATE_PRESERVED);
        assertInstanceOf(Ready.class, withCoverage(coverage));
    }

    @Test
    void behaviourResetDoesNotPermitLosingLifeInventoryPersistentTimersOrForeignState() {
        for (var boundary : Boundary.values()) {
            for (var domain : Domain.values()) {
                if (domain == Domain.BEHAVIOUR) continue;
                var coverage = RestorationFixtures.coverage(); coverage.get(boundary).put(domain, Fidelity.STANDARD_AI_RESET);
                denied(withCoverage(coverage), Reason.STATE_NOT_PRESERVED);
            }
        }
    }

    @Test
    void resettingBehaviourStillRequiresEveryScopeCaptureAndDurabilityGuard() {
        var checkpoint = RestorationFixtures.checkpoint(REQUEST, VERSION);
        var evidence = new Evidence(RestorationPolicy.CONTRACT_VERSION, REQUEST, VERSION, RestorationFixtures.BINDING,
                new Checkpoint(checkpoint.provider(), checkpoint.id(), checkpoint.version(), checkpoint.scope(), Gate.PASS, Gate.UNKNOWN), RestorationFixtures.coverage());
        denied(qualify(evidence), Reason.DURABILITY_UNVERIFIED);
        var otherRequest = new Request(UUID.randomUUID(), REQUEST.actorId(), REQUEST.npc(), Intent.ADOPT);
        denied(qualify(RestorationFixtures.evidence(otherRequest, VERSION)), Reason.REQUEST_MISMATCH);
    }

    @Test
    void unknownContractCannotReuseTheCurrentCoverageMatrix() {
        for (int version : new int[]{0, 1, 3, Integer.MAX_VALUE}) {
            denied(qualify(new Evidence(version, REQUEST, VERSION, RestorationFixtures.BINDING,
                    RestorationFixtures.checkpoint(REQUEST, VERSION), RestorationFixtures.coverage())), Reason.CONTRACT_UNSUPPORTED);
        }
    }

    @Test
    void scopeIncludesActorOperationProviderWorldEntityAndIntent() {
        var otherProvider = ContentId.parse("other:npc");
        for (var request : List.of(
                new Request(UUID.randomUUID(), REQUEST.actorId(), NPC, Intent.ADOPT),
                new Request(REQUEST.operationId(), UUID.randomUUID(), NPC, Intent.ADOPT),
                new Request(REQUEST.operationId(), REQUEST.actorId(), new NpcIdentity(otherProvider, NPC.worldId(), NPC.entityId()), Intent.ADOPT),
                new Request(REQUEST.operationId(), REQUEST.actorId(), new NpcIdentity(NPC.provider(), UUID.randomUUID(), NPC.entityId()), Intent.ADOPT),
                new Request(REQUEST.operationId(), REQUEST.actorId(), new NpcIdentity(NPC.provider(), NPC.worldId(), UUID.randomUUID()), Intent.ADOPT))) {
            denied(qualify(RestorationFixtures.evidence(request, VERSION)), Reason.REQUEST_MISMATCH);
        }
        for (var intent : List.of(Intent.OBSERVE, Intent.AUTOMATIC)) {
            var request = new Request(REQUEST.operationId(), REQUEST.actorId(), NPC, intent);
            denied(policy.qualify(request, VERSION, RestorationFixtures.BINDING, RestorationFixtures.evidence(request, VERSION)),
                    Reason.EXPLICIT_ADOPTION_REQUIRED);
        }
    }

    @Test
    void abaAndCollectorRestartCannotReuseASubjectBaseline() {
        for (var version : List.of(new StateVersion(VERSION.epoch(), VERSION.revision() + 2),
                new StateVersion(UUID.randomUUID(), VERSION.revision()))) {
            denied(qualify(RestorationFixtures.evidence(REQUEST, version)), Reason.SUBJECT_VERSION_MISMATCH);
        }
    }

    @Test
    void bindingIdVersionAndDigestAreAllPinned() {
        for (var binding : List.of(
                new RegistryFingerprint(new RulesetVersion(ContentId.parse("other:binding"), 1), "a".repeat(64)),
                new RegistryFingerprint(new RulesetVersion(RestorationFixtures.BINDING.reference().id(), 2), "a".repeat(64)),
                new RegistryFingerprint(RestorationFixtures.BINDING.reference(), "b".repeat(64)))) {
            denied(qualify(new Evidence(RestorationPolicy.CONTRACT_VERSION, REQUEST, VERSION, binding, RestorationFixtures.checkpoint(REQUEST, VERSION), RestorationFixtures.coverage())),
                    Reason.BINDING_MISMATCH);
        }
    }

    @Test
    void checkpointCaptureAndDurabilityRequirePositiveEvidence() {
        var checkpoint = RestorationFixtures.checkpoint(REQUEST, VERSION);
        for (var gate : List.of(Gate.UNKNOWN, Gate.BLOCKED)) {
            denied(qualify(new Evidence(RestorationPolicy.CONTRACT_VERSION, REQUEST, VERSION, RestorationFixtures.BINDING,
                    new Checkpoint(checkpoint.provider(), checkpoint.id(), checkpoint.version(), checkpoint.scope(), gate, Gate.PASS), RestorationFixtures.coverage())),
                    Reason.CAPTURE_UNVERIFIED);
            denied(qualify(new Evidence(RestorationPolicy.CONTRACT_VERSION, REQUEST, VERSION, RestorationFixtures.BINDING,
                    new Checkpoint(checkpoint.provider(), checkpoint.id(), checkpoint.version(), checkpoint.scope(), Gate.PASS, gate), RestorationFixtures.coverage())),
                    Reason.DURABILITY_UNVERIFIED);
        }
    }

    @Test
    void aCopiedCheckpointCannotBeRescopedByRebuildingTheOuterEvidence() {
        var original = RestorationFixtures.checkpoint(REQUEST, VERSION);
        var changedRequest = new Request(UUID.randomUUID(), UUID.randomUUID(), NPC, Intent.ADOPT);
        var changedVersion = new StateVersion(VERSION.epoch(), VERSION.revision() + 1);
        var changedBinding = new RegistryFingerprint(RestorationFixtures.BINDING.reference(), "b".repeat(64));
        for (var scope : List.of(new Scope(changedRequest, VERSION, RestorationFixtures.BINDING),
                new Scope(REQUEST, changedVersion, RestorationFixtures.BINDING), new Scope(REQUEST, VERSION, changedBinding))) {
            var evidence = new Evidence(RestorationPolicy.CONTRACT_VERSION, scope.request(), scope.subjectVersion(), scope.binding(), original, RestorationFixtures.coverage());
            denied(policy.qualify(scope.request(), scope.subjectVersion(), scope.binding(), evidence), Reason.CHECKPOINT_SCOPE_MISMATCH);
        }
    }

    @Test
    void missingAnyFailureBoundaryOrDomainDenies() {
        for (var boundary : Boundary.values()) {
            var coverage = RestorationFixtures.coverage(); coverage.remove(boundary);
            denied(withCoverage(coverage), Reason.COVERAGE_INCOMPLETE);
            for (var domain : Domain.values()) {
                coverage = RestorationFixtures.coverage(); coverage.get(boundary).remove(domain);
                denied(withCoverage(coverage), Reason.COVERAGE_INCOMPLETE);
            }
        }
    }

    @Test
    void onlyPreservationOrAnExplicitBehaviourResetQualifiesAtEachBoundary() {
        for (var boundary : Boundary.values()) {
            for (var domain : Domain.values()) {
                for (var fidelity : Fidelity.values()) {
                    if (fidelity != Fidelity.STATE_PRESERVED && !(domain == Domain.BEHAVIOUR && fidelity == Fidelity.STANDARD_AI_RESET)) {
                        var coverage = RestorationFixtures.coverage(); coverage.get(boundary).put(domain, fidelity);
                        denied(withCoverage(coverage), Reason.STATE_NOT_PRESERVED);
                    }
                }
            }
        }
    }

    @Test
    void serializedEqualityAndARebuiltSourceRoleCannotQualifyTheNpcLab() {
        var coverage = RestorationFixtures.coverage();
        for (var domains : coverage.values()) domains.replaceAll((domain, fidelity) -> Fidelity.SERIALIZED_ONLY);
        denied(withCoverage(coverage), Reason.STATE_NOT_PRESERVED);
        coverage = RestorationFixtures.coverage();
        for (var domains : coverage.values()) {
            for (var domain : List.of(Domain.BEHAVIOUR, Domain.TIMERS, Domain.SUBSCRIPTIONS)) {
                domains.put(domain, Fidelity.REINITIALIZED);
            }
        }
        denied(withCoverage(coverage), Reason.STATE_NOT_PRESERVED);
    }

    @Test
    void coverageIsDefensivelyCopiedAtBothLevelsAndNullEvidenceIsRejected() {
        var coverage = RestorationFixtures.coverage();
        var evidence = new Evidence(RestorationPolicy.CONTRACT_VERSION, REQUEST, VERSION, RestorationFixtures.BINDING, RestorationFixtures.checkpoint(REQUEST, VERSION), coverage);
        coverage.get(Boundary.HOLDER_ADD).clear(); coverage.clear();
        assertInstanceOf(Ready.class, qualify(evidence));
        assertThrows(UnsupportedOperationException.class, () -> evidence.coverage().clear());
        assertThrows(UnsupportedOperationException.class, () -> evidence.coverage().get(Boundary.HOLDER_ADD).clear());
        var invalid = RestorationFixtures.coverage(); invalid.get(Boundary.HOLDER_ADD).put(Domain.TIMERS, null);
        assertThrows(NullPointerException.class, () -> new Evidence(RestorationPolicy.CONTRACT_VERSION, REQUEST, VERSION, RestorationFixtures.BINDING,
                RestorationFixtures.checkpoint(REQUEST, VERSION), invalid));
    }

    private Result withCoverage(Map<Boundary, Map<Domain, Fidelity>> coverage) {
        return qualify(new Evidence(RestorationPolicy.CONTRACT_VERSION, REQUEST, VERSION, RestorationFixtures.BINDING, RestorationFixtures.checkpoint(REQUEST, VERSION), coverage));
    }
    private Result qualify(Evidence evidence) { return policy.qualify(REQUEST, VERSION, RestorationFixtures.BINDING, evidence); }
    private static void denied(Result result, Reason... reasons) {
        assertTrue(assertInstanceOf(Denied.class, result).reasons().containsAll(Set.of(reasons)), result.toString());
    }
}
