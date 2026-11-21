package dev.ifelse.zirion.genesis.control;

import com.hypixel.hytale.component.Component;
import com.hypixel.hytale.server.core.universe.world.storage.EntityStore;
import dev.ifelse.zirion.genesis.core.persistence.StateLedger.Version;
import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

import java.util.UUID;

/** Transient projection of a Genesis controller claim. SQLite remains authoritative. */
record GenesisNpcControl(NpcIdentity npc, UUID owner, UUID store, Version version) implements Component<EntityStore> {
    @Override public GenesisNpcControl clone() { return this; }
}
