package dev.ifelse.zirion.genesis.persistence.taming;

/** Native wild role and the Genesis role that keeps the same NPC identity after adoption. */
public enum ControlRoleBinding {
    WOLF_BLACK("Wolf_Black", "Genesis_Owned_Wolf_Black"),
    WOLF_WHITE("Wolf_White", "Genesis_Owned_Wolf_White"),
    FOX("Fox", "Genesis_Owned_Fox");

    private static final ControlRoleBinding[] BINDINGS = values();
    private final String source;
    private final String controlled;
    ControlRoleBinding(String source, String controlled) {
        this.source = source;
        this.controlled = controlled;
    }
    public static ControlRoleBinding forSource(String role) {
        for (var binding : BINDINGS) {
            if (binding.source.equals(role)) return binding;
        }
        return null;
    }
    public static ControlRoleBinding forControlled(String role) {
        for (var binding : BINDINGS) {
            if (binding.controlled.equals(role)) return binding;
        }
        return null;
    }

    public String source() { return source; }
    public String controlled() { return controlled; }
}
