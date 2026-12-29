package com.minesource.economy.showcase;

import com.minesource.economy.ah.AuctionModule;
import com.minesource.economy.ah.AuctionService;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.ClusterEvents;
import com.minesource.economy.core.ClusterJobGuard;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Sql;
import com.minesource.economy.market.MarketHub;
import com.minesource.economy.market.MarketModels.Market;
import com.minesource.economy.market.MarketModels.Product;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** Database access and candidate pools for showcases. */
public final class ShowcaseService {
    public static final String AUCTION = "AUCTION";
    public static final String SHOP = "SHOP";

    public record Showcase(long id, String name, String world, int x, int y, int z, String source, String market, String productIds, String category,
                           String auctionType, int rotateSec, boolean label, boolean enabled) {
        public Set<Long> productSet() {
            Set<Long> s = new HashSet<>();
            if (productIds == null) return s;
            for (String p : productIds.split(",")) {
                try { if (!p.isBlank()) s.add(Long.parseLong(p.trim())); } catch (NumberFormatException ignored) { /* skip bad id */ }
            }
            return s;
        }
    }

    /** Something a showcase can display. ref is unique across kinds ("A:12", "P:7"). */
    public record Cand(String ref, String kind, long id, String itemData, String material, String name, int amount, String currency, BigDecimal price,
                       long ends, boolean bin, String market) {}

    private static final Set<String> COLUMNS = Set.of("name", "source", "market", "product_ids", "category", "auction_type", "rotate_sec", "label", "enabled");

    private final SourceEconomyPlugin pl;

    ShowcaseService(SourceEconomyPlugin pl) { this.pl = pl; }

    static Showcase map(ResultSet rs) throws SQLException {
        return new Showcase(rs.getLong("id"), rs.getString("name"), rs.getString("world"), rs.getInt("x"), rs.getInt("y"), rs.getInt("z"),
                rs.getString("source") == null ? AUCTION : rs.getString("source"), rs.getString("market"), rs.getString("product_ids"), rs.getString("category"),
                rs.getString("auction_type") == null ? "ALL" : rs.getString("auction_type"), Math.max(10, rs.getInt("rotate_sec")), rs.getInt("label") == 1, rs.getInt("enabled") == 1);
    }

