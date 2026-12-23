package com.minesource.economy.vault;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.Currency;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Inv;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.Sql;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;

/** Persistence and rules of the vault (pages of real items). Every method is safe to call from the main thread. */
public final class VaultService {
    public static final int SLOTS = 45;

    public record PageData(String[] raw, Set<Integer> unlocked) {}

    private final SourceEconomyPlugin pl;
    private volatile Set<Material> blacklist = Set.of();

    VaultService(SourceEconomyPlugin pl) {
        this.pl = pl;
        reload();
    }

    void reload() {
        Set<Material> s = new HashSet<>();
        for (String n : pl.getConfig().getStringList("personal-vault.blacklist")) {
            Material m = Material.matchMaterial(n.trim());
            if (m == null) pl.getLogger().warning("personal-vault.blacklist: material desconocido '" + n + "' (ignorado)");
            else s.add(m);
        }
        blacklist = s;
    }

    int maxPages() { return Math.max(1, Math.min(8, pl.getConfig().getInt("personal-vault.max-pages", 8))); }

    int freePages() { return Math.max(1, Math.min(maxPages(), pl.getConfig().getInt("personal-vault.free-pages", 1))); }

    String currency() {
        String c = pl.getConfig().getString("personal-vault.currency", "");
        return c == null || c.isBlank() || !pl.currencies().exists(c) ? pl.currencies().defId() : c.toLowerCase();
    }

    BigDecimal price(int page) {
        String raw = pl.getConfig().getString("personal-vault.page-prices." + page);
        BigDecimal v = Money.dec(raw, null);
        if (v == null || v.signum() < 0) v = BigDecimal.valueOf(1000L).multiply(BigDecimal.valueOf(1L << Math.max(0, page - 2)));
        return Money.scale(currency(), v);
    }

    boolean allowed(ItemStack it) {
        if (it == null || it.getType().isAir()) return true;
        if (blacklist.contains(it.getType())) return false;
        return !(pl.getConfig().getBoolean("personal-vault.deny-shulker-boxes", false) && org.bukkit.Tag.SHULKER_BOXES.isTagged(it.getType()));
    }

    public CompletableFuture<PageData> load(UUID owner, int page) {
        String o = owner.toString();
        return pl.db().read(tx -> {
            String[] raw = new String[SLOTS];
            for (String[] r : Sql.list(tx, "SELECT slot, item_data FROM vault_items WHERE owner=? AND page=?", rs -> new String[]{rs.getString(1), rs.getString(2)}, o, page)) {
                int slot = Integer.parseInt(r[0]);
                if (slot >= 0 && slot < SLOTS) raw[slot] = r[1];
            }
            Set<Integer> unlocked = new HashSet<>(Sql.list(tx, "SELECT page FROM vault_pages WHERE owner=?", rs -> rs.getInt(1), o));
            return new PageData(raw, unlocked);
        });
    }

    /** Replaces a whole page atomically. Writes are ordered (single writer), so a later load always sees this save. */
    public CompletableFuture<Void> save(UUID owner, int page, String[] raw) {
        String o = owner.toString();
        String[] copy = raw.clone();
        return pl.db().tx(tx -> {
            Sql.exec(tx, "DELETE FROM vault_items WHERE owner=? AND page=?", o, page);
            for (int i = 0; i < copy.length; i++) {
                if (copy[i] != null) Sql.exec(tx, "INSERT INTO vault_items(owner,page,slot,item_data) VALUES(?,?,?,?)", o, page, i, copy[i]);
            }
            return null;
        });
    }

    /** Unlocks a page; the payer pays the page price unless {@code free}. Idempotent: never charges twice. */
    CompletableFuture<Void> unlock(UUID payer, UUID owner, int page, boolean free, String actor) {
        return pl.db().tx(tx -> {
            if (page < 2 || page > maxPages()) throw new EcoException("vault-bad-page", page);
            String o = owner.toString();
            if (Sql.count(tx, "SELECT COUNT(*) FROM vault_pages WHERE owner=? AND page=?", o, page) > 0) return null;
            if (!free) {
                String cur = currency();
                Currency c = pl.currencies().get(cur);
                if (c == null) throw new EcoException("unknown-currency", cur);
                BigDecimal price = price(page);
                if (price.signum() > 0) Ledger.transfer(tx, Acct.player(payer), Acct.TREASURY, cur, price, "VAULT_PAGE", "page " + page);
            }
            Sql.exec(tx, "INSERT INTO vault_pages(owner,page,ts) VALUES(?,?,?)", o, page, System.currentTimeMillis());
            Audit.log(tx, actor, "personal-vault.unlock", o, "page=" + page + (free ? " free" : ""));
            return null;
        });
    }

    CompletableFuture<Void> auditView(String actor, UUID owner) {
        return pl.db().tx(tx -> { Audit.log(tx, actor, "personal-vault.view", owner.toString(), ""); return null; });
    }

    List<String> blacklistNames() {
        List<String> l = new java.util.ArrayList<>();
        for (Material m : blacklist) l.add(m.name());
        return l;
    }

    /** Players who left items behind can be removed from the vault by admins through the database; counts for stats. */
    CompletableFuture<Long> countItems(UUID owner) {
        return pl.db().read(tx -> Sql.count(tx, "SELECT COUNT(*) FROM vault_items WHERE owner=?", owner.toString()));
    }

    static String encode(ItemStack it) { return Inv.encodeFull(it); }
}
