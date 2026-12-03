package dev.ifelse.zirion.genesis.persistence.taming;

/** Closed list of native role pairs. Durable IDs are independent of the server's numeric role indexes. */
public enum ControlRoleBinding {
    WOLF_BLACK("Wolf_Black", "Genesis_Owned_Wolf_Black"),
    FOX("Fox", "Genesis_Owned_Fox");

    private final String source;
    private final String controlled;
    ControlRoleBinding(String source, String controlled) {
        this.source = source;
        this.controlled = controlled;
    }
    public String source() { return source; }
    public String controlled() { return controlled; }
}
