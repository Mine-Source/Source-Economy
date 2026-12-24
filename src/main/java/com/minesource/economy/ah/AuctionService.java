package com.minesource.economy.ah;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.ClusterJobGuard;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Inv;
import com.minesource.economy.core.ItemOperation;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Mailbox;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.Notify;
import com.minesource.economy.core.OperationStore;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.SqlDialect;
import com.minesource.economy.core.Tx;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

public final class AuctionService {
    private final SourceEconomyPlugin pl;
    public static final Acct ESCROW = Acct.escrow("AH");

    public AuctionService(SourceEconomyPlugin pl) { this.pl = pl; }

    public record Auction(long id, String seller, String sellerName, String itemData, String material, String itemName, int amount, String category,
                          String currency, String type, BigDecimal startPrice, BigDecimal buyNow, BigDecimal currentBid, String bidder, String bidderName,
                          int bidCount, long created, long ends, int extensions, String state) {
        public boolean isBin() { return type.equals("BIN"); }
        public BigDecimal shownPrice() { return isBin() ? startPrice : (currentBid != null ? currentBid : startPrice); }
    }

    public record Filter(String category, String type, String sort, UUID favoritesOf, UUID sellerOnly, UUID bidderOnly) {
        public Filter(String category, String type, String sort, UUID favoritesOf, UUID sellerOnly) { this(category, type, sort, favoritesOf, sellerOnly, null); }
        public Filter withCategory(String c) { return new Filter(c, type, sort, favoritesOf, sellerOnly, bidderOnly); }
        public Filter withType(String t) { return new Filter(category, t, sort, favoritesOf, sellerOnly, bidderOnly); }
        public Filter withSort(String s) { return new Filter(category, type, s, favoritesOf, sellerOnly, bidderOnly); }
        public Filter withFavorites(UUID u) { return new Filter(category, type, sort, u, sellerOnly, bidderOnly); }
    }

    public static final String[] CATEGORIES = {"blocks", "weapons", "armor", "tools", "food", "misc"};
    public static final String[] SORTS = {"ending", "newest", "price_asc", "price_desc"};

    public static String categoryOf(Material m) {
        String n = m.name();
        if (n.endsWith("_HELMET") || n.endsWith("_CHESTPLATE") || n.endsWith("_LEGGINGS") || n.endsWith("_BOOTS") || n.equals("SHIELD") || n.equals("ELYTRA") || n.equals("TURTLE_HELMET")) return "armor";
        if (n.endsWith("_SWORD") || n.equals("BOW") || n.equals("CROSSBOW") || n.equals("TRIDENT") || n.equals("ARROW") || n.equals("MACE")) return "weapons";
        if (n.endsWith("_PICKAXE") || n.endsWith("_SHOVEL") || n.endsWith("_HOE") || n.endsWith("_AXE") || n.equals("FISHING_ROD") || n.equals("SHEARS") || n.equals("FLINT_AND_STEEL")) return "tools";
        if (m.isEdible()) return "food";
        if (m.isBlock()) return "blocks";
        return "misc";
    }

    static Auction map(ResultSet rs) throws SQLException {
        return new Auction(rs.getLong("id"), rs.getString("seller"), rs.getString("seller_name"), rs.getString("item_data"), rs.getString("material"), rs.getString("item_name"),
                rs.getInt("amount"), rs.getString("category"), rs.getString("currency"), rs.getString("type"), Sql.decOr0(rs, "start_price"), Sql.dec(rs, "buy_now"),
                Sql.dec(rs, "current_bid"), rs.getString("bidder"), rs.getString("bidder_name"), rs.getInt("bid_count"), rs.getLong("created"), rs.getLong("ends"),
                rs.getInt("extensions"), rs.getString("state"));
    }

