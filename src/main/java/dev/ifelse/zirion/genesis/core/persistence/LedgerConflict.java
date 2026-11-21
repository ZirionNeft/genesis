package dev.ifelse.zirion.genesis.core.persistence;

/** Stable conflict categories for a coordinator; failure never authorizes ECS mutation. */
public final class LedgerConflict extends RuntimeException {
    public enum Reason { STALE_VERSION, PRECONDITION_CHANGED, OPERATION_ID_COLLISION, PROPOSAL_CHANGED, NPC_BINDING_CHANGED, NPC_ALREADY_BOUND }
    private final Reason reason;
    public LedgerConflict(Reason reason) { super(reason.name()); this.reason = reason; }
    public Reason reason() { return reason; }
}