    CompletableFuture<List<Showcase>> all() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM showcases ORDER BY id", ShowcaseService::map));
    }

    CompletableFuture<Showcase> get(long id) {
        return pl.db().read(tx -> Sql.one(tx, "SELECT * FROM showcases WHERE id=?", ShowcaseService::map, id));
    }

    CompletableFuture<Showcase> find(String idOrName) {
        return pl.db().read(tx -> {
            try { return Sql.one(tx, "SELECT * FROM showcases WHERE id=?", ShowcaseService::map, Long.parseLong(idOrName.trim())); }
            catch (NumberFormatException e) { return Sql.one(tx, "SELECT * FROM showcases WHERE " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?"), ShowcaseService::map, idOrName.trim()); }
        });
    }

    CompletableFuture<Long> create(String actor, String world, int x, int y, int z, String source, String market, int rotateSec) {
        int max = Math.max(1, pl.getConfig().getInt("showcases.max", 50));
        return pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "showcase:mutate");
            if (guard == null) throw new IllegalStateException("Showcase configuration is being changed on another server");
            try (guard) {
            if (Sql.count(tx, "SELECT COUNT(*) FROM showcases") >= max) throw new EcoException("showcase-max", max);
            if (Sql.count(tx, "SELECT COUNT(*) FROM showcases WHERE world=? AND x=? AND y=? AND z=?", world, x, y, z) > 0) throw new EcoException("showcase-pos-used");
            if (source.equals(SHOP) && Sql.count(tx, "SELECT COUNT(*) FROM markets WHERE id=?", market) == 0) throw new EcoException("market-not-found");
            long id = Sql.insert(tx, "INSERT INTO showcases(world,x,y,z,source,market,rotate_sec,created,creator) VALUES(?,?,?,?,?,?,?,?,?)",
                    world, x, y, z, source, source.equals(SHOP) ? market : null, Math.max(10, Math.min(86_400, rotateSec)), Sql.now(tx), actor);
            Sql.exec(tx, "UPDATE showcases SET name=? WHERE id=?", "vitrina-" + id, id);
            Audit.log(tx, actor, "showcase.create", String.valueOf(id), source + " " + world + " " + x + "," + y + "," + z);
            ClusterEvents.publish(tx, pl, "SHOWCASE_RELOAD", "");
            return id;
            }
        });
    }

    CompletableFuture<Void> delete(String actor, long id) {
        return pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "showcase:mutate");
            if (guard == null) throw new IllegalStateException("Showcase configuration is being changed on another server");
            try (guard) {
            Sql.exec(tx, "DELETE FROM showcases WHERE id=?", id);
            Audit.log(tx, actor, "showcase.delete", String.valueOf(id), "");
            ClusterEvents.publish(tx, pl, "SHOWCASE_RELOAD", "");
            return null;
            }
        });
    }

    /** Validated single-column update. Every value is checked here so no caller can store something that breaks a showcase. */
    CompletableFuture<Void> set(String actor, long id, String column, Object value) {
        return pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "showcase:mutate");
            if (guard == null) throw new IllegalStateException("Showcase configuration is being changed on another server");
            try (guard) {
            if (!COLUMNS.contains(column)) throw new EcoException("internal-error");
            Object v = value;
            switch (column) {
                case "name" -> {
                    String n = String.valueOf(value).trim();
                    if (!n.matches("[A-Za-z0-9_-]{1,24}")) throw new EcoException("showcase-bad-name");
                    if (Sql.count(tx, "SELECT COUNT(*) FROM showcases WHERE " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?") + " AND id<>?", n, id) > 0) throw new EcoException("showcase-name-used");
                    v = n;
                }
                case "source" -> {
                    String s = String.valueOf(value).toUpperCase(Locale.ROOT);
                    if (!s.equals(AUCTION) && !s.equals(SHOP)) throw new EcoException("internal-error");
                    v = s;
                }
                case "market" -> {
                    if (value != null && Sql.count(tx, "SELECT COUNT(*) FROM markets WHERE id=?", String.valueOf(value)) == 0) throw new EcoException("market-not-found");
                }
                case "product_ids" -> {
                    if (value != null) {
                        StringBuilder sb = new StringBuilder();
                        for (String part : String.valueOf(value).split("[,\\s]+")) {
                            if (part.isBlank()) continue;
                            try { sb.append(sb.length() > 0 ? "," : "").append(Long.parseLong(part.trim())); }
                            catch (NumberFormatException e) { throw new EcoException("invalid-number"); }
                        }
                        v = sb.length() == 0 ? null : sb.toString();
                    }
                }
                case "category" -> {
                    if (value != null && !java.util.Arrays.asList(AuctionService.CATEGORIES).contains(String.valueOf(value))) throw new EcoException("internal-error");
                }
                case "auction_type" -> {
                    String t = String.valueOf(value).toUpperCase(Locale.ROOT);
                    if (!Set.of("ALL", "BIN", "AUCTION").contains(t)) throw new EcoException("internal-error");
                    v = t;
                }
                case "rotate_sec" -> {
                    int n;
                    try { n = Integer.parseInt(String.valueOf(value).trim()); } catch (NumberFormatException e) { throw new EcoException("invalid-number"); }
                    v = Math.max(10, Math.min(86_400, n));
                }
                case "label", "enabled" -> v = Boolean.parseBoolean(String.valueOf(value)) ? 1 : 0;
                default -> { }
            }
            Sql.exec(tx, "UPDATE showcases SET " + column + "=? WHERE id=?", v, id);
            Audit.log(tx, actor, "showcase.set", String.valueOf(id), column + "=" + v);
            ClusterEvents.publish(tx, pl, "SHOWCASE_RELOAD", "");
            return null;
            }
        });
    }

    /** Adds or removes one product from the "specific items" list of a showcase (read-modify-write in one transaction). */
    CompletableFuture<Void> toggleProduct(String actor, long showcaseId, long productId) {
        return pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "showcase:mutate");
            if (guard == null) throw new IllegalStateException("Showcase configuration is being changed on another server");
            try (guard) {
            String cur = Sql.one(tx, "SELECT product_ids FROM showcases WHERE id=?", rs -> rs.getString(1), showcaseId);
            Set<Long> set = new java.util.LinkedHashSet<>();
            if (cur != null) for (String part : cur.split(",")) {
                try { if (!part.isBlank()) set.add(Long.parseLong(part.trim())); } catch (NumberFormatException ignored) { /* drop corrupt entry */ }
            }
            if (!set.remove(productId)) set.add(productId);
            StringBuilder sb = new StringBuilder();
            for (Long l : set) sb.append(sb.length() > 0 ? "," : "").append(l);
            Sql.exec(tx, "UPDATE showcases SET product_ids=? WHERE id=?", sb.length() == 0 ? null : sb.toString(), showcaseId);
            Audit.log(tx, actor, "showcase.items", String.valueOf(showcaseId), sb.toString());
            ClusterEvents.publish(tx, pl, "SHOWCASE_RELOAD", "");
            return null;
            }
        });
    }

    // ------------------------------------------------------------------ pools

    /** What this showcase may display right now (already filtered). Safe to call from the main thread. */
    CompletableFuture<List<Cand>> pool(Showcase sc) {
        if (sc.source().equals(AUCTION)) return auctionPool(sc);
        return shopPool(sc);
    }

    private CompletableFuture<List<Cand>> auctionPool(Showcase sc) {
        if (!(pl.module("auction") instanceof AuctionModule am) || am.service() == null) return CompletableFuture.completedFuture(new ArrayList<>());
        String type = sc.auctionType().equals("ALL") ? null : sc.auctionType();
        var filter = new AuctionService.Filter(sc.category(), type, "ending", null, null);
        return am.service().list(filter).thenApply(list -> {
            List<Cand> out = new ArrayList<>();
            for (var a : list) {
                out.add(new Cand("A:" + a.id(), AUCTION, a.id(), a.itemData(), a.material(), a.itemName(), a.amount(), a.currency(), a.shownPrice(), a.ends(), a.isBin(), null));
            }
            return out;
        });
    }

    private CompletableFuture<List<Cand>> shopPool(Showcase sc) {
        if (pl.module("shop") == null && pl.module("markets") == null) return CompletableFuture.completedFuture(new ArrayList<>());
        if (sc.market() == null) return CompletableFuture.completedFuture(new ArrayList<>());
        MarketHub hub = MarketHub.of(pl);
        Set<Long> only = sc.productSet();
        return hub.service.market(sc.market()).thenCompose((Market m) -> {
            if (m == null || !m.enabled()) return CompletableFuture.<List<Cand>>completedFuture(new ArrayList<>());
            return hub.service.products(sc.market(), null, false).thenApply((List<Product> list) -> {
                List<Cand> out = new ArrayList<>();
                for (Product p : list) {
                    if (!only.isEmpty() && !only.contains(p.id())) continue;
                    if (p.buy() == null || p.stock() == 0) continue;
                    BigDecimal price = p.effectiveBuy(m.discountPct());
                    out.add(new Cand("P:" + p.id(), SHOP, p.id(), p.itemData(), p.material(), p.name(), 1, m.currency(), price, 0L, false, m.id()));
                }
                return out;
            });
        });
    }

    /** Which of these refs are no longer valid (sold, expired, removed, out of stock)? */
    CompletableFuture<Set<String>> invalid(Set<String> refs) {
        return pl.db().read(tx -> {
            Set<String> bad = new HashSet<>();
            long now = Sql.now(tx);
            for (String r : refs) {
                long id;
                try { id = Long.parseLong(r.substring(2)); } catch (NumberFormatException e) { bad.add(r); continue; }
                if (r.startsWith("A:")) {
                    if (Sql.count(tx, "SELECT COUNT(*) FROM auctions WHERE id=? AND state='ACTIVE' AND ends>?", id, now) == 0) bad.add(r);
                } else {
                    if (Sql.count(tx, "SELECT COUNT(*) FROM market_products WHERE id=? AND active=1 AND stock<>0", id) == 0) bad.add(r);
                }
            }
            return bad;
        });
    }
}