    /** Exact decimal sort for positive canonical money strings; avoids floating-point rounding. */
    private static String exactPriceOrder(SqlDialect dialect, boolean ascending) {
        String value = "COALESCE(current_bid,start_price)";
        String position;
        String substring;
        String trimFraction;
        if (dialect == SqlDialect.POSTGRESQL) {
            position = "POSITION('.' IN " + value + ")";
            substring = "SUBSTRING";
            trimFraction = "RTRIM";
        } else if (dialect == SqlDialect.MYSQL || dialect == SqlDialect.MARIADB) {
            position = "LOCATE('.', " + value + ")";
            substring = "SUBSTRING";
            trimFraction = "TRIM";
        } else {
            position = "INSTR(" + value + ",'.')";
            substring = "SUBSTR";
            trimFraction = "RTRIM";
        }
        String integerPart = dialect == SqlDialect.POSTGRESQL
                ? substring + "(" + value + " FROM 1 FOR " + position + "-1)"
                : substring + "(" + value + ",1," + position + "-1)";
        String fractionPart = dialect == SqlDialect.POSTGRESQL
                ? substring + "(" + value + " FROM " + position + "+1)"
                : substring + "(" + value + "," + position + "+1)";
        String integer = "CASE WHEN " + position + ">0 THEN " + integerPart + " ELSE " + value + " END";
        String trimmedFraction = dialect == SqlDialect.MYSQL || dialect == SqlDialect.MARIADB
                ? trimFraction + "(TRAILING '0' FROM " + fractionPart + ")"
                : trimFraction + "(" + fractionPart + ",'0')";
        String fraction = "CASE WHEN " + position + ">0 THEN " + trimmedFraction + " ELSE '' END";
        String paddedFraction = dialect == SqlDialect.MYSQL || dialect == SqlDialect.MARIADB
                ? "SUBSTRING(CONCAT(" + fraction + ",'000000000000000000000000000000'),1,30)"
                : "SUBSTR((" + fraction + " || '000000000000000000000000000000'),1,30)";
        String direction = ascending ? "ASC" : "DESC";
        return "LENGTH(" + integer + ") " + direction + ", " + integer + " " + direction
                + ", " + paddedFraction + " " + direction;
    }

    public CompletableFuture<List<Auction>> list(Filter f) {
        return pl.db().read(tx -> {
            StringBuilder sql = new StringBuilder("SELECT * FROM auctions WHERE state='ACTIVE' AND ends>?");
            List<Object> p = new ArrayList<>();
            p.add(Sql.now(tx));
            if (f.category() != null) { sql.append(" AND category=?"); p.add(f.category()); }
            if (f.type() != null) { sql.append(" AND type=?"); p.add(f.type()); }
            if (f.sellerOnly() != null) { sql.append(" AND seller=?"); p.add(f.sellerOnly().toString()); }
            if (f.favoritesOf() != null) { sql.append(" AND id IN (SELECT auction_id FROM auction_favorites WHERE player=?)"); p.add(f.favoritesOf().toString()); }
            if (f.bidderOnly() != null) { sql.append(" AND id IN (SELECT auction_id FROM auction_bids WHERE bidder=?)"); p.add(f.bidderOnly().toString()); }
            switch (f.sort()) {
                case "newest" -> sql.append(" ORDER BY id DESC");
                case "price_asc" -> sql.append(" ORDER BY ").append(exactPriceOrder(tx.dialect(), true)).append(", id ASC");
                case "price_desc" -> sql.append(" ORDER BY ").append(exactPriceOrder(tx.dialect(), false)).append(", id DESC");
                default -> sql.append(" ORDER BY ends ASC");
            }
            sql.append(" LIMIT 1500");
            return Sql.list(tx, sql.toString(), AuctionService::map, p.toArray());
        });
    }

    public CompletableFuture<Auction> get(long id) {
        return pl.db().read(tx -> Sql.one(tx, "SELECT * FROM auctions WHERE id=?", AuctionService::map, id));
    }

    public CompletableFuture<Set<Long>> favorites(UUID p) {
        return pl.db().read(tx -> new HashSet<>(Sql.list(tx, "SELECT auction_id FROM auction_favorites WHERE player=?", rs -> rs.getLong(1), p.toString())));
    }

    public CompletableFuture<Boolean> toggleFavorite(UUID p, long id) {
        return pl.db().tx(tx -> {
            int n = Sql.exec(tx, "DELETE FROM auction_favorites WHERE player=? AND auction_id=?", p, id);
            if (n > 0) return false;
            Sql.exec(tx, "INSERT INTO auction_favorites(player,auction_id) VALUES(?,?)", p, id);
            return true;
        });
    }

    public int maxListings(Player p) {
        int best = pl.getConfig().getInt("auction-house.max-listings", 10);
        for (var pe : p.getEffectivePermissions()) {
            String n = pe.getPermission();
            if (pe.getValue() && n.startsWith("sourceeconomy.ah.limit.")) {
                try { best = Math.max(best, Integer.parseInt(n.substring("sourceeconomy.ah.limit.".length()))); } catch (NumberFormatException ignored) {}
            }
        }
        return best;
    }

