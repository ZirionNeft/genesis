package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.genetics.RegistryFingerprint;
import dev.ifelse.zirion.genesis.core.wild.ObservableCanid;

/** Qualified native roles and their data; storageId is the stable key in NPC control records. */
public record ControlRoleBinding(String storageId, String controlled, ObservableCanid observation,
                                 RegistryFingerprint wildFingerprint, RegistryFingerprint ownedFingerprint,
                                 String baseWildRole, int wildRounds, int releasedRounds,
                                 String attackRoot, String calmReaction) {
    public String source() { return observation.role(); }
}
