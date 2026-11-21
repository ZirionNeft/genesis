package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.core.control.AdoptionEvidence.*;
import dev.ifelse.zirion.genesis.core.control.NpcAuthority;
import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.util.*;

/** Versioned test source for the isolated console probe. Its observations never enter gameplay authority. */
public final class DiagnosticControlGate {
    public enum Coverage { UNKNOWN, CLEAR, EXTERNAL_OWNER, EXTERNAL_CONTROLLER }
    public record Baseline(NpcIdentity npc, boolean contact, StateVersion authority, StateVersion external) {}

    private static final ContentId SOURCE = ContentId.parse("genesis:diagnostic_external_review");
    private static final ContentId FOREIGN = ContentId.parse("genesis:diagnostic_foreign_controller");
    private static final ContentId FIXTURE = ContentId.parse("genesis:diagnostic_fixture_controller");
    private static final ContentId CONTACT = ContentId.parse("genesis:diagnostic_contact_controller");

    private final UUID epoch = UUID.randomUUID();
    private final UUID foreignOwner = UUID.randomUUID();
    private final Map<NpcIdentity, ExternalNpcControl.Reading> rows = new HashMap<>();
    private final ExternalNpcControl external = new ExternalNpcControl(Set.of(SOURCE));
    private long revision;

    public DiagnosticControlGate() {
        external.register(SOURCE, new ExternalNpcControl.Source() {
            @Override public ExternalNpcControl.Reading read(NpcIdentity npc) {
                return rows.getOrDefault(npc, new ExternalNpcControl.Reading(npc, Optional.empty(),
                        new Ownership(OwnerState.UNKNOWN, Optional.empty()), NpcAuthority.Controller.unknown()));
            }

            @Override public boolean isCurrent(ExternalNpcControl.Reading reading) {
                return rows.get(reading.npc()) == reading;
            }
        });
        external.freeze();
    }

    public void setCoverage(NpcIdentity npc, Coverage coverage) {
        if (coverage == Coverage.UNKNOWN) {
            rows.remove(npc);
            return;
        }
        var owner = coverage == Coverage.EXTERNAL_OWNER ? new Ownership(OwnerState.OWNED, Optional.of(foreignOwner))
                : new Ownership(OwnerState.UNOWNED, Optional.empty());
        var controller = coverage == Coverage.EXTERNAL_CONTROLLER
                ? new NpcAuthority.Controller(ClaimState.CLAIMED, Optional.of(FOREIGN))
                : new NpcAuthority.Controller(ClaimState.UNCLAIMED, Optional.empty());
        revision = Math.incrementExact(revision);
        rows.put(npc, new ExternalNpcControl.Reading(npc, Optional.of(new StateVersion(epoch, revision)), owner, controller));
    }

    public Optional<Baseline> read(NpcIdentity npc, boolean contact, boolean nativeDeployable) {
        if (nativeDeployable) return Optional.empty();
        var authority = NpcControlRuntime.inspect(npc).orElse(null);
        if (authority == null || authority.provenance() != Origin.ADMIN_FIXTURE
                || authority.ownership().state() == OwnerState.OWNED || authority.ownership().state() == OwnerState.CONFLICT) {
            return Optional.empty();
        }
        var expected = contact ? CONTACT : FIXTURE;
        var claims = authority.controllers().stream()
                .flatMap(claim -> claim.primaryControllerId().stream()).toList();
        if (!claims.equals(List.of(expected))) return Optional.empty();

        var review = external.collect(npc);
        if (review.ownership().state() != OwnerState.UNOWNED || review.controller().state() != ClaimState.UNCLAIMED) {
            return Optional.empty();
        }
        return review.version().map(version -> new Baseline(npc, contact, authority.version(), version));
    }
}