    /** Creates a listing. The item must already be removed from the player's hand; it is returned through the mailbox on failure. */
    public CompletableFuture<Long> create(Player p, ItemStack item, int amount, String type, BigDecimal price, BigDecimal buyNow, int hours, String cur) {
        UUID id = p.getUniqueId();
        String name = p.getName();
        int max = maxListings(p);
        if (item == null || item.getType().isAir() || amount <= 0 || amount != item.getAmount()) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        if (!"BIN".equals(type) && !"AUCTION".equals(type)) return CompletableFuture.failedFuture(new EcoException("invalid-number"));
        if (cur == null || !pl.currencies().exists(cur)) return CompletableFuture.failedFuture(new EcoException("unknown-currency", cur));
        if (hours < 1 || hours > pl.getConfig().getInt("auction-house.max-duration-hours", 168)) {
            return CompletableFuture.failedFuture(new EcoException("invalid-number"));
        }
        if (price == null) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        final BigDecimal listingPrice = Money.scale(cur, price);
        final BigDecimal buyNowPrice = buyNow == null ? null : Money.scale(cur, buyNow);
        final String itemType = item.getType().name();
        String itemName = Inv.name(item);
        String cat = categoryOf(item.getType());
        BigDecimal feePct = Money.dec(pl.getConfig().getString("auction-house.listing-fee-percent", "1"), BigDecimal.ZERO);
        BigDecimal minP = Money.dec(pl.getConfig().getString("auction-house.min-price", "1"), BigDecimal.ONE);
        BigDecimal maxP = Money.dec(pl.getConfig().getString("auction-house.max-price", "1000000000"), null);
        if (listingPrice.signum() <= 0 || minP.signum() < 0 || (maxP != null && maxP.compareTo(minP) < 0)
                || feePct.signum() < 0 || feePct.compareTo(BigDecimal.valueOf(100)) > 0) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        if (listingPrice.compareTo(minP) < 0 || (maxP != null && listingPrice.compareTo(maxP) > 0)) {
            return CompletableFuture.failedFuture(new EcoException("ah-price-range", Money.plain(cur, minP)));
        }
        if (buyNowPrice != null && (buyNowPrice.compareTo(listingPrice) <= 0 || (maxP != null && buyNowPrice.compareTo(maxP) > 0))) {
            return CompletableFuture.failedFuture(new EcoException("ah-buynow-low"));
        }
        final ItemOperation operation;
        try {
            operation = Mailbox.prepareRemoval(p, item, amount, "ah-listing");
        } catch (RuntimeException | LinkageError error) {
            return CompletableFuture.failedFuture(error);
        }
        final String serializedItemData = operation.itemData();
        CompletableFuture<Long> f = pl.db().tx(tx -> {
            String operationId = operation.operationId();
            String fingerprint = OperationStore.fingerprint("AUCTION_LISTING", id.toString(), name,
                    serializedItemData, Integer.toString(amount), cat, cur, type, listingPrice.toPlainString(),
                    buyNowPrice == null ? null : buyNowPrice.toPlainString(), Long.toString(hours));
            if (!OperationStore.begin(tx, operationId, "AUCTION_LISTING", fingerprint)) {
                Long previous = Sql.one(tx, "SELECT id FROM auctions WHERE operation_id=?", rs -> rs.getLong(1), operationId);
                if (previous == null) throw new SQLException("Auction operation receipt exists without its listing: " + operationId);
                return previous;
            }
            if (Sql.count(tx, "SELECT COUNT(*) FROM auctions WHERE seller=? AND state='ACTIVE'", id.toString()) >= max) throw new EcoException("ah-limit", max);
            BigDecimal fee = Money.scale(cur, Money.pct(listingPrice, feePct));
            if (fee.signum() > 0) Ledger.transferOnce(tx, Acct.player(id), Acct.TREASURY, cur, fee,
                    "AH_LISTING_FEE", "listing", operationId + ":fee");
            long now = Sql.now(tx);
            long auctionId = Sql.insert(tx, "INSERT INTO auctions(seller,seller_name,item_data,material,item_name,amount,category,currency,type,start_price,buy_now,created,ends,state,operation_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,'ACTIVE',?)",
                    id, name, serializedItemData, itemType, itemName, amount, cat, cur, type, listingPrice, buyNowPrice,
                    now, now + hours * 3_600_000L, operationId);
            Mailbox.commitItemOperation(tx, operation);
            OperationStore.complete(tx, operationId, Long.toString(auctionId));
            return auctionId;
        });
        f.whenComplete((r, t) -> { if (t != null) Mailbox.refundItemOperation(operation); });
        return f;
    }

