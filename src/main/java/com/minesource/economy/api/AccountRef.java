package com.minesource.economy.api;

import java.util.Locale;
import java.util.UUID;

/** Public reference to a supported balance account; SYSTEM is deliberately not exposed. */
public record AccountRef(String type, String id) {
    public AccountRef {
        if (type == null || id == null) throw new IllegalArgumentException("Account type and id are required");
        type = type.trim().toUpperCase(Locale.ROOT);
        id = id.trim();
        if (!java.util.Set.of("PLAYER", "BANK", "COMPANY", "TREASURY", "ESCROW").contains(type)
                || id.isEmpty() || id.length() > 128 || id.indexOf('\u0000') >= 0) {
            throw new IllegalArgumentException("Unsupported account reference");
        }
        if (type.equals("PLAYER")) id = UUID.fromString(id).toString();
        if (type.equals("TREASURY") && !id.equals("main")) throw new IllegalArgumentException("Unknown treasury account");
    }

    public static AccountRef player(UUID player) { return new AccountRef("PLAYER", player.toString()); }
    public static AccountRef bank(String id) { return new AccountRef("BANK", id); }
    public static AccountRef company(String id) { return new AccountRef("COMPANY", id); }
    public static AccountRef treasury() { return new AccountRef("TREASURY", "main"); }
    public static AccountRef escrow(String id) { return new AccountRef("ESCROW", id); }
}
