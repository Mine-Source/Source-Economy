package com.minesource.economy.api;

/** Namespaced escrow bucket owned by an integrating plugin. */
public record EscrowRef(String namespace, String id) {
    public EscrowRef {
        if (namespace == null || id == null) throw new IllegalArgumentException("Escrow namespace and id are required");
        namespace = namespace.trim().toLowerCase(java.util.Locale.ROOT);
        id = id.trim();
        if (!namespace.matches("[a-z0-9][a-z0-9._-]{0,47}")
                || !id.matches("[A-Za-z0-9][A-Za-z0-9._:-]{0,63}")) {
            throw new IllegalArgumentException("Invalid escrow reference");
        }
    }
    public String accountId() { return "API:" + namespace + ":" + id; }
}
