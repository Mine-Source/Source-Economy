package com.economycore.core;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Read-only financial and referential-integrity reconciliation.
 * It records discrepancies and alerts staff, but never moves money or deletes rows.
 */
public final class IntegrityAuditor {
    private static final AtomicBoolean RUNNING = new AtomicBoolean();

    private IntegrityAuditor() {}

    private record EscrowKey(String account, String currency) {}
    private record EscrowReservation(String rowId, String currency, String price, int amount, int filled) {}
    private record EscrowBalance(String account, String currency, String amount) {}
    private record EscrowFinding(String expected, String actual, int active) {}
    private record IntegrityFinding(String detail, long resolvedAt) {}

    /** Run one minute after startup, then hourly; the queries are bounded to active reservations. */
    public static void start(EconomyCore plugin) {
        plugin.track(Tasks.timer(1_200L, 72_000L, () -> audit(plugin)));
    }

    private static void audit(EconomyCore plugin) {
        if (!plugin.isEnabled() || !RUNNING.compareAndSet(false, true)) return;
        plugin.db().tx(tx -> {
            long now = System.currentTimeMillis();
            auditEscrow(tx, now);
            auditOrphans(tx, now);
            return null;
        }).whenComplete((ignored, error) -> {
            RUNNING.set(false);
            if (error != null && plugin.isEnabled()) {
                plugin.getLogger().log(java.util.logging.Level.WARNING,
                        "Economic integrity audit could not complete; no balances or rows were modified.", error);
            }
        });
    }

