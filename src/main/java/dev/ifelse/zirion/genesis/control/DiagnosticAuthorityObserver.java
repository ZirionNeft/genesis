package dev.ifelse.zirion.genesis.control;

import dev.ifelse.zirion.genesis.core.wild.WildCandidateRecord.NpcIdentity;

/** Setup-only callback for explicitly created diagnostic fixtures; never expose it through a player API. */
public interface DiagnosticAuthorityObserver {
    void created(NpcIdentity npc);
    void contactRoleApplied(NpcIdentity npc, boolean inContact);
    DiagnosticAuthorityObserver NONE = new DiagnosticAuthorityObserver() {
        @Override public void created(NpcIdentity npc) {}
        @Override public void contactRoleApplied(NpcIdentity npc, boolean inContact) {}
    };
}
