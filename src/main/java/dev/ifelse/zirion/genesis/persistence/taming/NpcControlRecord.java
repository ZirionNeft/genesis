package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.genetics.ContentId;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/** Positive canonical claim. A missing record leaves ownership and control unknown. */
public record NpcControlRecord(NpcIdentity npc, Optional<UUID> owner, ContentId controller) {
    public NpcControlRecord {
        Objects.requireNonNull(npc);
        Objects.requireNonNull(owner);
        Objects.requireNonNull(controller);
    }
}
