package dev.ifelse.zirion.genesis.core.control;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.RestorationPolicy.*;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint;
import dev.ifelse.zirion.genesis.core.genetics.RulesetVersion;

import java.util.EnumMap;
import java.util.Map;
import java.util.UUID;

/** Synthetic trusted inputs for pure policy tests; no native binding or checkpoint is qualified by these. */
public final class RestorationFixtures {
    public static final RegistryFingerprint BINDING = new RegistryFingerprint(new RulesetVersion(ContentId.parse("test:binding"), 1), "a".repeat(64));
    static Checkpoint checkpoint(Request request, StateVersion version) {
        return new Checkpoint(ContentId.parse("test:checkpoint_store"), UUID.fromString("79757ad4-178d-4336-aab9-f234d0463420"),
                new StateVersion(UUID.fromString("30113809-795b-49f6-bd73-0eab97ccdd92"), 2),
                new Scope(request, version, BINDING), Gate.PASS, Gate.PASS);
    }

    static Map<Boundary, Map<Domain, Fidelity>> coverage() {
        var result = new EnumMap<Boundary, Map<Domain, Fidelity>>(Boundary.class);
        for (var boundary : Boundary.values()) {
            var domains = new EnumMap<Domain, Fidelity>(Domain.class);
            for (var domain : Domain.values()) domains.put(domain, Fidelity.STATE_PRESERVED);
            domains.put(Domain.BEHAVIOUR, Fidelity.STANDARD_AI_RESET);
            result.put(boundary, domains);
        }
        return result;
    }

    static Evidence evidence(Request request, StateVersion version) {
        return new Evidence(RestorationPolicy.CONTRACT_VERSION, request, version, BINDING, checkpoint(request, version), coverage());
    }

    public static Ready ready(Request request, StateVersion version) { return ready(evidence(request, version)); }

    static Ready ready(Evidence evidence) {
        var result = new RestorationPolicy().qualify(evidence.request(), evidence.subjectVersion(), evidence.binding(), evidence);
        if (result instanceof Ready ready) return ready;
        throw new AssertionError(result);
    }
}