    private static void auditEscrow(Tx tx, long now) throws SQLException {
        Map<EscrowKey, BigDecimal> expected = new HashMap<>();
        collectReservations(tx, expected, "AH",
                "SELECT id,currency,current_bid,1,0 FROM auctions "
                        + "WHERE state='ACTIVE' AND bidder IS NOT NULL AND current_bid IS NOT NULL");
        collectReservations(tx, expected, "BAZAAR",
                "SELECT o.id,p.currency,o.price,o.amount,o.filled FROM bazaar_orders o "
                        + "JOIN bazaar_products p ON p.id=o.product WHERE o.state='OPEN' AND o.side='BUY'");
        collectReservations(tx, expected, "STOCKS",
                "SELECT o.id,c.currency,o.price,o.amount,o.filled FROM stock_orders o "
                        + "JOIN companies c ON c.id=o.product WHERE o.state='OPEN' AND o.side='BUY'");

        Map<EscrowKey, BigDecimal> actual = new HashMap<>();
        List<EscrowBalance> rows = Sql.list(tx,
                "SELECT owner_id,currency,amount FROM balances WHERE owner_type='ESCROW'",
                rs -> new EscrowBalance(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (EscrowBalance row : rows) {
            try {
                actual.put(new EscrowKey(row.account(), row.currency()), new BigDecimal(row.amount()));
            } catch (RuntimeException invalidAmount) {
                reportFinding(tx, "escrow-invalid-balance:" + row.account() + ":" + row.currency(),
                        "escrow-balance", "ESCROW account " + row.account() + " has an unreadable balance for " + row.currency(), now);
            }
        }

        Set<EscrowKey> keys = new HashSet<>(expected.keySet());
        keys.addAll(actual.keySet());
        for (EscrowKey key : keys) {
            BigDecimal reserved = expected.getOrDefault(key, BigDecimal.ZERO);
            BigDecimal balance = actual.getOrDefault(key, BigDecimal.ZERO);
            if (reserved.compareTo(balance) == 0) {
                Sql.exec(tx, "UPDATE escrow_audit_findings SET active=0,last_seen=? WHERE account=? AND currency=? AND active=1",
                        now, key.account(), key.currency());
                continue;
            }

            EscrowFinding prior = Sql.one(tx,
                    "SELECT expected,actual,active FROM escrow_audit_findings WHERE account=? AND currency=?",
                    rs -> new EscrowFinding(rs.getString(1), rs.getString(2), rs.getInt(3)),
                    key.account(), key.currency());
            boolean notify = prior == null || prior.active() == 0
                    || new BigDecimal(prior.expected()).compareTo(reserved) != 0
                    || new BigDecimal(prior.actual()).compareTo(balance) != 0;
            Sql.exec(tx, "INSERT INTO escrow_audit_findings(account,currency,expected,actual,delta,first_seen,last_seen,active) "
                            + "VALUES(?,?,?,?,?,?,?,1) ON CONFLICT(account,currency) DO UPDATE SET "
                            + "expected=excluded.expected,actual=excluded.actual,delta=excluded.delta,last_seen=excluded.last_seen,active=1",
                    key.account(), key.currency(), reserved.toPlainString(), balance.toPlainString(),
                    balance.subtract(reserved).toPlainString(), now, now);
            if (notify) {
                Alerts.raise(tx, "WARN", "escrow-balance-mismatch",
                        key.account() + " / " + key.currency() + ": reserved=" + reserved.toPlainString()
                                + ", ledger=" + balance.toPlainString()
                                + ". No automatic correction was made; manual reconciliation is required.");
            }
        }
    }

    private static void collectReservations(Tx tx, Map<EscrowKey, BigDecimal> expected,
                                            String account, String query) throws SQLException {
        List<EscrowReservation> rows = Sql.list(tx, query,
                rs -> new EscrowReservation(rs.getString(1), rs.getString(2), rs.getString(3), rs.getInt(4), rs.getInt(5)));
        for (EscrowReservation row : rows) {
            int remaining = row.amount() - row.filled();
            try {
                if (row.currency() == null || row.currency().isBlank() || row.price() == null
                        || row.amount() < 0 || row.filled() < 0 || row.filled() > row.amount() || remaining < 0) {
                    throw new IllegalArgumentException("invalid reservation fields");
                }
                BigDecimal price = new BigDecimal(row.price());
                if (price.signum() < 0) throw new IllegalArgumentException("negative reservation price");
                BigDecimal value = price.multiply(BigDecimal.valueOf(remaining));
                expected.merge(new EscrowKey(account, row.currency()), value, BigDecimal::add);
                resolveFinding(tx, "escrow-invalid-reservation:" + account + ":" + row.rowId());
            } catch (RuntimeException invalid) {
                reportFinding(tx, "escrow-invalid-reservation:" + account + ":" + row.rowId(),
                        "escrow-reservation", "Invalid " + account + " reservation row " + row.rowId()
                                + "; it was excluded from expected escrow totals and retained for manual review.", System.currentTimeMillis());
            }
        }
    }

    private static void auditOrphans(Tx tx, long now) throws SQLException {
        auditRelation(tx, "bazaar_orders_product", "Open Bazaar orders without a product",
                "SELECT COUNT(*) FROM bazaar_orders o LEFT JOIN bazaar_products p ON p.id=o.product "
                        + "WHERE p.id IS NULL AND o.state='OPEN'",
                "SELECT CAST(o.id AS TEXT) FROM bazaar_orders o LEFT JOIN bazaar_products p ON p.id=o.product "
                        + "WHERE p.id IS NULL AND o.state='OPEN' ORDER BY o.id LIMIT 8", now);
        auditRelation(tx, "stock_orders_company", "Open stock orders without a company",
                "SELECT COUNT(*) FROM stock_orders o LEFT JOIN companies c ON c.id=o.product "
                        + "WHERE c.id IS NULL AND o.state='OPEN'",
                "SELECT CAST(o.id AS TEXT) FROM stock_orders o LEFT JOIN companies c ON c.id=o.product "
                        + "WHERE c.id IS NULL AND o.state='OPEN' ORDER BY o.id LIMIT 8", now);
        auditRelation(tx, "auction_bids_auction", "Auction bids without an auction",
                "SELECT COUNT(*) FROM auction_bids b LEFT JOIN auctions a ON a.id=b.auction_id WHERE a.id IS NULL",
                "SELECT CAST(b.id AS TEXT) FROM auction_bids b LEFT JOIN auctions a ON a.id=b.auction_id "
                        + "WHERE a.id IS NULL ORDER BY b.id LIMIT 8", now);
        auditRelation(tx, "auction_favorites_auction", "Auction favorites without an auction",
                "SELECT COUNT(*) FROM auction_favorites f LEFT JOIN auctions a ON a.id=f.auction_id WHERE a.id IS NULL",
                "SELECT CAST(f.auction_id AS TEXT) FROM auction_favorites f LEFT JOIN auctions a ON a.id=f.auction_id "
                        + "WHERE a.id IS NULL ORDER BY f.auction_id LIMIT 8", now);
        auditRelation(tx, "pshop_items_shop", "Personal-shop inventory without a shop",
                "SELECT COUNT(*) FROM pshop_items i LEFT JOIN pshops s ON s.id=i.shop_id WHERE s.id IS NULL",
                "SELECT CAST(i.id AS TEXT) FROM pshop_items i LEFT JOIN pshops s ON s.id=i.shop_id "
                        + "WHERE s.id IS NULL ORDER BY i.id LIMIT 8", now);
        auditRelation(tx, "pshop_managers_shop", "Personal-shop managers without a shop",
                "SELECT COUNT(*) FROM pshop_managers m LEFT JOIN pshops s ON s.id=m.shop_id WHERE s.id IS NULL",
                "SELECT CAST(m.shop_id AS TEXT) FROM pshop_managers m LEFT JOIN pshops s ON s.id=m.shop_id "
                        + "WHERE s.id IS NULL ORDER BY m.shop_id LIMIT 8", now);
        auditRelation(tx, "market_limits_product", "Market limits without a product",
                "SELECT COUNT(*) FROM market_limits l LEFT JOIN market_products p ON p.id=l.product_id WHERE p.id IS NULL",
                "SELECT CAST(l.product_id AS TEXT) FROM market_limits l LEFT JOIN market_products p ON p.id=l.product_id "
                        + "WHERE p.id IS NULL ORDER BY l.product_id LIMIT 8", now);
        auditRelation(tx, "market_products_market", "Market products without a market",
                "SELECT COUNT(*) FROM market_products p LEFT JOIN markets m ON m.id=p.market WHERE m.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM market_products p LEFT JOIN markets m ON m.id=p.market "
                        + "WHERE m.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "market_categories_market", "Market categories without a market",
                "SELECT COUNT(*) FROM market_categories c LEFT JOIN markets m ON m.id=c.market WHERE m.id IS NULL",
                "SELECT c.market || '/' || c.id FROM market_categories c LEFT JOIN markets m ON m.id=c.market "
                        + "WHERE m.id IS NULL ORDER BY c.market,c.id LIMIT 8", now);
        auditRelation(tx, "trader_uses_offer", "Trader usage records without an offer",
                "SELECT COUNT(*) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id WHERE o.id IS NULL",
                "SELECT CAST(u.offer_id AS TEXT) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id "
                        + "WHERE o.id IS NULL ORDER BY u.offer_id LIMIT 8", now);
    }

    private static void auditRelation(Tx tx, String key, String relationship, String countQuery,
                                      String sampleQuery, long now) throws SQLException {
        long count = Sql.count(tx, countQuery);
        String findingKey = "orphan:" + key;
        if (count == 0) {
            resolveFinding(tx, findingKey);
            return;
        }
        List<String> samples = Sql.list(tx, sampleQuery, rs -> rs.getString(1));
        String detail = relationship + ": " + count + " row(s); sample IDs=" + String.join(",", samples)
                + ". Rows were retained; no automatic deletion or reassignment was performed.";
        reportFinding(tx, findingKey, relationship, detail, now);
    }

    private static void reportFinding(Tx tx, String key, String relationship, String detail, long now) throws SQLException {
        IntegrityFinding prior = Sql.one(tx,
                "SELECT detail,COALESCE(resolved_at,0) FROM economy_integrity_findings WHERE finding_key=?",
                rs -> new IntegrityFinding(rs.getString(1), rs.getLong(2)), key);
        boolean notify = prior == null || prior.resolvedAt() > 0 || !detail.equals(prior.detail());
        Sql.exec(tx, "INSERT INTO economy_integrity_findings(finding_key,relationship,detail,first_seen,last_seen,resolved_at) "
                        + "VALUES(?,?,?,?,?,NULL) ON CONFLICT(finding_key) DO UPDATE SET "
                        + "relationship=excluded.relationship,detail=excluded.detail,last_seen=excluded.last_seen,resolved_at=NULL",
                key, relationship, detail, now, now);
        if (notify) Alerts.raise(tx, "WARN", "data-integrity", detail);
    }

    private static void resolveFinding(Tx tx, String key) throws SQLException {
        Sql.exec(tx, "UPDATE economy_integrity_findings SET resolved_at=? WHERE finding_key=? AND resolved_at IS NULL",
                System.currentTimeMillis(), key);
    }
}