    public record BidResult(BigDecimal amount, boolean bought, long endsAt) {}

    private static String encodeBidResult(BidResult result) {
        return result.amount().toPlainString() + "|" + result.bought() + "|" + result.endsAt();
    }

    private static BidResult decodeBidResult(Tx tx, String operationId) throws SQLException {
        String stored = OperationStore.result(tx, operationId);
        if (stored == null) throw new EcoException("operation-incomplete");
        String[] fields = stored.split("\\|", 3);
        if (fields.length != 3) throw new EcoException("operation-incomplete");
        try {
            return new BidResult(new BigDecimal(fields[0]), Boolean.parseBoolean(fields[1]), Long.parseLong(fields[2]));
        } catch (RuntimeException invalid) {
            throw new EcoException("operation-incomplete");
        }
    }

    public CompletableFuture<BidResult> bid(Player p, long auctionId, BigDecimal amount) {
        return bid(p, auctionId, amount, UUID.randomUUID().toString());
    }

    /** Reuse operationId when the same bid request is retried after an uncertain response. */
    public CompletableFuture<BidResult> bid(Player p, long auctionId, BigDecimal amount, String operationId) {
        UUID id = p.getUniqueId();
        String name = p.getName();
        if (amount == null || amount.signum() <= 0 || operationId == null
                || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        BigDecimal incrementPct = Money.dec(pl.getConfig().getString("auction-house.min-bid-increment-percent", "5"), BigDecimal.valueOf(5));
        long window = pl.getConfig().getLong("auction-house.anti-snipe.window-seconds", 120) * 1000L;
        long extend = pl.getConfig().getLong("auction-house.anti-snipe.extend-seconds", 120) * 1000L;
        int maxExt = pl.getConfig().getInt("auction-house.anti-snipe.max-extensions", 10);
        BigDecimal commission = Money.dec(pl.getConfig().getString("auction-house.commission-percent", "5"), BigDecimal.ZERO);
        if (incrementPct.signum() < 0 || incrementPct.compareTo(BigDecimal.valueOf(100)) > 0
                || commission.signum() < 0 || commission.compareTo(BigDecimal.valueOf(100)) > 0) {
            return CompletableFuture.failedFuture(new EcoException("invalid-number"));
        }
        return pl.db().tx(tx -> {
            Auction a = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM auctions WHERE id=?"), AuctionService::map, auctionId);
            if (a == null) throw new EcoException("ah-gone");
            BigDecimal amt = Money.scale(a.currency(), amount);
            String fingerprint = OperationStore.fingerprint("AUCTION_BID", id.toString(),
                    Long.toString(auctionId), amt.toPlainString());
            if (!OperationStore.begin(tx, operationId, "AUCTION_BID", fingerprint)) {
                return decodeBidResult(tx, operationId);
            }

            long now = Sql.now(tx);
            if (!a.state().equals("ACTIVE") || a.ends() <= now) throw new EcoException("ah-gone");
            if (a.isBin()) throw new EcoException("ah-not-auction");
            if (a.seller().equals(id.toString())) throw new EcoException("ah-own");
            if (amt.signum() <= 0) throw new EcoException("invalid-amount");

            BidResult result;
            if (a.buyNow() != null && amt.compareTo(a.buyNow()) >= 0) {
                result = doBuy(tx, a, id, name, a.buyNow(), now, commission, operationId);
            } else {
                BigDecimal min = minBid(a, incrementPct);
                if (amt.compareTo(min) < 0) throw new EcoException("ah-bid-low", Money.plain(a.currency(), min));
                if (a.bidder() != null) {
                    Ledger.transferOnce(tx, ESCROW, Acct.player(a.bidder()), a.currency(), a.currentBid(),
                            "AH_REFUND", "outbid #" + a.id(), operationId + ":outbid-refund");
                    Notify.to(tx, UUID.fromString(a.bidder()), "ah-outbid", a.itemName(), Money.fmt(a.currency(), amt));
                }
                Ledger.transferOnce(tx, Acct.player(id), ESCROW, a.currency(), amt,
                        "AH_BID", "bid #" + a.id(), operationId + ":escrow");
                long ends = a.ends();
                int ext = a.extensions();
                if (window > 0 && extend > 0 && ends - now <= window && ext < maxExt) {
                    ends += extend;
                    ext++;
                }
                Sql.exec(tx, "UPDATE auctions SET current_bid=?, bidder=?, bidder_name=?, bid_count=bid_count+1, ends=?, extensions=? "
                                + "WHERE id=? AND state='ACTIVE'",
                        amt, id, name, ends, ext, a.id());
                Sql.exec(tx, "INSERT INTO auction_bids(auction_id,bidder,bidder_name,amount,ts,operation_id) VALUES(?,?,?,?,?,?)",
                        a.id(), id, name, amt, now, operationId);
                result = new BidResult(amt, false, ends);
            }
            OperationStore.complete(tx, operationId, encodeBidResult(result));
            return result;
        });
    }

    public BigDecimal minBid(Auction a) {
        return minBid(a, Money.dec(pl.getConfig().getString("auction-house.min-bid-increment-percent", "5"), BigDecimal.valueOf(5)));
    }

    private BigDecimal minBid(Auction a, BigDecimal pct) {
        if (a.bidder() == null) return Money.scale(a.currency(), a.startPrice());
        BigDecimal inc = Money.pct(a.currentBid(), pct);
        BigDecimal unit = BigDecimal.ONE.movePointLeft(pl.currencies().getOrDefault(a.currency()).decimals());
        return Money.scale(a.currency(), a.currentBid().add(inc.max(unit)));
    }

    private BidResult doBuy(Tx tx, Auction a, UUID buyer, String buyerName, BigDecimal price,
                             long now, BigDecimal commission, String operationId) throws SQLException {
        if (a.bidder() != null) {
            Ledger.transferOnce(tx, ESCROW, Acct.player(a.bidder()), a.currency(), a.currentBid(),
                    "AH_REFUND", "buy-now #" + a.id(), operationId + ":prior-bid-refund");
        }
        UUID seller = UUID.fromString(a.seller());
        Ledger.Settlement settlement = Ledger.settleOnceResult(tx, Acct.player(buyer), Acct.player(seller),
                a.currency(), price, commission, "INCOME", seller, "AH_SALE",
                "#" + a.id() + " " + a.itemName(), operationId + ":sale");
        Mailbox.add(tx, buyer, Inv.decodeOr(a.itemData(), a.material()), a.amount(),
                "ah:" + a.itemName(), operationId + ":item");
        int changed = Sql.exec(tx,
                "UPDATE auctions SET state='SOLD', bidder=?, bidder_name=?, current_bid=?, ends=? WHERE id=? AND state='ACTIVE'",
                buyer, buyerName, price, now, a.id());
        if (changed != 1) throw new EcoException("ah-gone");
        Notify.to(tx, seller, "ah-sold", a.itemName(), Money.fmt(a.currency(), settlement.net()), buyerName);
        return new BidResult(price, true, now);
    }

    public CompletableFuture<BidResult> buyNow(Player p, long auctionId) {
        return buyNow(p, auctionId, UUID.randomUUID().toString());
    }

    public CompletableFuture<BidResult> buyNow(Player p, long auctionId, String operationId) {
        UUID id = p.getUniqueId();
        String name = p.getName();
        if (operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        BigDecimal commission = Money.dec(pl.getConfig().getString("auction-house.commission-percent", "5"), BigDecimal.ZERO);
        if (commission.signum() < 0 || commission.compareTo(BigDecimal.valueOf(100)) > 0) {
            return CompletableFuture.failedFuture(new EcoException("invalid-number"));
        }
        return pl.db().tx(tx -> {
            Auction a = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM auctions WHERE id=?"), AuctionService::map, auctionId);
            if (a == null) throw new EcoException("ah-gone");
            String fingerprint = OperationStore.fingerprint("AUCTION_BUY_NOW", id.toString(), Long.toString(auctionId));
            if (!OperationStore.begin(tx, operationId, "AUCTION_BUY_NOW", fingerprint)) {
                return decodeBidResult(tx, operationId);
            }
            long now = Sql.now(tx);
            if (!a.state().equals("ACTIVE") || a.ends() <= now) throw new EcoException("ah-gone");
            if (a.seller().equals(id.toString())) throw new EcoException("ah-own");
            BigDecimal price = a.isBin() ? a.startPrice() : a.buyNow();
            if (price == null) throw new EcoException("ah-no-buynow");
            BidResult result = doBuy(tx, a, id, name, price, now, commission, operationId);
            OperationStore.complete(tx, operationId, encodeBidResult(result));
            return result;
        });
    }

    public CompletableFuture<Void> cancel(Player p, long auctionId, boolean admin) {
        return cancel(p, auctionId, admin, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> cancel(Player p, long auctionId, boolean admin, String operationId) {
        UUID id = p.getUniqueId();
        String actor = p.getName();
        if (operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        return pl.db().tx(tx -> {
            Auction a = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM auctions WHERE id=?"), AuctionService::map, auctionId);
            if (a == null) throw new EcoException("ah-gone");
            String fingerprint = OperationStore.fingerprint("AUCTION_CANCEL", id.toString(),
                    Long.toString(auctionId), Boolean.toString(admin));
            if (!OperationStore.begin(tx, operationId, "AUCTION_CANCEL", fingerprint)) return null;
            if (!a.state().equals("ACTIVE")) throw new EcoException("ah-gone");
            boolean own = a.seller().equals(id.toString());
            if (!own && !admin) throw new EcoException("no-permission");
            if (a.bidCount() > 0 && !admin) throw new EcoException("ah-has-bids");
            if (a.bidder() != null) {
                Ledger.transferOnce(tx, ESCROW, Acct.player(a.bidder()), a.currency(), a.currentBid(),
                        "AH_REFUND", "cancelled #" + a.id(), operationId + ":bid-refund");
            }
            Mailbox.add(tx, UUID.fromString(a.seller()), Inv.decodeOr(a.itemData(), a.material()),
                    a.amount(), "ah-cancelled", operationId + ":item");
            int changed = Sql.exec(tx, "UPDATE auctions SET state='CANCELLED' WHERE id=? AND state='ACTIVE'", a.id());
            if (changed != 1) throw new EcoException("ah-gone");
            if (!own) Audit.log(tx, actor, "ah.cancel", String.valueOf(a.id()), a.itemName());
            OperationStore.complete(tx, operationId, "cancelled");
            return null;
        });
    }

    /** Settles finished listings. Runs every few seconds; every listing has a deterministic settlement key. */
    public void settleExpired() {
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "auction:settlement");
            if (guard == null) return null;
            try (guard) {
            long now = Sql.now(tx);
            List<Auction> list = Sql.list(tx,
                    tx.dialect().selectForUpdate(
                            "SELECT * FROM auctions WHERE state='ACTIVE' AND ends<=? ORDER BY ends,id LIMIT 100"),
                    AuctionService::map, now);
            BigDecimal commission = Money.dec(pl.getConfig().getString("auction-house.commission-percent", "5"), BigDecimal.ZERO);
            for (Auction a : list) {
                String operationId = "auction-expire:" + a.id();
                String fingerprint = OperationStore.fingerprint("AUCTION_EXPIRE", Long.toString(a.id()),
                        a.bidder(), a.currentBid() == null ? null : a.currentBid().toPlainString(), Long.toString(a.ends()));
                if (!OperationStore.begin(tx, operationId, "AUCTION_EXPIRE", fingerprint)) continue;

                UUID seller = UUID.fromString(a.seller());
                if (a.bidder() == null) {
                    Mailbox.add(tx, seller, Inv.decodeOr(a.itemData(), a.material()), a.amount(),
                            "ah-expired", operationId + ":item");
                    int changed = Sql.exec(tx, "UPDATE auctions SET state='EXPIRED' WHERE id=? AND state='ACTIVE'", a.id());
                    if (changed != 1) throw new EcoException("ah-gone");
                    Notify.to(tx, seller, "ah-expired", a.itemName());
                    OperationStore.complete(tx, operationId, "expired");
                } else {
                    UUID winner = UUID.fromString(a.bidder());
                    Ledger.Settlement settlement = Ledger.settleOnceResult(tx, ESCROW, Acct.player(seller),
                            a.currency(), a.currentBid(), commission, "INCOME", seller, "AH_SALE",
                            "#" + a.id() + " " + a.itemName(), operationId + ":sale");
                    Mailbox.add(tx, winner, Inv.decodeOr(a.itemData(), a.material()), a.amount(),
                            "ah:" + a.itemName(), operationId + ":item");
                    int changed = Sql.exec(tx, "UPDATE auctions SET state='SOLD' WHERE id=? AND state='ACTIVE'", a.id());
                    if (changed != 1) throw new EcoException("ah-gone");
                    Notify.to(tx, seller, "ah-sold", a.itemName(), Money.fmt(a.currency(), settlement.net()), a.bidderName());
                    Notify.to(tx, winner, "ah-won", a.itemName(), Money.fmt(a.currency(), a.currentBid()));
                    OperationStore.complete(tx, operationId, "sold");
                }
            }
            return null;
            }
        });
    }
}
