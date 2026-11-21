package dev.ifelse.zirion.genesis.persistence.taming;

import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;
import java.time.Instant;
import java.util.Objects;

/** Internal durable native birth evidence, never an owner/controller or a client-supplied origin assertion. */
public record WildOriginRecord(NpcIdentity npc, String spawnRole, String spawnConfig, Instant spawnInstant, String sourceSha256) {
    public WildOriginRecord {
        Objects.requireNonNull(npc); Objects.requireNonNull(spawnRole); Objects.requireNonNull(spawnConfig);
        Objects.requireNonNull(spawnInstant); Objects.requireNonNull(sourceSha256);
        if (spawnRole.isBlank() || spawnConfig.isBlank() || spawnRole.length()>256 || spawnConfig.length()>256
                || !sourceSha256.matches("[0-9a-f]{64}")) throw new IllegalArgumentException("Invalid native birth evidence");
    }
}
