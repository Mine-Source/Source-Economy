package com.minesource.economy.core;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.CompletableFuture;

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
    private record ShareSupply(String company, long total, long ipoRemaining, long holdings, long openSellOrders) {}
    private record CompanyAccount(String company, String currency, String balance) {}
    private record BalanceRow(String ownerType, String ownerId, String currency, String amount) {}
    private record ProductInventory(long productId, String company, String kind, int stock, String stockCost, boolean costKnown) {}
    private record InventoryMovement(String kind, int quantity, String totalCost) {}

    @FunctionalInterface
    private interface AuditBatch {
        void run(Tx tx, long now) throws SQLException;
    }

    private static CompletableFuture<Void> auditBatch(SourceEconomyPlugin plugin, String job, AuditBatch batch) {
        return plugin.db().txMaintenance(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, plugin, job);
            if (guard == null) return null;
            try (guard) {
                batch.run(tx, Sql.now(tx));
                return null;
            }
        });
    }

    /** Returns a dialect-specific predicate that detects values outside a fixed character set. */
    private static String invalidPattern(Tx tx, String expression, String regex, String sqliteGlob) {
        return switch (tx.dialect()) {
            case SQLITE -> expression + " GLOB '" + sqliteGlob + "'";
            case MYSQL, MARIADB -> "BINARY " + expression + " NOT REGEXP '" + regex + "'";
            case POSTGRESQL -> expression + " !~ '" + regex + "'";
        };
    }

    /** Validates positive canonical decimal text without lossy REAL conversion. */
    private static String invalidPositiveDecimal(Tx tx, String expression) {
        String dotCount = "LENGTH(" + expression + ")-LENGTH(REPLACE(" + expression + ",'.',''))>1";
        return switch (tx.dialect()) {
            case SQLITE -> "(" + expression + " NOT GLOB '[0-9]*' OR "
                    + expression + " GLOB '*[^0-9.]*' OR " + dotCount + " OR "
                    + "SUBSTR(" + expression + ",-1,1)='.' OR CAST(" + expression + " AS NUMERIC)<=0)";
            case MYSQL, MARIADB -> "(BINARY " + expression + " NOT REGEXP '^[0-9]+([.][0-9]+){0,1}' OR "
                    + "BINARY " + expression + " REGEXP '[^0-9.]' OR " + dotCount + " OR "
                    + "RIGHT(" + expression + ",1)='.' OR CAST(" + expression + " AS DECIMAL(65,30))<=0)";
            case POSTGRESQL -> "CASE WHEN " + expression + " ~ '^[0-9]+([.][0-9]+){0,1}' "
                    + "AND " + expression + " !~ '[^0-9.]' AND NOT (" + dotCount + ") "
                    + "AND RIGHT(" + expression + ",1)<>'.' "
                    + "THEN CAST(" + expression + " AS NUMERIC)<=0 ELSE TRUE END";
        };
    }
    /** Run one minute after startup, then hourly; the queries are bounded to active reservations. */
    public static void start(SourceEconomyPlugin plugin) {
        plugin.track(Tasks.timer(1_200L, 72_000L, () -> audit(plugin)));
    }

    private static void audit(SourceEconomyPlugin plugin) {
        if (!plugin.isEnabled() || !RUNNING.compareAndSet(false, true)) return;
        // Each reconciliation family is a separate low-priority, cluster-fenced transaction.
        // Economic writes can run between audit batches instead of waiting behind one long scan.
        CompletableFuture<Void> work = CompletableFuture.completedFuture(null)
                .thenCompose(ignored -> auditBatch(plugin, "integrity:escrow", IntegrityAuditor::auditEscrow))
                .thenCompose(ignored -> auditBatch(plugin, "integrity:balances", IntegrityAuditor::auditBalances))
                .thenCompose(ignored -> auditBatch(plugin, "integrity:company-ledger", IntegrityAuditor::auditCompanyLedger))
                .thenCompose(ignored -> auditBatch(plugin, "integrity:company-inventory", IntegrityAuditor::auditCompanyInventory))
                .thenCompose(ignored -> auditBatch(plugin, "integrity:orphans-core", IntegrityAuditor::auditOrphansCore))
                .thenCompose(ignored -> auditBatch(plugin, "integrity:company-market", IntegrityAuditor::auditCompanyMarketRelations))
                .thenCompose(ignored -> auditBatch(plugin, "integrity:mailbox-operations", IntegrityAuditor::auditMailboxAndOperations));
        work.whenComplete((ignored, error) -> {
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
                resolveFinding(tx, "escrow-invalid-balance:" + row.account() + ":" + row.currency());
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
            Sql.execUpsert(tx, "INSERT INTO escrow_audit_findings(account,currency,expected,actual,delta,first_seen,last_seen,active) "
                            + "VALUES(?,?,?,?,?,?,?,1)", "account,currency",
                    new String[]{"expected","actual","delta","last_seen","active"},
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
                                + "; it was excluded from expected escrow totals and retained for manual review.", Sql.now(tx));
            }
        }
    }

    /** Detects malformed or negative non-system balances without changing any account. */
    private static void auditBalances(Tx tx, long now) throws SQLException {
        Set<String> validTypes = Set.of("PLAYER", "BANK", "COMPANY", "TREASURY", "ESCROW", "SYSTEM");
        for (BalanceRow row : Sql.list(tx,
                "SELECT owner_type,owner_id,currency,amount FROM balances ORDER BY owner_type,owner_id,currency",
                rs -> new BalanceRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))) {
            String key = "balance-invalid:" + row.ownerType() + ":" + row.ownerId() + ":" + row.currency();
            String problem = null;
            if (row.ownerType() == null || !validTypes.contains(row.ownerType())) {
                problem = "unknown owner type";
            } else if (row.ownerId() == null || row.ownerId().isBlank()
                    || row.currency() == null || row.currency().isBlank()) {
                problem = "missing account or currency identifier";
            } else if (!SourceEconomyPlugin.get().currencies().exists(row.currency())) {
                problem = "unknown currency identifier";
            } else {
                try {
                    if ("PLAYER".equals(row.ownerType())
                            && !java.util.UUID.fromString(row.ownerId()).toString().equals(row.ownerId())) {
                        problem = "non-canonical player UUID";
                    }
                } catch (RuntimeException invalidOwner) {
                    problem = "invalid player UUID";
                }
                try {
                    BigDecimal amount = new BigDecimal(row.amount());
                    if (problem == null && !"SYSTEM".equals(row.ownerType()) && amount.signum() < 0) {
                        problem = "negative non-system balance";
                    }
                } catch (RuntimeException invalidAmount) {
                    problem = "unreadable decimal amount";
                }
            }
            if (problem == null) resolveFinding(tx, key);
            else reportFinding(tx, key, "balance-integrity",
                    "Balance " + row.ownerType() + ":" + row.ownerId() + " / " + row.currency()
                            + " has " + problem + "; no automatic correction was made.", now);
        }
    }

    /**
     * Compares the exact decimal company ledger total with the authoritative balance.
     * This is read-only: historical mismatches are reported, never silently repaired.
     */
    private static void auditCompanyLedger(Tx tx, long now) throws SQLException {
        List<CompanyAccount> companies = Sql.list(tx,
                "SELECT c.id,c.currency,COALESCE(b.amount,'0') FROM companies c "
                        + "LEFT JOIN balances b ON b.owner_type='COMPANY' AND b.owner_id=c.id AND b.currency=c.currency "
                        + "ORDER BY c.id",
                rs -> new CompanyAccount(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (CompanyAccount company : companies) {
            BigDecimal ledgerTotal = BigDecimal.ZERO;
            boolean valid = true;
            for (String amount : Sql.list(tx, "SELECT amount FROM company_ledger WHERE company=? ORDER BY id",
                    rs -> rs.getString(1), company.company())) {
                try {
                    ledgerTotal = ledgerTotal.add(new BigDecimal(amount));
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            String key = "company-ledger-balance:" + company.company();
            if (!valid) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable company-ledger amount; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal actual = new BigDecimal(company.balance());
                if (ledgerTotal.compareTo(actual) == 0) {
                    resolveFinding(tx, key);
                } else {
                    reportFinding(tx, key, "company-ledger-balance",
                            "Company " + company.company() + " ledger total=" + ledgerTotal.toPlainString()
                                    + ", account balance=" + actual.toPlainString()
                                    + ". No money or ledger rows were modified.", now);
                }
            } catch (RuntimeException invalidBalance) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable account balance; no automatic repair was attempted.", now);
            }
        }
    }

    /** Reconciles each product's remaining cost basis against its immutable movement journal. */
    private static void auditCompanyInventory(Tx tx, long now) throws SQLException {
        List<ProductInventory> products = Sql.list(tx,
                "SELECT id,company,kind,stock,stock_cost,stock_cost_known FROM company_products ORDER BY id",
                rs -> new ProductInventory(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5), rs.getInt(6) == 1));
        for (ProductInventory product : products) {
            String key = "company-inventory-cost:" + product.productId();
            BigDecimal journalTotal = BigDecimal.ZERO;
            long journalStock = 0;
            boolean valid = true;
            for (InventoryMovement movement : Sql.list(tx,
                    "SELECT kind,quantity,total_cost FROM company_inventory_ledger WHERE product_id=? ORDER BY id",
                    rs -> new InventoryMovement(rs.getString(1), rs.getInt(2), rs.getString(3)),
                    product.productId())) {
                try {
                    BigDecimal movementCost = new BigDecimal(movement.totalCost());
                    if (("PURCHASE".equals(movement.kind()) || "CONTRIBUTION".equals(movement.kind())
                            || "PRODUCTION".equals(movement.kind())) && movementCost.signum() < 0
                            || ("COGS".equals(movement.kind()) || "TRANSFER_OUT".equals(movement.kind()))
                            && movementCost.signum() > 0) {
                        throw new IllegalArgumentException("inventory movement has an invalid cost sign");
                    }
                    journalTotal = journalTotal.add(movementCost);
                    journalStock += switch (movement.kind()) {
                        case "PURCHASE", "CONTRIBUTION", "PRODUCTION" -> movement.quantity();
                        case "COGS", "TRANSFER_OUT" -> -((long) movement.quantity());
                        default -> throw new IllegalArgumentException("unknown inventory movement");
                    };
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable inventory movement; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal stored = new BigDecimal(product.stockCost());
                boolean costMismatch = product.costKnown()
                        ? stored.signum() < 0 || journalTotal.compareTo(stored) != 0
                        : stored.signum() != 0 || journalTotal.signum() != 0;
                boolean stockMismatch = "PRODUCT".equals(product.kind())
                        && (product.stock() < 0 || journalStock != product.stock());
                if (costMismatch || stockMismatch) {
                    reportFinding(tx, key, "company-inventory-cost",
                            "Product " + product.productId() + " in company " + product.company()
                                    + " stored stock/cost=" + product.stock() + "/"
                                    + (product.costKnown() ? stored.toPlainString() : "UNKNOWN")
                                    + ", movement journal stock/cost=" + journalStock + "/" + journalTotal.toPlainString()
                                    + ". No stock or cost basis was modified.", now);
                } else {
                    resolveFinding(tx, key);
                }
            } catch (RuntimeException invalidCost) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable stored inventory cost; no automatic repair was attempted.", now);
            }
        }
    }

    private static void auditOrphansCore(Tx tx, long now) throws SQLException {
        auditRelation(tx, "auction_active_bid_state", "Active auctions with an inconsistent bidder/price pair",
                "SELECT COUNT(*) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + ")))",
                "SELECT CAST(id AS TEXT) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + "))) "
                        + "ORDER BY id LIMIT 8", now);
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
                "SELECT CONCAT(c.market,'/',c.id) FROM market_categories c LEFT JOIN markets m ON m.id=c.market "
                        + "WHERE m.id IS NULL ORDER BY c.market,c.id LIMIT 8", now);
        auditRelation(tx, "trader_uses_offer", "Trader usage records without an offer",
                "SELECT COUNT(*) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id WHERE o.id IS NULL",
                "SELECT CAST(u.offer_id AS TEXT) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id "
                        + "WHERE o.id IS NULL ORDER BY u.offer_id LIMIT 8", now);
        auditRelation(tx, "balances_company_account", "Company balances without a company",
                "SELECT COUNT(*) FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_bank_account", "Bank balances without a bank account",
                "SELECT COUNT(*) FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_unknown_escrow", "Balances assigned to an unknown escrow account",
                "SELECT COUNT(*) FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS')",
                "SELECT owner_id FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS') "
                        + "ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_treasury_owner", "Balances with an invalid Treasury account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main'",
                "SELECT owner_id FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_system_owner", "Balances with an invalid system account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server'",
                "SELECT owner_id FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "bank_members_account", "Bank members without an account",
                "SELECT COUNT(*) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account WHERE a.id IS NULL",
                "SELECT CONCAT(m.account,'/',m.uuid) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account "
                        + "WHERE a.id IS NULL ORDER BY m.account,m.uuid LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_account", "Bank interest runs without an account",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account WHERE a.id IS NULL",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account "
                        + "WHERE a.id IS NULL ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_invalid", "Invalid bank interest payout receipts",
                "SELECT COUNT(*) FROM bank_interest_runs WHERE period_key<0 OR " + invalidPositiveDecimal(tx, "amount") + " "
                        + "OR operation_id IS NULL OR trim(operation_id)=''",
                "SELECT CONCAT(account,'/',period_key) FROM bank_interest_runs WHERE period_key<0 "
                        + "OR " + invalidPositiveDecimal(tx, "amount") + " OR operation_id IS NULL OR trim(operation_id)='' "
                        + "ORDER BY account,period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_invalid", "Invalid durable company service deliveries",
                "SELECT COUNT(*) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 OR next_attempt<0 "
                        + "OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED')",
                "SELECT CAST(id AS TEXT) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 "
                        + "OR next_attempt<0 OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED') "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_operation", "Company service deliveries without an operation receipt",
                "SELECT COUNT(*) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL ORDER BY d.id LIMIT 8", now);
    }

    private static void auditCompanyMarketRelations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "trader_bindings_trader", "NPC bindings without a trader",
                "SELECT COUNT(*) FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader WHERE t.id IS NULL",
                "SELECT b.npc_key FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader "
                        + "WHERE t.id IS NULL ORDER BY b.npc_key LIMIT 8", now);
        auditRelation(tx, "trader_offers_trader", "Trader offers without a trader",
                "SELECT COUNT(*) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader WHERE t.id IS NULL",
                "SELECT CAST(o.id AS TEXT) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader "
                        + "WHERE t.id IS NULL ORDER BY o.id LIMIT 8", now);
        auditRelation(tx, "company_members_company", "Company members without a company",
                "SELECT COUNT(*) FROM company_members m LEFT JOIN companies c ON c.id=m.company WHERE c.id IS NULL",
                "SELECT CONCAT(m.company,'/',m.uuid) FROM company_members m LEFT JOIN companies c ON c.id=m.company "
                        + "WHERE c.id IS NULL ORDER BY m.company,m.uuid LIMIT 8", now);
        auditRelation(tx, "company_products_company", "Company products without a company",
                "SELECT COUNT(*) FROM company_products p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM company_products p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "company_products_negative_stock", "Company products with negative stock",
                "SELECT COUNT(*) FROM company_products WHERE kind='PRODUCT' AND stock<0",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE kind='PRODUCT' AND stock<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_products_stock_cost_known_invalid", "Company products with an invalid stock-cost certainty flag",
                "SELECT COUNT(*) FROM company_products WHERE stock_cost_known NOT IN (0,1)",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE stock_cost_known NOT IN (0,1) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_product", "Inventory movements without a product",
                "SELECT COUNT(*) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id WHERE p.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id "
                        + "WHERE p.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_negative_quantity", "Inventory movements with negative quantities",
                "SELECT COUNT(*) FROM company_inventory_ledger WHERE quantity<0",
                "SELECT CAST(id AS TEXT) FROM company_inventory_ledger WHERE quantity<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_ledger_company", "Company ledger rows without a company",
                "SELECT COUNT(*) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company WHERE c.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company "
                        + "WHERE c.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "holdings_company", "Share holdings without a company",
                "SELECT COUNT(*) FROM holdings h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT CONCAT(h.owner,'/',h.company) FROM holdings h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company,h.owner LIMIT 8", now);
        auditRelation(tx, "stock_trades_company", "Stock trades without a company",
                "SELECT COUNT(*) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company WHERE c.id IS NULL",
                "SELECT CAST(t.id AS TEXT) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company "
                        + "WHERE c.id IS NULL ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "stock_history_company", "Stock history without a company",
                "SELECT COUNT(*) FROM stock_history h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT h.company FROM stock_history h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company LIMIT 8", now);
        auditRelation(tx, "dividends_company", "Dividend records without a company",
                "SELECT COUNT(*) FROM dividends d LEFT JOIN companies c ON c.id=d.company WHERE c.id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM dividends d LEFT JOIN companies c ON c.id=d.company "
                        + "WHERE c.id IS NULL ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "payroll_log_company", "Payroll records without a company",
                "SELECT COUNT(*) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "reward_cooldowns_reward", "Reward cooldowns without a reward",
                "SELECT COUNT(*) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id WHERE r.id IS NULL",
                "SELECT CAST(c.reward_id AS TEXT) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id "
                        + "WHERE r.id IS NULL ORDER BY c.reward_id LIMIT 8", now);
        auditRelation(tx, "treasury_votes_project", "Treasury votes without a project",
                "SELECT COUNT(*) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id WHERE p.id IS NULL",
                "SELECT CAST(v.project_id AS TEXT) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id "
                        + "WHERE p.id IS NULL ORDER BY v.project_id LIMIT 8", now);
        auditRelation(tx, "subsidies_budget", "Subsidies with missing budget references",
                "SELECT COUNT(*) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL",
                "SELECT CAST(s.id AS TEXT) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL ORDER BY s.id LIMIT 8", now);
    }

    private static void auditMailboxAndOperations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "mailbox_quarantine_pending_state", "Mailbox quarantine receipts inconsistent with retained payload state",
                "SELECT COUNT(*) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED')",
                "SELECT CAST(q.id AS TEXT) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED') "
                        + "ORDER BY q.id LIMIT 8", now);
        auditRelation(tx, "pending_items_quarantine_receipt", "Quarantined mailbox rows without an open or replacement receipt",
                "SELECT COUNT(*) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED'))",
                "SELECT CAST(p.id AS TEXT) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED')) "
                        + "ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "mailbox_quarantine_open", "Mailbox payloads awaiting manual recovery",
                "SELECT COUNT(*) FROM mailbox_quarantine WHERE status='OPEN'",
                "SELECT CAST(id AS TEXT) FROM mailbox_quarantine WHERE status='OPEN' ORDER BY detected_at LIMIT 8", now);
        auditRelation(tx, "economic_operations_pending", "Economic operation receipts left pending",
                "SELECT COUNT(*) FROM economic_operations WHERE state='PENDING'",
                "SELECT operation_id FROM economic_operations WHERE state='PENDING' ORDER BY created LIMIT 8", now);
        auditRelation(tx, "economic_operations_invalid", "Economic operation receipts with invalid identity or state",
                "SELECT COUNT(*) FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0)",
                "SELECT operation_id FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0) ORDER BY created LIMIT 8", now);
        auditRelation(tx, "transactions_operation_receipt", "Ledger transactions without a committed operation receipt",
                "SELECT COUNT(*) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED')",
                "SELECT CAST(t.id AS TEXT) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED') "
                        + "ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "bank_interest_operation_receipt", "Bank interest payouts without a committed operation receipt",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED'",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r "
                        + "LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED' "
                        + "ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_uncommitted_operation", "Company service deliveries linked to incomplete operations",
                "SELECT COUNT(*) FROM company_service_deliveries d JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED'",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d "
                        + "JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED' ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "pending_items_invalid_claim", "Mailbox rows with invalid delivery claim state",
                "SELECT COUNT(*) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0))",
                "SELECT CAST(id AS TEXT) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0)) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "item_operations_invalid", "Item operation receipts with invalid inventory markers",
                "SELECT COUNT(*) FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED')",
                "SELECT operation_id FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED') "
                        + "ORDER BY created LIMIT 8", now);
        auditShareSupply(tx, now);
        resolveFinding(tx, "orphan:stock_sell_reservations_invalid");
        auditRelation(tx, "stock_open_orders_invalid", "Open stock orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "bazaar_open_orders_invalid", "Open Bazaar orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "stock_negative_holdings", "Negative share holdings",
                "SELECT COUNT(*) FROM holdings WHERE shares<0",
                "SELECT CONCAT(owner,'/',company) FROM holdings WHERE shares<0 ORDER BY company,owner LIMIT 8", now);
        auditRelation(tx, "stock_negative_company_supply", "Companies with negative issued or IPO share counts",
                "SELECT COUNT(*) FROM companies WHERE total_shares<0 OR ipo_remaining<0",
                "SELECT id FROM companies WHERE total_shares<0 OR ipo_remaining<0 ORDER BY id LIMIT 8", now);
    }

    /**
     * Share supply must be represented by player holdings, shares committed to
     * open SELL orders, and unsold IPO inventory. The audit is read-only.
     */
    private static void auditShareSupply(Tx tx, long now) throws SQLException {
        List<ShareSupply> rows = Sql.list(tx,
                "SELECT c.id,c.total_shares,c.ipo_remaining,"
                        + "COALESCE((SELECT SUM(h.shares) FROM holdings h WHERE h.company=c.id),0),"
                        + "COALESCE((SELECT SUM(o.amount-o.filled) FROM stock_orders o "
                        + "WHERE o.product=c.id AND o.state='OPEN' AND o.side='SELL' "
                        + "AND o.amount>0 AND o.filled>=0 AND o.amount>o.filled),0) "
                        + "FROM companies c ORDER BY c.id",
                rs -> new ShareSupply(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)));
        for (ShareSupply row : rows) {
            String key = "stock-share-supply:" + row.company();
            long represented = row.ipoRemaining() + row.holdings() + row.openSellOrders();
            if (row.total() == represented && row.total() >= 0 && row.ipoRemaining() >= 0
                    && row.holdings() >= 0 && row.openSellOrders() >= 0) {
                resolveFinding(tx, key);
                continue;
            }
            String detail = "Company " + row.company() + ": issued=" + row.total()
                    + ", holdings=" + row.holdings() + ", open SELL reservations=" + row.openSellOrders()
                    + ", unsold IPO=" + row.ipoRemaining() + ", represented=" + represented
                    + ". No shares were created, deleted, or reassigned.";
            reportFinding(tx, key, "stock-share-supply", detail, now);
        }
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
        Sql.execUpsert(tx, "INSERT INTO economy_integrity_findings(finding_key,relationship,detail,first_seen,last_seen,resolved_at) "
                        + "VALUES(?,?,?,?,?,NULL)", "finding_key",
                new String[]{"relationship","detail","last_seen","resolved_at"},
                key, relationship, detail, now, now);
        if (notify) Alerts.raise(tx, "WARN", "data-integrity", detail);
    }

    private static void resolveFinding(Tx tx, String key) throws SQLException {
        Sql.exec(tx, "UPDATE economy_integrity_findings SET resolved_at=? WHERE finding_key=? AND resolved_at IS NULL",
                System.currentTimeMillis(), key);
    }
}
 OR "
                    + "CAST(" + expression + " AS DECIMAL(65,30))<=0)";
            case POSTGRESQL -> "(" + expression + " !~ '^[0-9]+([.][0-9]+)?
    /** Run one minute after startup, then hourly; the queries are bounded to active reservations. */
    public static void start(SourceEconomyPlugin plugin) {
        plugin.track(Tasks.timer(1_200L, 72_000L, () -> audit(plugin)));
    }

    private static void audit(SourceEconomyPlugin plugin) {
        if (!plugin.isEnabled() || !RUNNING.compareAndSet(false, true)) return;
        long now = System.currentTimeMillis();
        // Each reconciliation family is a separate low-priority transaction. Economic
        // writes can run between audit batches instead of waiting behind one long scan.
        CompletableFuture<Void> work = CompletableFuture.completedFuture(null)
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditEscrow(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditBalances(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyLedger(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyInventory(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditOrphansCore(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyMarketRelations(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditMailboxAndOperations(tx, now); return null; }));
        work.whenComplete((ignored, error) -> {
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
                resolveFinding(tx, "escrow-invalid-balance:" + row.account() + ":" + row.currency());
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
            Sql.execUpsert(tx, "INSERT INTO escrow_audit_findings(account,currency,expected,actual,delta,first_seen,last_seen,active) "
                            + "VALUES(?,?,?,?,?,?,?,1)", "account,currency",
                    new String[]{"expected","actual","delta","last_seen","active"},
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

    /** Detects malformed or negative non-system balances without changing any account. */
    private static void auditBalances(Tx tx, long now) throws SQLException {
        Set<String> validTypes = Set.of("PLAYER", "BANK", "COMPANY", "TREASURY", "ESCROW", "SYSTEM");
        for (BalanceRow row : Sql.list(tx,
                "SELECT owner_type,owner_id,currency,amount FROM balances ORDER BY owner_type,owner_id,currency",
                rs -> new BalanceRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))) {
            String key = "balance-invalid:" + row.ownerType() + ":" + row.ownerId() + ":" + row.currency();
            String problem = null;
            if (row.ownerType() == null || !validTypes.contains(row.ownerType())) {
                problem = "unknown owner type";
            } else if (row.ownerId() == null || row.ownerId().isBlank()
                    || row.currency() == null || row.currency().isBlank()) {
                problem = "missing account or currency identifier";
            } else if (!SourceEconomyPlugin.get().currencies().exists(row.currency())) {
                problem = "unknown currency identifier";
            } else {
                try {
                    if ("PLAYER".equals(row.ownerType())
                            && !java.util.UUID.fromString(row.ownerId()).toString().equals(row.ownerId())) {
                        problem = "non-canonical player UUID";
                    }
                } catch (RuntimeException invalidOwner) {
                    problem = "invalid player UUID";
                }
                try {
                    BigDecimal amount = new BigDecimal(row.amount());
                    if (problem == null && !"SYSTEM".equals(row.ownerType()) && amount.signum() < 0) {
                        problem = "negative non-system balance";
                    }
                } catch (RuntimeException invalidAmount) {
                    problem = "unreadable decimal amount";
                }
            }
            if (problem == null) resolveFinding(tx, key);
            else reportFinding(tx, key, "balance-integrity",
                    "Balance " + row.ownerType() + ":" + row.ownerId() + " / " + row.currency()
                            + " has " + problem + "; no automatic correction was made.", now);
        }
    }

    /**
     * Compares the exact decimal company ledger total with the authoritative balance.
     * This is read-only: historical mismatches are reported, never silently repaired.
     */
    private static void auditCompanyLedger(Tx tx, long now) throws SQLException {
        List<CompanyAccount> companies = Sql.list(tx,
                "SELECT c.id,c.currency,COALESCE(b.amount,'0') FROM companies c "
                        + "LEFT JOIN balances b ON b.owner_type='COMPANY' AND b.owner_id=c.id AND b.currency=c.currency "
                        + "ORDER BY c.id",
                rs -> new CompanyAccount(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (CompanyAccount company : companies) {
            BigDecimal ledgerTotal = BigDecimal.ZERO;
            boolean valid = true;
            for (String amount : Sql.list(tx, "SELECT amount FROM company_ledger WHERE company=? ORDER BY id",
                    rs -> rs.getString(1), company.company())) {
                try {
                    ledgerTotal = ledgerTotal.add(new BigDecimal(amount));
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            String key = "company-ledger-balance:" + company.company();
            if (!valid) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable company-ledger amount; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal actual = new BigDecimal(company.balance());
                if (ledgerTotal.compareTo(actual) == 0) {
                    resolveFinding(tx, key);
                } else {
                    reportFinding(tx, key, "company-ledger-balance",
                            "Company " + company.company() + " ledger total=" + ledgerTotal.toPlainString()
                                    + ", account balance=" + actual.toPlainString()
                                    + ". No money or ledger rows were modified.", now);
                }
            } catch (RuntimeException invalidBalance) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable account balance; no automatic repair was attempted.", now);
            }
        }
    }

    /** Reconciles each product's remaining cost basis against its immutable movement journal. */
    private static void auditCompanyInventory(Tx tx, long now) throws SQLException {
        List<ProductInventory> products = Sql.list(tx,
                "SELECT id,company,kind,stock,stock_cost,stock_cost_known FROM company_products ORDER BY id",
                rs -> new ProductInventory(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5), rs.getInt(6) == 1));
        for (ProductInventory product : products) {
            String key = "company-inventory-cost:" + product.productId();
            BigDecimal journalTotal = BigDecimal.ZERO;
            long journalStock = 0;
            boolean valid = true;
            for (InventoryMovement movement : Sql.list(tx,
                    "SELECT kind,quantity,total_cost FROM company_inventory_ledger WHERE product_id=? ORDER BY id",
                    rs -> new InventoryMovement(rs.getString(1), rs.getInt(2), rs.getString(3)),
                    product.productId())) {
                try {
                    BigDecimal movementCost = new BigDecimal(movement.totalCost());
                    if (("PURCHASE".equals(movement.kind()) || "CONTRIBUTION".equals(movement.kind())
                            || "PRODUCTION".equals(movement.kind())) && movementCost.signum() < 0
                            || ("COGS".equals(movement.kind()) || "TRANSFER_OUT".equals(movement.kind()))
                            && movementCost.signum() > 0) {
                        throw new IllegalArgumentException("inventory movement has an invalid cost sign");
                    }
                    journalTotal = journalTotal.add(movementCost);
                    journalStock += switch (movement.kind()) {
                        case "PURCHASE", "CONTRIBUTION", "PRODUCTION" -> movement.quantity();
                        case "COGS", "TRANSFER_OUT" -> -((long) movement.quantity());
                        default -> throw new IllegalArgumentException("unknown inventory movement");
                    };
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable inventory movement; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal stored = new BigDecimal(product.stockCost());
                boolean costMismatch = product.costKnown()
                        ? stored.signum() < 0 || journalTotal.compareTo(stored) != 0
                        : stored.signum() != 0 || journalTotal.signum() != 0;
                boolean stockMismatch = "PRODUCT".equals(product.kind())
                        && (product.stock() < 0 || journalStock != product.stock());
                if (costMismatch || stockMismatch) {
                    reportFinding(tx, key, "company-inventory-cost",
                            "Product " + product.productId() + " in company " + product.company()
                                    + " stored stock/cost=" + product.stock() + "/"
                                    + (product.costKnown() ? stored.toPlainString() : "UNKNOWN")
                                    + ", movement journal stock/cost=" + journalStock + "/" + journalTotal.toPlainString()
                                    + ". No stock or cost basis was modified.", now);
                } else {
                    resolveFinding(tx, key);
                }
            } catch (RuntimeException invalidCost) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable stored inventory cost; no automatic repair was attempted.", now);
            }
        }
    }

    private static void auditOrphansCore(Tx tx, long now) throws SQLException {
        auditRelation(tx, "auction_active_bid_state", "Active auctions with an inconsistent bidder/price pair",
                "SELECT COUNT(*) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + ")))",
                "SELECT CAST(id AS TEXT) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + "))) "
                        + "ORDER BY id LIMIT 8", now);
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
                "SELECT CONCAT(c.market,'/',c.id) FROM market_categories c LEFT JOIN markets m ON m.id=c.market "
                        + "WHERE m.id IS NULL ORDER BY c.market,c.id LIMIT 8", now);
        auditRelation(tx, "trader_uses_offer", "Trader usage records without an offer",
                "SELECT COUNT(*) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id WHERE o.id IS NULL",
                "SELECT CAST(u.offer_id AS TEXT) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id "
                        + "WHERE o.id IS NULL ORDER BY u.offer_id LIMIT 8", now);
        auditRelation(tx, "balances_company_account", "Company balances without a company",
                "SELECT COUNT(*) FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_bank_account", "Bank balances without a bank account",
                "SELECT COUNT(*) FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_unknown_escrow", "Balances assigned to an unknown escrow account",
                "SELECT COUNT(*) FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS')",
                "SELECT owner_id FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS') "
                        + "ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_treasury_owner", "Balances with an invalid Treasury account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main'",
                "SELECT owner_id FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_system_owner", "Balances with an invalid system account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server'",
                "SELECT owner_id FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "bank_members_account", "Bank members without an account",
                "SELECT COUNT(*) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account WHERE a.id IS NULL",
                "SELECT CONCAT(m.account,'/',m.uuid) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account "
                        + "WHERE a.id IS NULL ORDER BY m.account,m.uuid LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_account", "Bank interest runs without an account",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account WHERE a.id IS NULL",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account "
                        + "WHERE a.id IS NULL ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_invalid", "Invalid bank interest payout receipts",
                "SELECT COUNT(*) FROM bank_interest_runs WHERE period_key<0 OR " + invalidPositiveDecimal(tx, "amount") + " "
                        + "OR operation_id IS NULL OR trim(operation_id)=''",
                "SELECT CONCAT(account,'/',period_key) FROM bank_interest_runs WHERE period_key<0 "
                        + "OR " + invalidPositiveDecimal(tx, "amount") + " OR operation_id IS NULL OR trim(operation_id)='' "
                        + "ORDER BY account,period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_invalid", "Invalid durable company service deliveries",
                "SELECT COUNT(*) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 OR next_attempt<0 "
                        + "OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED')",
                "SELECT CAST(id AS TEXT) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 "
                        + "OR next_attempt<0 OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED') "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_operation", "Company service deliveries without an operation receipt",
                "SELECT COUNT(*) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL ORDER BY d.id LIMIT 8", now);
    }

    private static void auditCompanyMarketRelations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "trader_bindings_trader", "NPC bindings without a trader",
                "SELECT COUNT(*) FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader WHERE t.id IS NULL",
                "SELECT b.npc_key FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader "
                        + "WHERE t.id IS NULL ORDER BY b.npc_key LIMIT 8", now);
        auditRelation(tx, "trader_offers_trader", "Trader offers without a trader",
                "SELECT COUNT(*) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader WHERE t.id IS NULL",
                "SELECT CAST(o.id AS TEXT) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader "
                        + "WHERE t.id IS NULL ORDER BY o.id LIMIT 8", now);
        auditRelation(tx, "company_members_company", "Company members without a company",
                "SELECT COUNT(*) FROM company_members m LEFT JOIN companies c ON c.id=m.company WHERE c.id IS NULL",
                "SELECT CONCAT(m.company,'/',m.uuid) FROM company_members m LEFT JOIN companies c ON c.id=m.company "
                        + "WHERE c.id IS NULL ORDER BY m.company,m.uuid LIMIT 8", now);
        auditRelation(tx, "company_products_company", "Company products without a company",
                "SELECT COUNT(*) FROM company_products p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM company_products p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "company_products_negative_stock", "Company products with negative stock",
                "SELECT COUNT(*) FROM company_products WHERE kind='PRODUCT' AND stock<0",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE kind='PRODUCT' AND stock<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_products_stock_cost_known_invalid", "Company products with an invalid stock-cost certainty flag",
                "SELECT COUNT(*) FROM company_products WHERE stock_cost_known NOT IN (0,1)",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE stock_cost_known NOT IN (0,1) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_product", "Inventory movements without a product",
                "SELECT COUNT(*) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id WHERE p.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id "
                        + "WHERE p.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_negative_quantity", "Inventory movements with negative quantities",
                "SELECT COUNT(*) FROM company_inventory_ledger WHERE quantity<0",
                "SELECT CAST(id AS TEXT) FROM company_inventory_ledger WHERE quantity<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_ledger_company", "Company ledger rows without a company",
                "SELECT COUNT(*) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company WHERE c.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company "
                        + "WHERE c.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "holdings_company", "Share holdings without a company",
                "SELECT COUNT(*) FROM holdings h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT CONCAT(h.owner,'/',h.company) FROM holdings h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company,h.owner LIMIT 8", now);
        auditRelation(tx, "stock_trades_company", "Stock trades without a company",
                "SELECT COUNT(*) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company WHERE c.id IS NULL",
                "SELECT CAST(t.id AS TEXT) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company "
                        + "WHERE c.id IS NULL ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "stock_history_company", "Stock history without a company",
                "SELECT COUNT(*) FROM stock_history h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT h.company FROM stock_history h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company LIMIT 8", now);
        auditRelation(tx, "dividends_company", "Dividend records without a company",
                "SELECT COUNT(*) FROM dividends d LEFT JOIN companies c ON c.id=d.company WHERE c.id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM dividends d LEFT JOIN companies c ON c.id=d.company "
                        + "WHERE c.id IS NULL ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "payroll_log_company", "Payroll records without a company",
                "SELECT COUNT(*) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "reward_cooldowns_reward", "Reward cooldowns without a reward",
                "SELECT COUNT(*) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id WHERE r.id IS NULL",
                "SELECT CAST(c.reward_id AS TEXT) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id "
                        + "WHERE r.id IS NULL ORDER BY c.reward_id LIMIT 8", now);
        auditRelation(tx, "treasury_votes_project", "Treasury votes without a project",
                "SELECT COUNT(*) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id WHERE p.id IS NULL",
                "SELECT CAST(v.project_id AS TEXT) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id "
                        + "WHERE p.id IS NULL ORDER BY v.project_id LIMIT 8", now);
        auditRelation(tx, "subsidies_budget", "Subsidies with missing budget references",
                "SELECT COUNT(*) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL",
                "SELECT CAST(s.id AS TEXT) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL ORDER BY s.id LIMIT 8", now);
    }

    private static void auditMailboxAndOperations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "mailbox_quarantine_pending_state", "Mailbox quarantine receipts inconsistent with retained payload state",
                "SELECT COUNT(*) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED')",
                "SELECT CAST(q.id AS TEXT) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED') "
                        + "ORDER BY q.id LIMIT 8", now);
        auditRelation(tx, "pending_items_quarantine_receipt", "Quarantined mailbox rows without an open or replacement receipt",
                "SELECT COUNT(*) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED'))",
                "SELECT CAST(p.id AS TEXT) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED')) "
                        + "ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "mailbox_quarantine_open", "Mailbox payloads awaiting manual recovery",
                "SELECT COUNT(*) FROM mailbox_quarantine WHERE status='OPEN'",
                "SELECT CAST(id AS TEXT) FROM mailbox_quarantine WHERE status='OPEN' ORDER BY detected_at LIMIT 8", now);
        auditRelation(tx, "economic_operations_pending", "Economic operation receipts left pending",
                "SELECT COUNT(*) FROM economic_operations WHERE state='PENDING'",
                "SELECT operation_id FROM economic_operations WHERE state='PENDING' ORDER BY created LIMIT 8", now);
        auditRelation(tx, "economic_operations_invalid", "Economic operation receipts with invalid identity or state",
                "SELECT COUNT(*) FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0)",
                "SELECT operation_id FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0) ORDER BY created LIMIT 8", now);
        auditRelation(tx, "transactions_operation_receipt", "Ledger transactions without a committed operation receipt",
                "SELECT COUNT(*) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED')",
                "SELECT CAST(t.id AS TEXT) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED') "
                        + "ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "bank_interest_operation_receipt", "Bank interest payouts without a committed operation receipt",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED'",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r "
                        + "LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED' "
                        + "ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_uncommitted_operation", "Company service deliveries linked to incomplete operations",
                "SELECT COUNT(*) FROM company_service_deliveries d JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED'",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d "
                        + "JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED' ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "pending_items_invalid_claim", "Mailbox rows with invalid delivery claim state",
                "SELECT COUNT(*) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0))",
                "SELECT CAST(id AS TEXT) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0)) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "item_operations_invalid", "Item operation receipts with invalid inventory markers",
                "SELECT COUNT(*) FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED')",
                "SELECT operation_id FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED') "
                        + "ORDER BY created LIMIT 8", now);
        auditShareSupply(tx, now);
        resolveFinding(tx, "orphan:stock_sell_reservations_invalid");
        auditRelation(tx, "stock_open_orders_invalid", "Open stock orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "bazaar_open_orders_invalid", "Open Bazaar orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "stock_negative_holdings", "Negative share holdings",
                "SELECT COUNT(*) FROM holdings WHERE shares<0",
                "SELECT CONCAT(owner,'/',company) FROM holdings WHERE shares<0 ORDER BY company,owner LIMIT 8", now);
        auditRelation(tx, "stock_negative_company_supply", "Companies with negative issued or IPO share counts",
                "SELECT COUNT(*) FROM companies WHERE total_shares<0 OR ipo_remaining<0",
                "SELECT id FROM companies WHERE total_shares<0 OR ipo_remaining<0 ORDER BY id LIMIT 8", now);
    }

    /**
     * Share supply must be represented by player holdings, shares committed to
     * open SELL orders, and unsold IPO inventory. The audit is read-only.
     */
    private static void auditShareSupply(Tx tx, long now) throws SQLException {
        List<ShareSupply> rows = Sql.list(tx,
                "SELECT c.id,c.total_shares,c.ipo_remaining,"
                        + "COALESCE((SELECT SUM(h.shares) FROM holdings h WHERE h.company=c.id),0),"
                        + "COALESCE((SELECT SUM(o.amount-o.filled) FROM stock_orders o "
                        + "WHERE o.product=c.id AND o.state='OPEN' AND o.side='SELL' "
                        + "AND o.amount>0 AND o.filled>=0 AND o.amount>o.filled),0) "
                        + "FROM companies c ORDER BY c.id",
                rs -> new ShareSupply(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)));
        for (ShareSupply row : rows) {
            String key = "stock-share-supply:" + row.company();
            long represented = row.ipoRemaining() + row.holdings() + row.openSellOrders();
            if (row.total() == represented && row.total() >= 0 && row.ipoRemaining() >= 0
                    && row.holdings() >= 0 && row.openSellOrders() >= 0) {
                resolveFinding(tx, key);
                continue;
            }
            String detail = "Company " + row.company() + ": issued=" + row.total()
                    + ", holdings=" + row.holdings() + ", open SELL reservations=" + row.openSellOrders()
                    + ", unsold IPO=" + row.ipoRemaining() + ", represented=" + represented
                    + ". No shares were created, deleted, or reassigned.";
            reportFinding(tx, key, "stock-share-supply", detail, now);
        }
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
        Sql.execUpsert(tx, "INSERT INTO economy_integrity_findings(finding_key,relationship,detail,first_seen,last_seen,resolved_at) "
                        + "VALUES(?,?,?,?,?,NULL)", "finding_key",
                new String[]{"relationship","detail","last_seen","resolved_at"},
                key, relationship, detail, now, now);
        if (notify) Alerts.raise(tx, "WARN", "data-integrity", detail);
    }

    private static void resolveFinding(Tx tx, String key) throws SQLException {
        Sql.exec(tx, "UPDATE economy_integrity_findings SET resolved_at=? WHERE finding_key=? AND resolved_at IS NULL",
                System.currentTimeMillis(), key);
    }
}
 OR "
                    + "CASE WHEN " + expression + " ~ '^[0-9]+([.][0-9]+)?
    /** Run one minute after startup, then hourly; the queries are bounded to active reservations. */
    public static void start(SourceEconomyPlugin plugin) {
        plugin.track(Tasks.timer(1_200L, 72_000L, () -> audit(plugin)));
    }

    private static void audit(SourceEconomyPlugin plugin) {
        if (!plugin.isEnabled() || !RUNNING.compareAndSet(false, true)) return;
        long now = System.currentTimeMillis();
        // Each reconciliation family is a separate low-priority transaction. Economic
        // writes can run between audit batches instead of waiting behind one long scan.
        CompletableFuture<Void> work = CompletableFuture.completedFuture(null)
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditEscrow(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditBalances(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyLedger(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyInventory(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditOrphansCore(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyMarketRelations(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditMailboxAndOperations(tx, now); return null; }));
        work.whenComplete((ignored, error) -> {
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
                resolveFinding(tx, "escrow-invalid-balance:" + row.account() + ":" + row.currency());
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
            Sql.execUpsert(tx, "INSERT INTO escrow_audit_findings(account,currency,expected,actual,delta,first_seen,last_seen,active) "
                            + "VALUES(?,?,?,?,?,?,?,1)", "account,currency",
                    new String[]{"expected","actual","delta","last_seen","active"},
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

    /** Detects malformed or negative non-system balances without changing any account. */
    private static void auditBalances(Tx tx, long now) throws SQLException {
        Set<String> validTypes = Set.of("PLAYER", "BANK", "COMPANY", "TREASURY", "ESCROW", "SYSTEM");
        for (BalanceRow row : Sql.list(tx,
                "SELECT owner_type,owner_id,currency,amount FROM balances ORDER BY owner_type,owner_id,currency",
                rs -> new BalanceRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))) {
            String key = "balance-invalid:" + row.ownerType() + ":" + row.ownerId() + ":" + row.currency();
            String problem = null;
            if (row.ownerType() == null || !validTypes.contains(row.ownerType())) {
                problem = "unknown owner type";
            } else if (row.ownerId() == null || row.ownerId().isBlank()
                    || row.currency() == null || row.currency().isBlank()) {
                problem = "missing account or currency identifier";
            } else if (!SourceEconomyPlugin.get().currencies().exists(row.currency())) {
                problem = "unknown currency identifier";
            } else {
                try {
                    if ("PLAYER".equals(row.ownerType())
                            && !java.util.UUID.fromString(row.ownerId()).toString().equals(row.ownerId())) {
                        problem = "non-canonical player UUID";
                    }
                } catch (RuntimeException invalidOwner) {
                    problem = "invalid player UUID";
                }
                try {
                    BigDecimal amount = new BigDecimal(row.amount());
                    if (problem == null && !"SYSTEM".equals(row.ownerType()) && amount.signum() < 0) {
                        problem = "negative non-system balance";
                    }
                } catch (RuntimeException invalidAmount) {
                    problem = "unreadable decimal amount";
                }
            }
            if (problem == null) resolveFinding(tx, key);
            else reportFinding(tx, key, "balance-integrity",
                    "Balance " + row.ownerType() + ":" + row.ownerId() + " / " + row.currency()
                            + " has " + problem + "; no automatic correction was made.", now);
        }
    }

    /**
     * Compares the exact decimal company ledger total with the authoritative balance.
     * This is read-only: historical mismatches are reported, never silently repaired.
     */
    private static void auditCompanyLedger(Tx tx, long now) throws SQLException {
        List<CompanyAccount> companies = Sql.list(tx,
                "SELECT c.id,c.currency,COALESCE(b.amount,'0') FROM companies c "
                        + "LEFT JOIN balances b ON b.owner_type='COMPANY' AND b.owner_id=c.id AND b.currency=c.currency "
                        + "ORDER BY c.id",
                rs -> new CompanyAccount(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (CompanyAccount company : companies) {
            BigDecimal ledgerTotal = BigDecimal.ZERO;
            boolean valid = true;
            for (String amount : Sql.list(tx, "SELECT amount FROM company_ledger WHERE company=? ORDER BY id",
                    rs -> rs.getString(1), company.company())) {
                try {
                    ledgerTotal = ledgerTotal.add(new BigDecimal(amount));
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            String key = "company-ledger-balance:" + company.company();
            if (!valid) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable company-ledger amount; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal actual = new BigDecimal(company.balance());
                if (ledgerTotal.compareTo(actual) == 0) {
                    resolveFinding(tx, key);
                } else {
                    reportFinding(tx, key, "company-ledger-balance",
                            "Company " + company.company() + " ledger total=" + ledgerTotal.toPlainString()
                                    + ", account balance=" + actual.toPlainString()
                                    + ". No money or ledger rows were modified.", now);
                }
            } catch (RuntimeException invalidBalance) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable account balance; no automatic repair was attempted.", now);
            }
        }
    }

    /** Reconciles each product's remaining cost basis against its immutable movement journal. */
    private static void auditCompanyInventory(Tx tx, long now) throws SQLException {
        List<ProductInventory> products = Sql.list(tx,
                "SELECT id,company,kind,stock,stock_cost,stock_cost_known FROM company_products ORDER BY id",
                rs -> new ProductInventory(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5), rs.getInt(6) == 1));
        for (ProductInventory product : products) {
            String key = "company-inventory-cost:" + product.productId();
            BigDecimal journalTotal = BigDecimal.ZERO;
            long journalStock = 0;
            boolean valid = true;
            for (InventoryMovement movement : Sql.list(tx,
                    "SELECT kind,quantity,total_cost FROM company_inventory_ledger WHERE product_id=? ORDER BY id",
                    rs -> new InventoryMovement(rs.getString(1), rs.getInt(2), rs.getString(3)),
                    product.productId())) {
                try {
                    BigDecimal movementCost = new BigDecimal(movement.totalCost());
                    if (("PURCHASE".equals(movement.kind()) || "CONTRIBUTION".equals(movement.kind())
                            || "PRODUCTION".equals(movement.kind())) && movementCost.signum() < 0
                            || ("COGS".equals(movement.kind()) || "TRANSFER_OUT".equals(movement.kind()))
                            && movementCost.signum() > 0) {
                        throw new IllegalArgumentException("inventory movement has an invalid cost sign");
                    }
                    journalTotal = journalTotal.add(movementCost);
                    journalStock += switch (movement.kind()) {
                        case "PURCHASE", "CONTRIBUTION", "PRODUCTION" -> movement.quantity();
                        case "COGS", "TRANSFER_OUT" -> -((long) movement.quantity());
                        default -> throw new IllegalArgumentException("unknown inventory movement");
                    };
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable inventory movement; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal stored = new BigDecimal(product.stockCost());
                boolean costMismatch = product.costKnown()
                        ? stored.signum() < 0 || journalTotal.compareTo(stored) != 0
                        : stored.signum() != 0 || journalTotal.signum() != 0;
                boolean stockMismatch = "PRODUCT".equals(product.kind())
                        && (product.stock() < 0 || journalStock != product.stock());
                if (costMismatch || stockMismatch) {
                    reportFinding(tx, key, "company-inventory-cost",
                            "Product " + product.productId() + " in company " + product.company()
                                    + " stored stock/cost=" + product.stock() + "/"
                                    + (product.costKnown() ? stored.toPlainString() : "UNKNOWN")
                                    + ", movement journal stock/cost=" + journalStock + "/" + journalTotal.toPlainString()
                                    + ". No stock or cost basis was modified.", now);
                } else {
                    resolveFinding(tx, key);
                }
            } catch (RuntimeException invalidCost) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable stored inventory cost; no automatic repair was attempted.", now);
            }
        }
    }

    private static void auditOrphansCore(Tx tx, long now) throws SQLException {
        auditRelation(tx, "auction_active_bid_state", "Active auctions with an inconsistent bidder/price pair",
                "SELECT COUNT(*) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + ")))",
                "SELECT CAST(id AS TEXT) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + "))) "
                        + "ORDER BY id LIMIT 8", now);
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
                "SELECT CONCAT(c.market,'/',c.id) FROM market_categories c LEFT JOIN markets m ON m.id=c.market "
                        + "WHERE m.id IS NULL ORDER BY c.market,c.id LIMIT 8", now);
        auditRelation(tx, "trader_uses_offer", "Trader usage records without an offer",
                "SELECT COUNT(*) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id WHERE o.id IS NULL",
                "SELECT CAST(u.offer_id AS TEXT) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id "
                        + "WHERE o.id IS NULL ORDER BY u.offer_id LIMIT 8", now);
        auditRelation(tx, "balances_company_account", "Company balances without a company",
                "SELECT COUNT(*) FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_bank_account", "Bank balances without a bank account",
                "SELECT COUNT(*) FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_unknown_escrow", "Balances assigned to an unknown escrow account",
                "SELECT COUNT(*) FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS')",
                "SELECT owner_id FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS') "
                        + "ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_treasury_owner", "Balances with an invalid Treasury account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main'",
                "SELECT owner_id FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_system_owner", "Balances with an invalid system account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server'",
                "SELECT owner_id FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "bank_members_account", "Bank members without an account",
                "SELECT COUNT(*) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account WHERE a.id IS NULL",
                "SELECT CONCAT(m.account,'/',m.uuid) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account "
                        + "WHERE a.id IS NULL ORDER BY m.account,m.uuid LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_account", "Bank interest runs without an account",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account WHERE a.id IS NULL",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account "
                        + "WHERE a.id IS NULL ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_invalid", "Invalid bank interest payout receipts",
                "SELECT COUNT(*) FROM bank_interest_runs WHERE period_key<0 OR " + invalidPositiveDecimal(tx, "amount") + " "
                        + "OR operation_id IS NULL OR trim(operation_id)=''",
                "SELECT CONCAT(account,'/',period_key) FROM bank_interest_runs WHERE period_key<0 "
                        + "OR " + invalidPositiveDecimal(tx, "amount") + " OR operation_id IS NULL OR trim(operation_id)='' "
                        + "ORDER BY account,period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_invalid", "Invalid durable company service deliveries",
                "SELECT COUNT(*) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 OR next_attempt<0 "
                        + "OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED')",
                "SELECT CAST(id AS TEXT) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 "
                        + "OR next_attempt<0 OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED') "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_operation", "Company service deliveries without an operation receipt",
                "SELECT COUNT(*) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL ORDER BY d.id LIMIT 8", now);
    }

    private static void auditCompanyMarketRelations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "trader_bindings_trader", "NPC bindings without a trader",
                "SELECT COUNT(*) FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader WHERE t.id IS NULL",
                "SELECT b.npc_key FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader "
                        + "WHERE t.id IS NULL ORDER BY b.npc_key LIMIT 8", now);
        auditRelation(tx, "trader_offers_trader", "Trader offers without a trader",
                "SELECT COUNT(*) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader WHERE t.id IS NULL",
                "SELECT CAST(o.id AS TEXT) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader "
                        + "WHERE t.id IS NULL ORDER BY o.id LIMIT 8", now);
        auditRelation(tx, "company_members_company", "Company members without a company",
                "SELECT COUNT(*) FROM company_members m LEFT JOIN companies c ON c.id=m.company WHERE c.id IS NULL",
                "SELECT CONCAT(m.company,'/',m.uuid) FROM company_members m LEFT JOIN companies c ON c.id=m.company "
                        + "WHERE c.id IS NULL ORDER BY m.company,m.uuid LIMIT 8", now);
        auditRelation(tx, "company_products_company", "Company products without a company",
                "SELECT COUNT(*) FROM company_products p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM company_products p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "company_products_negative_stock", "Company products with negative stock",
                "SELECT COUNT(*) FROM company_products WHERE kind='PRODUCT' AND stock<0",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE kind='PRODUCT' AND stock<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_products_stock_cost_known_invalid", "Company products with an invalid stock-cost certainty flag",
                "SELECT COUNT(*) FROM company_products WHERE stock_cost_known NOT IN (0,1)",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE stock_cost_known NOT IN (0,1) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_product", "Inventory movements without a product",
                "SELECT COUNT(*) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id WHERE p.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id "
                        + "WHERE p.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_negative_quantity", "Inventory movements with negative quantities",
                "SELECT COUNT(*) FROM company_inventory_ledger WHERE quantity<0",
                "SELECT CAST(id AS TEXT) FROM company_inventory_ledger WHERE quantity<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_ledger_company", "Company ledger rows without a company",
                "SELECT COUNT(*) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company WHERE c.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company "
                        + "WHERE c.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "holdings_company", "Share holdings without a company",
                "SELECT COUNT(*) FROM holdings h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT CONCAT(h.owner,'/',h.company) FROM holdings h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company,h.owner LIMIT 8", now);
        auditRelation(tx, "stock_trades_company", "Stock trades without a company",
                "SELECT COUNT(*) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company WHERE c.id IS NULL",
                "SELECT CAST(t.id AS TEXT) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company "
                        + "WHERE c.id IS NULL ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "stock_history_company", "Stock history without a company",
                "SELECT COUNT(*) FROM stock_history h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT h.company FROM stock_history h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company LIMIT 8", now);
        auditRelation(tx, "dividends_company", "Dividend records without a company",
                "SELECT COUNT(*) FROM dividends d LEFT JOIN companies c ON c.id=d.company WHERE c.id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM dividends d LEFT JOIN companies c ON c.id=d.company "
                        + "WHERE c.id IS NULL ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "payroll_log_company", "Payroll records without a company",
                "SELECT COUNT(*) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "reward_cooldowns_reward", "Reward cooldowns without a reward",
                "SELECT COUNT(*) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id WHERE r.id IS NULL",
                "SELECT CAST(c.reward_id AS TEXT) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id "
                        + "WHERE r.id IS NULL ORDER BY c.reward_id LIMIT 8", now);
        auditRelation(tx, "treasury_votes_project", "Treasury votes without a project",
                "SELECT COUNT(*) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id WHERE p.id IS NULL",
                "SELECT CAST(v.project_id AS TEXT) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id "
                        + "WHERE p.id IS NULL ORDER BY v.project_id LIMIT 8", now);
        auditRelation(tx, "subsidies_budget", "Subsidies with missing budget references",
                "SELECT COUNT(*) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL",
                "SELECT CAST(s.id AS TEXT) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL ORDER BY s.id LIMIT 8", now);
    }

    private static void auditMailboxAndOperations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "mailbox_quarantine_pending_state", "Mailbox quarantine receipts inconsistent with retained payload state",
                "SELECT COUNT(*) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED')",
                "SELECT CAST(q.id AS TEXT) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED') "
                        + "ORDER BY q.id LIMIT 8", now);
        auditRelation(tx, "pending_items_quarantine_receipt", "Quarantined mailbox rows without an open or replacement receipt",
                "SELECT COUNT(*) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED'))",
                "SELECT CAST(p.id AS TEXT) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED')) "
                        + "ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "mailbox_quarantine_open", "Mailbox payloads awaiting manual recovery",
                "SELECT COUNT(*) FROM mailbox_quarantine WHERE status='OPEN'",
                "SELECT CAST(id AS TEXT) FROM mailbox_quarantine WHERE status='OPEN' ORDER BY detected_at LIMIT 8", now);
        auditRelation(tx, "economic_operations_pending", "Economic operation receipts left pending",
                "SELECT COUNT(*) FROM economic_operations WHERE state='PENDING'",
                "SELECT operation_id FROM economic_operations WHERE state='PENDING' ORDER BY created LIMIT 8", now);
        auditRelation(tx, "economic_operations_invalid", "Economic operation receipts with invalid identity or state",
                "SELECT COUNT(*) FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0)",
                "SELECT operation_id FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0) ORDER BY created LIMIT 8", now);
        auditRelation(tx, "transactions_operation_receipt", "Ledger transactions without a committed operation receipt",
                "SELECT COUNT(*) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED')",
                "SELECT CAST(t.id AS TEXT) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED') "
                        + "ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "bank_interest_operation_receipt", "Bank interest payouts without a committed operation receipt",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED'",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r "
                        + "LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED' "
                        + "ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_uncommitted_operation", "Company service deliveries linked to incomplete operations",
                "SELECT COUNT(*) FROM company_service_deliveries d JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED'",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d "
                        + "JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED' ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "pending_items_invalid_claim", "Mailbox rows with invalid delivery claim state",
                "SELECT COUNT(*) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0))",
                "SELECT CAST(id AS TEXT) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0)) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "item_operations_invalid", "Item operation receipts with invalid inventory markers",
                "SELECT COUNT(*) FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED')",
                "SELECT operation_id FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED') "
                        + "ORDER BY created LIMIT 8", now);
        auditShareSupply(tx, now);
        resolveFinding(tx, "orphan:stock_sell_reservations_invalid");
        auditRelation(tx, "stock_open_orders_invalid", "Open stock orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "bazaar_open_orders_invalid", "Open Bazaar orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "stock_negative_holdings", "Negative share holdings",
                "SELECT COUNT(*) FROM holdings WHERE shares<0",
                "SELECT CONCAT(owner,'/',company) FROM holdings WHERE shares<0 ORDER BY company,owner LIMIT 8", now);
        auditRelation(tx, "stock_negative_company_supply", "Companies with negative issued or IPO share counts",
                "SELECT COUNT(*) FROM companies WHERE total_shares<0 OR ipo_remaining<0",
                "SELECT id FROM companies WHERE total_shares<0 OR ipo_remaining<0 ORDER BY id LIMIT 8", now);
    }

    /**
     * Share supply must be represented by player holdings, shares committed to
     * open SELL orders, and unsold IPO inventory. The audit is read-only.
     */
    private static void auditShareSupply(Tx tx, long now) throws SQLException {
        List<ShareSupply> rows = Sql.list(tx,
                "SELECT c.id,c.total_shares,c.ipo_remaining,"
                        + "COALESCE((SELECT SUM(h.shares) FROM holdings h WHERE h.company=c.id),0),"
                        + "COALESCE((SELECT SUM(o.amount-o.filled) FROM stock_orders o "
                        + "WHERE o.product=c.id AND o.state='OPEN' AND o.side='SELL' "
                        + "AND o.amount>0 AND o.filled>=0 AND o.amount>o.filled),0) "
                        + "FROM companies c ORDER BY c.id",
                rs -> new ShareSupply(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)));
        for (ShareSupply row : rows) {
            String key = "stock-share-supply:" + row.company();
            long represented = row.ipoRemaining() + row.holdings() + row.openSellOrders();
            if (row.total() == represented && row.total() >= 0 && row.ipoRemaining() >= 0
                    && row.holdings() >= 0 && row.openSellOrders() >= 0) {
                resolveFinding(tx, key);
                continue;
            }
            String detail = "Company " + row.company() + ": issued=" + row.total()
                    + ", holdings=" + row.holdings() + ", open SELL reservations=" + row.openSellOrders()
                    + ", unsold IPO=" + row.ipoRemaining() + ", represented=" + represented
                    + ". No shares were created, deleted, or reassigned.";
            reportFinding(tx, key, "stock-share-supply", detail, now);
        }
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
        Sql.execUpsert(tx, "INSERT INTO economy_integrity_findings(finding_key,relationship,detail,first_seen,last_seen,resolved_at) "
                        + "VALUES(?,?,?,?,?,NULL)", "finding_key",
                new String[]{"relationship","detail","last_seen","resolved_at"},
                key, relationship, detail, now, now);
        if (notify) Alerts.raise(tx, "WARN", "data-integrity", detail);
    }

    private static void resolveFinding(Tx tx, String key) throws SQLException {
        Sql.exec(tx, "UPDATE economy_integrity_findings SET resolved_at=? WHERE finding_key=? AND resolved_at IS NULL",
                System.currentTimeMillis(), key);
    }
}
 "
                    + "THEN CAST(" + expression + " AS NUMERIC)<=0 ELSE TRUE END)";
        };
    }

    /** Run one minute after startup, then hourly; the queries are bounded to active reservations. */
    public static void start(SourceEconomyPlugin plugin) {
        plugin.track(Tasks.timer(1_200L, 72_000L, () -> audit(plugin)));
    }

    private static void audit(SourceEconomyPlugin plugin) {
        if (!plugin.isEnabled() || !RUNNING.compareAndSet(false, true)) return;
        long now = System.currentTimeMillis();
        // Each reconciliation family is a separate low-priority transaction. Economic
        // writes can run between audit batches instead of waiting behind one long scan.
        CompletableFuture<Void> work = CompletableFuture.completedFuture(null)
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditEscrow(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditBalances(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyLedger(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyInventory(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditOrphansCore(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyMarketRelations(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditMailboxAndOperations(tx, now); return null; }));
        work.whenComplete((ignored, error) -> {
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
                resolveFinding(tx, "escrow-invalid-balance:" + row.account() + ":" + row.currency());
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
            Sql.execUpsert(tx, "INSERT INTO escrow_audit_findings(account,currency,expected,actual,delta,first_seen,last_seen,active) "
                            + "VALUES(?,?,?,?,?,?,?,1)", "account,currency",
                    new String[]{"expected","actual","delta","last_seen","active"},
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

    /** Detects malformed or negative non-system balances without changing any account. */
    private static void auditBalances(Tx tx, long now) throws SQLException {
        Set<String> validTypes = Set.of("PLAYER", "BANK", "COMPANY", "TREASURY", "ESCROW", "SYSTEM");
        for (BalanceRow row : Sql.list(tx,
                "SELECT owner_type,owner_id,currency,amount FROM balances ORDER BY owner_type,owner_id,currency",
                rs -> new BalanceRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))) {
            String key = "balance-invalid:" + row.ownerType() + ":" + row.ownerId() + ":" + row.currency();
            String problem = null;
            if (row.ownerType() == null || !validTypes.contains(row.ownerType())) {
                problem = "unknown owner type";
            } else if (row.ownerId() == null || row.ownerId().isBlank()
                    || row.currency() == null || row.currency().isBlank()) {
                problem = "missing account or currency identifier";
            } else if (!SourceEconomyPlugin.get().currencies().exists(row.currency())) {
                problem = "unknown currency identifier";
            } else {
                try {
                    if ("PLAYER".equals(row.ownerType())
                            && !java.util.UUID.fromString(row.ownerId()).toString().equals(row.ownerId())) {
                        problem = "non-canonical player UUID";
                    }
                } catch (RuntimeException invalidOwner) {
                    problem = "invalid player UUID";
                }
                try {
                    BigDecimal amount = new BigDecimal(row.amount());
                    if (problem == null && !"SYSTEM".equals(row.ownerType()) && amount.signum() < 0) {
                        problem = "negative non-system balance";
                    }
                } catch (RuntimeException invalidAmount) {
                    problem = "unreadable decimal amount";
                }
            }
            if (problem == null) resolveFinding(tx, key);
            else reportFinding(tx, key, "balance-integrity",
                    "Balance " + row.ownerType() + ":" + row.ownerId() + " / " + row.currency()
                            + " has " + problem + "; no automatic correction was made.", now);
        }
    }

    /**
     * Compares the exact decimal company ledger total with the authoritative balance.
     * This is read-only: historical mismatches are reported, never silently repaired.
     */
    private static void auditCompanyLedger(Tx tx, long now) throws SQLException {
        List<CompanyAccount> companies = Sql.list(tx,
                "SELECT c.id,c.currency,COALESCE(b.amount,'0') FROM companies c "
                        + "LEFT JOIN balances b ON b.owner_type='COMPANY' AND b.owner_id=c.id AND b.currency=c.currency "
                        + "ORDER BY c.id",
                rs -> new CompanyAccount(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (CompanyAccount company : companies) {
            BigDecimal ledgerTotal = BigDecimal.ZERO;
            boolean valid = true;
            for (String amount : Sql.list(tx, "SELECT amount FROM company_ledger WHERE company=? ORDER BY id",
                    rs -> rs.getString(1), company.company())) {
                try {
                    ledgerTotal = ledgerTotal.add(new BigDecimal(amount));
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            String key = "company-ledger-balance:" + company.company();
            if (!valid) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable company-ledger amount; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal actual = new BigDecimal(company.balance());
                if (ledgerTotal.compareTo(actual) == 0) {
                    resolveFinding(tx, key);
                } else {
                    reportFinding(tx, key, "company-ledger-balance",
                            "Company " + company.company() + " ledger total=" + ledgerTotal.toPlainString()
                                    + ", account balance=" + actual.toPlainString()
                                    + ". No money or ledger rows were modified.", now);
                }
            } catch (RuntimeException invalidBalance) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable account balance; no automatic repair was attempted.", now);
            }
        }
    }

    /** Reconciles each product's remaining cost basis against its immutable movement journal. */
    private static void auditCompanyInventory(Tx tx, long now) throws SQLException {
        List<ProductInventory> products = Sql.list(tx,
                "SELECT id,company,kind,stock,stock_cost,stock_cost_known FROM company_products ORDER BY id",
                rs -> new ProductInventory(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5), rs.getInt(6) == 1));
        for (ProductInventory product : products) {
            String key = "company-inventory-cost:" + product.productId();
            BigDecimal journalTotal = BigDecimal.ZERO;
            long journalStock = 0;
            boolean valid = true;
            for (InventoryMovement movement : Sql.list(tx,
                    "SELECT kind,quantity,total_cost FROM company_inventory_ledger WHERE product_id=? ORDER BY id",
                    rs -> new InventoryMovement(rs.getString(1), rs.getInt(2), rs.getString(3)),
                    product.productId())) {
                try {
                    BigDecimal movementCost = new BigDecimal(movement.totalCost());
                    if (("PURCHASE".equals(movement.kind()) || "CONTRIBUTION".equals(movement.kind())
                            || "PRODUCTION".equals(movement.kind())) && movementCost.signum() < 0
                            || ("COGS".equals(movement.kind()) || "TRANSFER_OUT".equals(movement.kind()))
                            && movementCost.signum() > 0) {
                        throw new IllegalArgumentException("inventory movement has an invalid cost sign");
                    }
                    journalTotal = journalTotal.add(movementCost);
                    journalStock += switch (movement.kind()) {
                        case "PURCHASE", "CONTRIBUTION", "PRODUCTION" -> movement.quantity();
                        case "COGS", "TRANSFER_OUT" -> -((long) movement.quantity());
                        default -> throw new IllegalArgumentException("unknown inventory movement");
                    };
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable inventory movement; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal stored = new BigDecimal(product.stockCost());
                boolean costMismatch = product.costKnown()
                        ? stored.signum() < 0 || journalTotal.compareTo(stored) != 0
                        : stored.signum() != 0 || journalTotal.signum() != 0;
                boolean stockMismatch = "PRODUCT".equals(product.kind())
                        && (product.stock() < 0 || journalStock != product.stock());
                if (costMismatch || stockMismatch) {
                    reportFinding(tx, key, "company-inventory-cost",
                            "Product " + product.productId() + " in company " + product.company()
                                    + " stored stock/cost=" + product.stock() + "/"
                                    + (product.costKnown() ? stored.toPlainString() : "UNKNOWN")
                                    + ", movement journal stock/cost=" + journalStock + "/" + journalTotal.toPlainString()
                                    + ". No stock or cost basis was modified.", now);
                } else {
                    resolveFinding(tx, key);
                }
            } catch (RuntimeException invalidCost) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable stored inventory cost; no automatic repair was attempted.", now);
            }
        }
    }

    private static void auditOrphansCore(Tx tx, long now) throws SQLException {
        auditRelation(tx, "auction_active_bid_state", "Active auctions with an inconsistent bidder/price pair",
                "SELECT COUNT(*) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + ")))",
                "SELECT CAST(id AS TEXT) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + "))) "
                        + "ORDER BY id LIMIT 8", now);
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
                "SELECT CONCAT(c.market,'/',c.id) FROM market_categories c LEFT JOIN markets m ON m.id=c.market "
                        + "WHERE m.id IS NULL ORDER BY c.market,c.id LIMIT 8", now);
        auditRelation(tx, "trader_uses_offer", "Trader usage records without an offer",
                "SELECT COUNT(*) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id WHERE o.id IS NULL",
                "SELECT CAST(u.offer_id AS TEXT) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id "
                        + "WHERE o.id IS NULL ORDER BY u.offer_id LIMIT 8", now);
        auditRelation(tx, "balances_company_account", "Company balances without a company",
                "SELECT COUNT(*) FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_bank_account", "Bank balances without a bank account",
                "SELECT COUNT(*) FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_unknown_escrow", "Balances assigned to an unknown escrow account",
                "SELECT COUNT(*) FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS')",
                "SELECT owner_id FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS') "
                        + "ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_treasury_owner", "Balances with an invalid Treasury account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main'",
                "SELECT owner_id FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_system_owner", "Balances with an invalid system account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server'",
                "SELECT owner_id FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "bank_members_account", "Bank members without an account",
                "SELECT COUNT(*) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account WHERE a.id IS NULL",
                "SELECT CONCAT(m.account,'/',m.uuid) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account "
                        + "WHERE a.id IS NULL ORDER BY m.account,m.uuid LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_account", "Bank interest runs without an account",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account WHERE a.id IS NULL",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account "
                        + "WHERE a.id IS NULL ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_invalid", "Invalid bank interest payout receipts",
                "SELECT COUNT(*) FROM bank_interest_runs WHERE period_key<0 OR " + invalidPositiveDecimal(tx, "amount") + " "
                        + "OR operation_id IS NULL OR trim(operation_id)=''",
                "SELECT CONCAT(account,'/',period_key) FROM bank_interest_runs WHERE period_key<0 "
                        + "OR " + invalidPositiveDecimal(tx, "amount") + " OR operation_id IS NULL OR trim(operation_id)='' "
                        + "ORDER BY account,period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_invalid", "Invalid durable company service deliveries",
                "SELECT COUNT(*) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 OR next_attempt<0 "
                        + "OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED')",
                "SELECT CAST(id AS TEXT) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 "
                        + "OR next_attempt<0 OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED') "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_operation", "Company service deliveries without an operation receipt",
                "SELECT COUNT(*) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL ORDER BY d.id LIMIT 8", now);
    }

    private static void auditCompanyMarketRelations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "trader_bindings_trader", "NPC bindings without a trader",
                "SELECT COUNT(*) FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader WHERE t.id IS NULL",
                "SELECT b.npc_key FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader "
                        + "WHERE t.id IS NULL ORDER BY b.npc_key LIMIT 8", now);
        auditRelation(tx, "trader_offers_trader", "Trader offers without a trader",
                "SELECT COUNT(*) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader WHERE t.id IS NULL",
                "SELECT CAST(o.id AS TEXT) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader "
                        + "WHERE t.id IS NULL ORDER BY o.id LIMIT 8", now);
        auditRelation(tx, "company_members_company", "Company members without a company",
                "SELECT COUNT(*) FROM company_members m LEFT JOIN companies c ON c.id=m.company WHERE c.id IS NULL",
                "SELECT CONCAT(m.company,'/',m.uuid) FROM company_members m LEFT JOIN companies c ON c.id=m.company "
                        + "WHERE c.id IS NULL ORDER BY m.company,m.uuid LIMIT 8", now);
        auditRelation(tx, "company_products_company", "Company products without a company",
                "SELECT COUNT(*) FROM company_products p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM company_products p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "company_products_negative_stock", "Company products with negative stock",
                "SELECT COUNT(*) FROM company_products WHERE kind='PRODUCT' AND stock<0",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE kind='PRODUCT' AND stock<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_products_stock_cost_known_invalid", "Company products with an invalid stock-cost certainty flag",
                "SELECT COUNT(*) FROM company_products WHERE stock_cost_known NOT IN (0,1)",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE stock_cost_known NOT IN (0,1) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_product", "Inventory movements without a product",
                "SELECT COUNT(*) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id WHERE p.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id "
                        + "WHERE p.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_negative_quantity", "Inventory movements with negative quantities",
                "SELECT COUNT(*) FROM company_inventory_ledger WHERE quantity<0",
                "SELECT CAST(id AS TEXT) FROM company_inventory_ledger WHERE quantity<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_ledger_company", "Company ledger rows without a company",
                "SELECT COUNT(*) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company WHERE c.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company "
                        + "WHERE c.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "holdings_company", "Share holdings without a company",
                "SELECT COUNT(*) FROM holdings h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT CONCAT(h.owner,'/',h.company) FROM holdings h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company,h.owner LIMIT 8", now);
        auditRelation(tx, "stock_trades_company", "Stock trades without a company",
                "SELECT COUNT(*) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company WHERE c.id IS NULL",
                "SELECT CAST(t.id AS TEXT) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company "
                        + "WHERE c.id IS NULL ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "stock_history_company", "Stock history without a company",
                "SELECT COUNT(*) FROM stock_history h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT h.company FROM stock_history h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company LIMIT 8", now);
        auditRelation(tx, "dividends_company", "Dividend records without a company",
                "SELECT COUNT(*) FROM dividends d LEFT JOIN companies c ON c.id=d.company WHERE c.id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM dividends d LEFT JOIN companies c ON c.id=d.company "
                        + "WHERE c.id IS NULL ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "payroll_log_company", "Payroll records without a company",
                "SELECT COUNT(*) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "reward_cooldowns_reward", "Reward cooldowns without a reward",
                "SELECT COUNT(*) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id WHERE r.id IS NULL",
                "SELECT CAST(c.reward_id AS TEXT) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id "
                        + "WHERE r.id IS NULL ORDER BY c.reward_id LIMIT 8", now);
        auditRelation(tx, "treasury_votes_project", "Treasury votes without a project",
                "SELECT COUNT(*) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id WHERE p.id IS NULL",
                "SELECT CAST(v.project_id AS TEXT) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id "
                        + "WHERE p.id IS NULL ORDER BY v.project_id LIMIT 8", now);
        auditRelation(tx, "subsidies_budget", "Subsidies with missing budget references",
                "SELECT COUNT(*) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL",
                "SELECT CAST(s.id AS TEXT) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL ORDER BY s.id LIMIT 8", now);
    }

    private static void auditMailboxAndOperations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "mailbox_quarantine_pending_state", "Mailbox quarantine receipts inconsistent with retained payload state",
                "SELECT COUNT(*) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED')",
                "SELECT CAST(q.id AS TEXT) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED') "
                        + "ORDER BY q.id LIMIT 8", now);
        auditRelation(tx, "pending_items_quarantine_receipt", "Quarantined mailbox rows without an open or replacement receipt",
                "SELECT COUNT(*) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED'))",
                "SELECT CAST(p.id AS TEXT) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED')) "
                        + "ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "mailbox_quarantine_open", "Mailbox payloads awaiting manual recovery",
                "SELECT COUNT(*) FROM mailbox_quarantine WHERE status='OPEN'",
                "SELECT CAST(id AS TEXT) FROM mailbox_quarantine WHERE status='OPEN' ORDER BY detected_at LIMIT 8", now);
        auditRelation(tx, "economic_operations_pending", "Economic operation receipts left pending",
                "SELECT COUNT(*) FROM economic_operations WHERE state='PENDING'",
                "SELECT operation_id FROM economic_operations WHERE state='PENDING' ORDER BY created LIMIT 8", now);
        auditRelation(tx, "economic_operations_invalid", "Economic operation receipts with invalid identity or state",
                "SELECT COUNT(*) FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0)",
                "SELECT operation_id FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0) ORDER BY created LIMIT 8", now);
        auditRelation(tx, "transactions_operation_receipt", "Ledger transactions without a committed operation receipt",
                "SELECT COUNT(*) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED')",
                "SELECT CAST(t.id AS TEXT) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED') "
                        + "ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "bank_interest_operation_receipt", "Bank interest payouts without a committed operation receipt",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED'",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r "
                        + "LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED' "
                        + "ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_uncommitted_operation", "Company service deliveries linked to incomplete operations",
                "SELECT COUNT(*) FROM company_service_deliveries d JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED'",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d "
                        + "JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED' ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "pending_items_invalid_claim", "Mailbox rows with invalid delivery claim state",
                "SELECT COUNT(*) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0))",
                "SELECT CAST(id AS TEXT) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0)) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "item_operations_invalid", "Item operation receipts with invalid inventory markers",
                "SELECT COUNT(*) FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED')",
                "SELECT operation_id FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED') "
                        + "ORDER BY created LIMIT 8", now);
        auditShareSupply(tx, now);
        resolveFinding(tx, "orphan:stock_sell_reservations_invalid");
        auditRelation(tx, "stock_open_orders_invalid", "Open stock orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "bazaar_open_orders_invalid", "Open Bazaar orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "stock_negative_holdings", "Negative share holdings",
                "SELECT COUNT(*) FROM holdings WHERE shares<0",
                "SELECT CONCAT(owner,'/',company) FROM holdings WHERE shares<0 ORDER BY company,owner LIMIT 8", now);
        auditRelation(tx, "stock_negative_company_supply", "Companies with negative issued or IPO share counts",
                "SELECT COUNT(*) FROM companies WHERE total_shares<0 OR ipo_remaining<0",
                "SELECT id FROM companies WHERE total_shares<0 OR ipo_remaining<0 ORDER BY id LIMIT 8", now);
    }

    /**
     * Share supply must be represented by player holdings, shares committed to
     * open SELL orders, and unsold IPO inventory. The audit is read-only.
     */
    private static void auditShareSupply(Tx tx, long now) throws SQLException {
        List<ShareSupply> rows = Sql.list(tx,
                "SELECT c.id,c.total_shares,c.ipo_remaining,"
                        + "COALESCE((SELECT SUM(h.shares) FROM holdings h WHERE h.company=c.id),0),"
                        + "COALESCE((SELECT SUM(o.amount-o.filled) FROM stock_orders o "
                        + "WHERE o.product=c.id AND o.state='OPEN' AND o.side='SELL' "
                        + "AND o.amount>0 AND o.filled>=0 AND o.amount>o.filled),0) "
                        + "FROM companies c ORDER BY c.id",
                rs -> new ShareSupply(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)));
        for (ShareSupply row : rows) {
            String key = "stock-share-supply:" + row.company();
            long represented = row.ipoRemaining() + row.holdings() + row.openSellOrders();
            if (row.total() == represented && row.total() >= 0 && row.ipoRemaining() >= 0
                    && row.holdings() >= 0 && row.openSellOrders() >= 0) {
                resolveFinding(tx, key);
                continue;
            }
            String detail = "Company " + row.company() + ": issued=" + row.total()
                    + ", holdings=" + row.holdings() + ", open SELL reservations=" + row.openSellOrders()
                    + ", unsold IPO=" + row.ipoRemaining() + ", represented=" + represented
                    + ". No shares were created, deleted, or reassigned.";
            reportFinding(tx, key, "stock-share-supply", detail, now);
        }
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
        Sql.execUpsert(tx, "INSERT INTO economy_integrity_findings(finding_key,relationship,detail,first_seen,last_seen,resolved_at) "
                        + "VALUES(?,?,?,?,?,NULL)", "finding_key",
                new String[]{"relationship","detail","last_seen","resolved_at"},
                key, relationship, detail, now, now);
        if (notify) Alerts.raise(tx, "WARN", "data-integrity", detail);
    }

    private static void resolveFinding(Tx tx, String key) throws SQLException {
        Sql.exec(tx, "UPDATE economy_integrity_findings SET resolved_at=? WHERE finding_key=? AND resolved_at IS NULL",
                System.currentTimeMillis(), key);
    }
}
 OR "
                    + "CAST(" + expression + " AS DECIMAL(65,30))<=0)";
            case POSTGRESQL -> "CASE WHEN " + expression + " ~ '^[0-9]+([.][0-9]+){0,1}$' "
                    + "THEN CAST(" + expression + " AS NUMERIC)<=0 ELSE TRUE END";
        };
    }
    /** Run one minute after startup, then hourly; the queries are bounded to active reservations. */
    public static void start(SourceEconomyPlugin plugin) {
        plugin.track(Tasks.timer(1_200L, 72_000L, () -> audit(plugin)));
    }

    private static void audit(SourceEconomyPlugin plugin) {
        if (!plugin.isEnabled() || !RUNNING.compareAndSet(false, true)) return;
        long now = System.currentTimeMillis();
        // Each reconciliation family is a separate low-priority transaction. Economic
        // writes can run between audit batches instead of waiting behind one long scan.
        CompletableFuture<Void> work = CompletableFuture.completedFuture(null)
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditEscrow(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditBalances(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyLedger(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyInventory(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditOrphansCore(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyMarketRelations(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditMailboxAndOperations(tx, now); return null; }));
        work.whenComplete((ignored, error) -> {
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
                resolveFinding(tx, "escrow-invalid-balance:" + row.account() + ":" + row.currency());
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
            Sql.execUpsert(tx, "INSERT INTO escrow_audit_findings(account,currency,expected,actual,delta,first_seen,last_seen,active) "
                            + "VALUES(?,?,?,?,?,?,?,1)", "account,currency",
                    new String[]{"expected","actual","delta","last_seen","active"},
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

    /** Detects malformed or negative non-system balances without changing any account. */
    private static void auditBalances(Tx tx, long now) throws SQLException {
        Set<String> validTypes = Set.of("PLAYER", "BANK", "COMPANY", "TREASURY", "ESCROW", "SYSTEM");
        for (BalanceRow row : Sql.list(tx,
                "SELECT owner_type,owner_id,currency,amount FROM balances ORDER BY owner_type,owner_id,currency",
                rs -> new BalanceRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))) {
            String key = "balance-invalid:" + row.ownerType() + ":" + row.ownerId() + ":" + row.currency();
            String problem = null;
            if (row.ownerType() == null || !validTypes.contains(row.ownerType())) {
                problem = "unknown owner type";
            } else if (row.ownerId() == null || row.ownerId().isBlank()
                    || row.currency() == null || row.currency().isBlank()) {
                problem = "missing account or currency identifier";
            } else if (!SourceEconomyPlugin.get().currencies().exists(row.currency())) {
                problem = "unknown currency identifier";
            } else {
                try {
                    if ("PLAYER".equals(row.ownerType())
                            && !java.util.UUID.fromString(row.ownerId()).toString().equals(row.ownerId())) {
                        problem = "non-canonical player UUID";
                    }
                } catch (RuntimeException invalidOwner) {
                    problem = "invalid player UUID";
                }
                try {
                    BigDecimal amount = new BigDecimal(row.amount());
                    if (problem == null && !"SYSTEM".equals(row.ownerType()) && amount.signum() < 0) {
                        problem = "negative non-system balance";
                    }
                } catch (RuntimeException invalidAmount) {
                    problem = "unreadable decimal amount";
                }
            }
            if (problem == null) resolveFinding(tx, key);
            else reportFinding(tx, key, "balance-integrity",
                    "Balance " + row.ownerType() + ":" + row.ownerId() + " / " + row.currency()
                            + " has " + problem + "; no automatic correction was made.", now);
        }
    }

    /**
     * Compares the exact decimal company ledger total with the authoritative balance.
     * This is read-only: historical mismatches are reported, never silently repaired.
     */
    private static void auditCompanyLedger(Tx tx, long now) throws SQLException {
        List<CompanyAccount> companies = Sql.list(tx,
                "SELECT c.id,c.currency,COALESCE(b.amount,'0') FROM companies c "
                        + "LEFT JOIN balances b ON b.owner_type='COMPANY' AND b.owner_id=c.id AND b.currency=c.currency "
                        + "ORDER BY c.id",
                rs -> new CompanyAccount(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (CompanyAccount company : companies) {
            BigDecimal ledgerTotal = BigDecimal.ZERO;
            boolean valid = true;
            for (String amount : Sql.list(tx, "SELECT amount FROM company_ledger WHERE company=? ORDER BY id",
                    rs -> rs.getString(1), company.company())) {
                try {
                    ledgerTotal = ledgerTotal.add(new BigDecimal(amount));
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            String key = "company-ledger-balance:" + company.company();
            if (!valid) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable company-ledger amount; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal actual = new BigDecimal(company.balance());
                if (ledgerTotal.compareTo(actual) == 0) {
                    resolveFinding(tx, key);
                } else {
                    reportFinding(tx, key, "company-ledger-balance",
                            "Company " + company.company() + " ledger total=" + ledgerTotal.toPlainString()
                                    + ", account balance=" + actual.toPlainString()
                                    + ". No money or ledger rows were modified.", now);
                }
            } catch (RuntimeException invalidBalance) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable account balance; no automatic repair was attempted.", now);
            }
        }
    }

    /** Reconciles each product's remaining cost basis against its immutable movement journal. */
    private static void auditCompanyInventory(Tx tx, long now) throws SQLException {
        List<ProductInventory> products = Sql.list(tx,
                "SELECT id,company,kind,stock,stock_cost,stock_cost_known FROM company_products ORDER BY id",
                rs -> new ProductInventory(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5), rs.getInt(6) == 1));
        for (ProductInventory product : products) {
            String key = "company-inventory-cost:" + product.productId();
            BigDecimal journalTotal = BigDecimal.ZERO;
            long journalStock = 0;
            boolean valid = true;
            for (InventoryMovement movement : Sql.list(tx,
                    "SELECT kind,quantity,total_cost FROM company_inventory_ledger WHERE product_id=? ORDER BY id",
                    rs -> new InventoryMovement(rs.getString(1), rs.getInt(2), rs.getString(3)),
                    product.productId())) {
                try {
                    BigDecimal movementCost = new BigDecimal(movement.totalCost());
                    if (("PURCHASE".equals(movement.kind()) || "CONTRIBUTION".equals(movement.kind())
                            || "PRODUCTION".equals(movement.kind())) && movementCost.signum() < 0
                            || ("COGS".equals(movement.kind()) || "TRANSFER_OUT".equals(movement.kind()))
                            && movementCost.signum() > 0) {
                        throw new IllegalArgumentException("inventory movement has an invalid cost sign");
                    }
                    journalTotal = journalTotal.add(movementCost);
                    journalStock += switch (movement.kind()) {
                        case "PURCHASE", "CONTRIBUTION", "PRODUCTION" -> movement.quantity();
                        case "COGS", "TRANSFER_OUT" -> -((long) movement.quantity());
                        default -> throw new IllegalArgumentException("unknown inventory movement");
                    };
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable inventory movement; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal stored = new BigDecimal(product.stockCost());
                boolean costMismatch = product.costKnown()
                        ? stored.signum() < 0 || journalTotal.compareTo(stored) != 0
                        : stored.signum() != 0 || journalTotal.signum() != 0;
                boolean stockMismatch = "PRODUCT".equals(product.kind())
                        && (product.stock() < 0 || journalStock != product.stock());
                if (costMismatch || stockMismatch) {
                    reportFinding(tx, key, "company-inventory-cost",
                            "Product " + product.productId() + " in company " + product.company()
                                    + " stored stock/cost=" + product.stock() + "/"
                                    + (product.costKnown() ? stored.toPlainString() : "UNKNOWN")
                                    + ", movement journal stock/cost=" + journalStock + "/" + journalTotal.toPlainString()
                                    + ". No stock or cost basis was modified.", now);
                } else {
                    resolveFinding(tx, key);
                }
            } catch (RuntimeException invalidCost) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable stored inventory cost; no automatic repair was attempted.", now);
            }
        }
    }

    private static void auditOrphansCore(Tx tx, long now) throws SQLException {
        auditRelation(tx, "auction_active_bid_state", "Active auctions with an inconsistent bidder/price pair",
                "SELECT COUNT(*) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + ")))",
                "SELECT CAST(id AS TEXT) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + "))) "
                        + "ORDER BY id LIMIT 8", now);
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
                "SELECT CONCAT(c.market,'/',c.id) FROM market_categories c LEFT JOIN markets m ON m.id=c.market "
                        + "WHERE m.id IS NULL ORDER BY c.market,c.id LIMIT 8", now);
        auditRelation(tx, "trader_uses_offer", "Trader usage records without an offer",
                "SELECT COUNT(*) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id WHERE o.id IS NULL",
                "SELECT CAST(u.offer_id AS TEXT) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id "
                        + "WHERE o.id IS NULL ORDER BY u.offer_id LIMIT 8", now);
        auditRelation(tx, "balances_company_account", "Company balances without a company",
                "SELECT COUNT(*) FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_bank_account", "Bank balances without a bank account",
                "SELECT COUNT(*) FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_unknown_escrow", "Balances assigned to an unknown escrow account",
                "SELECT COUNT(*) FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS')",
                "SELECT owner_id FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS') "
                        + "ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_treasury_owner", "Balances with an invalid Treasury account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main'",
                "SELECT owner_id FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_system_owner", "Balances with an invalid system account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server'",
                "SELECT owner_id FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "bank_members_account", "Bank members without an account",
                "SELECT COUNT(*) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account WHERE a.id IS NULL",
                "SELECT CONCAT(m.account,'/',m.uuid) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account "
                        + "WHERE a.id IS NULL ORDER BY m.account,m.uuid LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_account", "Bank interest runs without an account",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account WHERE a.id IS NULL",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account "
                        + "WHERE a.id IS NULL ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_invalid", "Invalid bank interest payout receipts",
                "SELECT COUNT(*) FROM bank_interest_runs WHERE period_key<0 OR " + invalidPositiveDecimal(tx, "amount") + " "
                        + "OR operation_id IS NULL OR trim(operation_id)=''",
                "SELECT CONCAT(account,'/',period_key) FROM bank_interest_runs WHERE period_key<0 "
                        + "OR " + invalidPositiveDecimal(tx, "amount") + " OR operation_id IS NULL OR trim(operation_id)='' "
                        + "ORDER BY account,period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_invalid", "Invalid durable company service deliveries",
                "SELECT COUNT(*) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 OR next_attempt<0 "
                        + "OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED')",
                "SELECT CAST(id AS TEXT) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 "
                        + "OR next_attempt<0 OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED') "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_operation", "Company service deliveries without an operation receipt",
                "SELECT COUNT(*) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL ORDER BY d.id LIMIT 8", now);
    }

    private static void auditCompanyMarketRelations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "trader_bindings_trader", "NPC bindings without a trader",
                "SELECT COUNT(*) FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader WHERE t.id IS NULL",
                "SELECT b.npc_key FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader "
                        + "WHERE t.id IS NULL ORDER BY b.npc_key LIMIT 8", now);
        auditRelation(tx, "trader_offers_trader", "Trader offers without a trader",
                "SELECT COUNT(*) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader WHERE t.id IS NULL",
                "SELECT CAST(o.id AS TEXT) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader "
                        + "WHERE t.id IS NULL ORDER BY o.id LIMIT 8", now);
        auditRelation(tx, "company_members_company", "Company members without a company",
                "SELECT COUNT(*) FROM company_members m LEFT JOIN companies c ON c.id=m.company WHERE c.id IS NULL",
                "SELECT CONCAT(m.company,'/',m.uuid) FROM company_members m LEFT JOIN companies c ON c.id=m.company "
                        + "WHERE c.id IS NULL ORDER BY m.company,m.uuid LIMIT 8", now);
        auditRelation(tx, "company_products_company", "Company products without a company",
                "SELECT COUNT(*) FROM company_products p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM company_products p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "company_products_negative_stock", "Company products with negative stock",
                "SELECT COUNT(*) FROM company_products WHERE kind='PRODUCT' AND stock<0",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE kind='PRODUCT' AND stock<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_products_stock_cost_known_invalid", "Company products with an invalid stock-cost certainty flag",
                "SELECT COUNT(*) FROM company_products WHERE stock_cost_known NOT IN (0,1)",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE stock_cost_known NOT IN (0,1) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_product", "Inventory movements without a product",
                "SELECT COUNT(*) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id WHERE p.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id "
                        + "WHERE p.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_negative_quantity", "Inventory movements with negative quantities",
                "SELECT COUNT(*) FROM company_inventory_ledger WHERE quantity<0",
                "SELECT CAST(id AS TEXT) FROM company_inventory_ledger WHERE quantity<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_ledger_company", "Company ledger rows without a company",
                "SELECT COUNT(*) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company WHERE c.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company "
                        + "WHERE c.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "holdings_company", "Share holdings without a company",
                "SELECT COUNT(*) FROM holdings h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT CONCAT(h.owner,'/',h.company) FROM holdings h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company,h.owner LIMIT 8", now);
        auditRelation(tx, "stock_trades_company", "Stock trades without a company",
                "SELECT COUNT(*) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company WHERE c.id IS NULL",
                "SELECT CAST(t.id AS TEXT) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company "
                        + "WHERE c.id IS NULL ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "stock_history_company", "Stock history without a company",
                "SELECT COUNT(*) FROM stock_history h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT h.company FROM stock_history h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company LIMIT 8", now);
        auditRelation(tx, "dividends_company", "Dividend records without a company",
                "SELECT COUNT(*) FROM dividends d LEFT JOIN companies c ON c.id=d.company WHERE c.id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM dividends d LEFT JOIN companies c ON c.id=d.company "
                        + "WHERE c.id IS NULL ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "payroll_log_company", "Payroll records without a company",
                "SELECT COUNT(*) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "reward_cooldowns_reward", "Reward cooldowns without a reward",
                "SELECT COUNT(*) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id WHERE r.id IS NULL",
                "SELECT CAST(c.reward_id AS TEXT) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id "
                        + "WHERE r.id IS NULL ORDER BY c.reward_id LIMIT 8", now);
        auditRelation(tx, "treasury_votes_project", "Treasury votes without a project",
                "SELECT COUNT(*) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id WHERE p.id IS NULL",
                "SELECT CAST(v.project_id AS TEXT) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id "
                        + "WHERE p.id IS NULL ORDER BY v.project_id LIMIT 8", now);
        auditRelation(tx, "subsidies_budget", "Subsidies with missing budget references",
                "SELECT COUNT(*) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL",
                "SELECT CAST(s.id AS TEXT) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL ORDER BY s.id LIMIT 8", now);
    }

    private static void auditMailboxAndOperations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "mailbox_quarantine_pending_state", "Mailbox quarantine receipts inconsistent with retained payload state",
                "SELECT COUNT(*) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED')",
                "SELECT CAST(q.id AS TEXT) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED') "
                        + "ORDER BY q.id LIMIT 8", now);
        auditRelation(tx, "pending_items_quarantine_receipt", "Quarantined mailbox rows without an open or replacement receipt",
                "SELECT COUNT(*) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED'))",
                "SELECT CAST(p.id AS TEXT) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED')) "
                        + "ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "mailbox_quarantine_open", "Mailbox payloads awaiting manual recovery",
                "SELECT COUNT(*) FROM mailbox_quarantine WHERE status='OPEN'",
                "SELECT CAST(id AS TEXT) FROM mailbox_quarantine WHERE status='OPEN' ORDER BY detected_at LIMIT 8", now);
        auditRelation(tx, "economic_operations_pending", "Economic operation receipts left pending",
                "SELECT COUNT(*) FROM economic_operations WHERE state='PENDING'",
                "SELECT operation_id FROM economic_operations WHERE state='PENDING' ORDER BY created LIMIT 8", now);
        auditRelation(tx, "economic_operations_invalid", "Economic operation receipts with invalid identity or state",
                "SELECT COUNT(*) FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0)",
                "SELECT operation_id FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0) ORDER BY created LIMIT 8", now);
        auditRelation(tx, "transactions_operation_receipt", "Ledger transactions without a committed operation receipt",
                "SELECT COUNT(*) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED')",
                "SELECT CAST(t.id AS TEXT) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED') "
                        + "ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "bank_interest_operation_receipt", "Bank interest payouts without a committed operation receipt",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED'",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r "
                        + "LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED' "
                        + "ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_uncommitted_operation", "Company service deliveries linked to incomplete operations",
                "SELECT COUNT(*) FROM company_service_deliveries d JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED'",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d "
                        + "JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED' ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "pending_items_invalid_claim", "Mailbox rows with invalid delivery claim state",
                "SELECT COUNT(*) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0))",
                "SELECT CAST(id AS TEXT) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0)) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "item_operations_invalid", "Item operation receipts with invalid inventory markers",
                "SELECT COUNT(*) FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED')",
                "SELECT operation_id FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED') "
                        + "ORDER BY created LIMIT 8", now);
        auditShareSupply(tx, now);
        resolveFinding(tx, "orphan:stock_sell_reservations_invalid");
        auditRelation(tx, "stock_open_orders_invalid", "Open stock orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "bazaar_open_orders_invalid", "Open Bazaar orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "stock_negative_holdings", "Negative share holdings",
                "SELECT COUNT(*) FROM holdings WHERE shares<0",
                "SELECT CONCAT(owner,'/',company) FROM holdings WHERE shares<0 ORDER BY company,owner LIMIT 8", now);
        auditRelation(tx, "stock_negative_company_supply", "Companies with negative issued or IPO share counts",
                "SELECT COUNT(*) FROM companies WHERE total_shares<0 OR ipo_remaining<0",
                "SELECT id FROM companies WHERE total_shares<0 OR ipo_remaining<0 ORDER BY id LIMIT 8", now);
    }

    /**
     * Share supply must be represented by player holdings, shares committed to
     * open SELL orders, and unsold IPO inventory. The audit is read-only.
     */
    private static void auditShareSupply(Tx tx, long now) throws SQLException {
        List<ShareSupply> rows = Sql.list(tx,
                "SELECT c.id,c.total_shares,c.ipo_remaining,"
                        + "COALESCE((SELECT SUM(h.shares) FROM holdings h WHERE h.company=c.id),0),"
                        + "COALESCE((SELECT SUM(o.amount-o.filled) FROM stock_orders o "
                        + "WHERE o.product=c.id AND o.state='OPEN' AND o.side='SELL' "
                        + "AND o.amount>0 AND o.filled>=0 AND o.amount>o.filled),0) "
                        + "FROM companies c ORDER BY c.id",
                rs -> new ShareSupply(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)));
        for (ShareSupply row : rows) {
            String key = "stock-share-supply:" + row.company();
            long represented = row.ipoRemaining() + row.holdings() + row.openSellOrders();
            if (row.total() == represented && row.total() >= 0 && row.ipoRemaining() >= 0
                    && row.holdings() >= 0 && row.openSellOrders() >= 0) {
                resolveFinding(tx, key);
                continue;
            }
            String detail = "Company " + row.company() + ": issued=" + row.total()
                    + ", holdings=" + row.holdings() + ", open SELL reservations=" + row.openSellOrders()
                    + ", unsold IPO=" + row.ipoRemaining() + ", represented=" + represented
                    + ". No shares were created, deleted, or reassigned.";
            reportFinding(tx, key, "stock-share-supply", detail, now);
        }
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
        Sql.execUpsert(tx, "INSERT INTO economy_integrity_findings(finding_key,relationship,detail,first_seen,last_seen,resolved_at) "
                        + "VALUES(?,?,?,?,?,NULL)", "finding_key",
                new String[]{"relationship","detail","last_seen","resolved_at"},
                key, relationship, detail, now, now);
        if (notify) Alerts.raise(tx, "WARN", "data-integrity", detail);
    }

    private static void resolveFinding(Tx tx, String key) throws SQLException {
        Sql.exec(tx, "UPDATE economy_integrity_findings SET resolved_at=? WHERE finding_key=? AND resolved_at IS NULL",
                System.currentTimeMillis(), key);
    }
}
 OR "
                    + "CAST(" + expression + " AS DECIMAL(65,30))<=0)";
            case POSTGRESQL -> "(" + expression + " !~ '^[0-9]+([.][0-9]+)?
    /** Run one minute after startup, then hourly; the queries are bounded to active reservations. */
    public static void start(SourceEconomyPlugin plugin) {
        plugin.track(Tasks.timer(1_200L, 72_000L, () -> audit(plugin)));
    }

    private static void audit(SourceEconomyPlugin plugin) {
        if (!plugin.isEnabled() || !RUNNING.compareAndSet(false, true)) return;
        long now = System.currentTimeMillis();
        // Each reconciliation family is a separate low-priority transaction. Economic
        // writes can run between audit batches instead of waiting behind one long scan.
        CompletableFuture<Void> work = CompletableFuture.completedFuture(null)
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditEscrow(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditBalances(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyLedger(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyInventory(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditOrphansCore(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyMarketRelations(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditMailboxAndOperations(tx, now); return null; }));
        work.whenComplete((ignored, error) -> {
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
                resolveFinding(tx, "escrow-invalid-balance:" + row.account() + ":" + row.currency());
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
            Sql.execUpsert(tx, "INSERT INTO escrow_audit_findings(account,currency,expected,actual,delta,first_seen,last_seen,active) "
                            + "VALUES(?,?,?,?,?,?,?,1)", "account,currency",
                    new String[]{"expected","actual","delta","last_seen","active"},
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

    /** Detects malformed or negative non-system balances without changing any account. */
    private static void auditBalances(Tx tx, long now) throws SQLException {
        Set<String> validTypes = Set.of("PLAYER", "BANK", "COMPANY", "TREASURY", "ESCROW", "SYSTEM");
        for (BalanceRow row : Sql.list(tx,
                "SELECT owner_type,owner_id,currency,amount FROM balances ORDER BY owner_type,owner_id,currency",
                rs -> new BalanceRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))) {
            String key = "balance-invalid:" + row.ownerType() + ":" + row.ownerId() + ":" + row.currency();
            String problem = null;
            if (row.ownerType() == null || !validTypes.contains(row.ownerType())) {
                problem = "unknown owner type";
            } else if (row.ownerId() == null || row.ownerId().isBlank()
                    || row.currency() == null || row.currency().isBlank()) {
                problem = "missing account or currency identifier";
            } else if (!SourceEconomyPlugin.get().currencies().exists(row.currency())) {
                problem = "unknown currency identifier";
            } else {
                try {
                    if ("PLAYER".equals(row.ownerType())
                            && !java.util.UUID.fromString(row.ownerId()).toString().equals(row.ownerId())) {
                        problem = "non-canonical player UUID";
                    }
                } catch (RuntimeException invalidOwner) {
                    problem = "invalid player UUID";
                }
                try {
                    BigDecimal amount = new BigDecimal(row.amount());
                    if (problem == null && !"SYSTEM".equals(row.ownerType()) && amount.signum() < 0) {
                        problem = "negative non-system balance";
                    }
                } catch (RuntimeException invalidAmount) {
                    problem = "unreadable decimal amount";
                }
            }
            if (problem == null) resolveFinding(tx, key);
            else reportFinding(tx, key, "balance-integrity",
                    "Balance " + row.ownerType() + ":" + row.ownerId() + " / " + row.currency()
                            + " has " + problem + "; no automatic correction was made.", now);
        }
    }

    /**
     * Compares the exact decimal company ledger total with the authoritative balance.
     * This is read-only: historical mismatches are reported, never silently repaired.
     */
    private static void auditCompanyLedger(Tx tx, long now) throws SQLException {
        List<CompanyAccount> companies = Sql.list(tx,
                "SELECT c.id,c.currency,COALESCE(b.amount,'0') FROM companies c "
                        + "LEFT JOIN balances b ON b.owner_type='COMPANY' AND b.owner_id=c.id AND b.currency=c.currency "
                        + "ORDER BY c.id",
                rs -> new CompanyAccount(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (CompanyAccount company : companies) {
            BigDecimal ledgerTotal = BigDecimal.ZERO;
            boolean valid = true;
            for (String amount : Sql.list(tx, "SELECT amount FROM company_ledger WHERE company=? ORDER BY id",
                    rs -> rs.getString(1), company.company())) {
                try {
                    ledgerTotal = ledgerTotal.add(new BigDecimal(amount));
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            String key = "company-ledger-balance:" + company.company();
            if (!valid) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable company-ledger amount; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal actual = new BigDecimal(company.balance());
                if (ledgerTotal.compareTo(actual) == 0) {
                    resolveFinding(tx, key);
                } else {
                    reportFinding(tx, key, "company-ledger-balance",
                            "Company " + company.company() + " ledger total=" + ledgerTotal.toPlainString()
                                    + ", account balance=" + actual.toPlainString()
                                    + ". No money or ledger rows were modified.", now);
                }
            } catch (RuntimeException invalidBalance) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable account balance; no automatic repair was attempted.", now);
            }
        }
    }

    /** Reconciles each product's remaining cost basis against its immutable movement journal. */
    private static void auditCompanyInventory(Tx tx, long now) throws SQLException {
        List<ProductInventory> products = Sql.list(tx,
                "SELECT id,company,kind,stock,stock_cost,stock_cost_known FROM company_products ORDER BY id",
                rs -> new ProductInventory(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5), rs.getInt(6) == 1));
        for (ProductInventory product : products) {
            String key = "company-inventory-cost:" + product.productId();
            BigDecimal journalTotal = BigDecimal.ZERO;
            long journalStock = 0;
            boolean valid = true;
            for (InventoryMovement movement : Sql.list(tx,
                    "SELECT kind,quantity,total_cost FROM company_inventory_ledger WHERE product_id=? ORDER BY id",
                    rs -> new InventoryMovement(rs.getString(1), rs.getInt(2), rs.getString(3)),
                    product.productId())) {
                try {
                    BigDecimal movementCost = new BigDecimal(movement.totalCost());
                    if (("PURCHASE".equals(movement.kind()) || "CONTRIBUTION".equals(movement.kind())
                            || "PRODUCTION".equals(movement.kind())) && movementCost.signum() < 0
                            || ("COGS".equals(movement.kind()) || "TRANSFER_OUT".equals(movement.kind()))
                            && movementCost.signum() > 0) {
                        throw new IllegalArgumentException("inventory movement has an invalid cost sign");
                    }
                    journalTotal = journalTotal.add(movementCost);
                    journalStock += switch (movement.kind()) {
                        case "PURCHASE", "CONTRIBUTION", "PRODUCTION" -> movement.quantity();
                        case "COGS", "TRANSFER_OUT" -> -((long) movement.quantity());
                        default -> throw new IllegalArgumentException("unknown inventory movement");
                    };
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable inventory movement; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal stored = new BigDecimal(product.stockCost());
                boolean costMismatch = product.costKnown()
                        ? stored.signum() < 0 || journalTotal.compareTo(stored) != 0
                        : stored.signum() != 0 || journalTotal.signum() != 0;
                boolean stockMismatch = "PRODUCT".equals(product.kind())
                        && (product.stock() < 0 || journalStock != product.stock());
                if (costMismatch || stockMismatch) {
                    reportFinding(tx, key, "company-inventory-cost",
                            "Product " + product.productId() + " in company " + product.company()
                                    + " stored stock/cost=" + product.stock() + "/"
                                    + (product.costKnown() ? stored.toPlainString() : "UNKNOWN")
                                    + ", movement journal stock/cost=" + journalStock + "/" + journalTotal.toPlainString()
                                    + ". No stock or cost basis was modified.", now);
                } else {
                    resolveFinding(tx, key);
                }
            } catch (RuntimeException invalidCost) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable stored inventory cost; no automatic repair was attempted.", now);
            }
        }
    }

    private static void auditOrphansCore(Tx tx, long now) throws SQLException {
        auditRelation(tx, "auction_active_bid_state", "Active auctions with an inconsistent bidder/price pair",
                "SELECT COUNT(*) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + ")))",
                "SELECT CAST(id AS TEXT) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + "))) "
                        + "ORDER BY id LIMIT 8", now);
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
                "SELECT CONCAT(c.market,'/',c.id) FROM market_categories c LEFT JOIN markets m ON m.id=c.market "
                        + "WHERE m.id IS NULL ORDER BY c.market,c.id LIMIT 8", now);
        auditRelation(tx, "trader_uses_offer", "Trader usage records without an offer",
                "SELECT COUNT(*) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id WHERE o.id IS NULL",
                "SELECT CAST(u.offer_id AS TEXT) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id "
                        + "WHERE o.id IS NULL ORDER BY u.offer_id LIMIT 8", now);
        auditRelation(tx, "balances_company_account", "Company balances without a company",
                "SELECT COUNT(*) FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_bank_account", "Bank balances without a bank account",
                "SELECT COUNT(*) FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_unknown_escrow", "Balances assigned to an unknown escrow account",
                "SELECT COUNT(*) FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS')",
                "SELECT owner_id FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS') "
                        + "ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_treasury_owner", "Balances with an invalid Treasury account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main'",
                "SELECT owner_id FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_system_owner", "Balances with an invalid system account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server'",
                "SELECT owner_id FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "bank_members_account", "Bank members without an account",
                "SELECT COUNT(*) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account WHERE a.id IS NULL",
                "SELECT CONCAT(m.account,'/',m.uuid) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account "
                        + "WHERE a.id IS NULL ORDER BY m.account,m.uuid LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_account", "Bank interest runs without an account",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account WHERE a.id IS NULL",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account "
                        + "WHERE a.id IS NULL ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_invalid", "Invalid bank interest payout receipts",
                "SELECT COUNT(*) FROM bank_interest_runs WHERE period_key<0 OR " + invalidPositiveDecimal(tx, "amount") + " "
                        + "OR operation_id IS NULL OR trim(operation_id)=''",
                "SELECT CONCAT(account,'/',period_key) FROM bank_interest_runs WHERE period_key<0 "
                        + "OR " + invalidPositiveDecimal(tx, "amount") + " OR operation_id IS NULL OR trim(operation_id)='' "
                        + "ORDER BY account,period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_invalid", "Invalid durable company service deliveries",
                "SELECT COUNT(*) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 OR next_attempt<0 "
                        + "OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED')",
                "SELECT CAST(id AS TEXT) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 "
                        + "OR next_attempt<0 OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED') "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_operation", "Company service deliveries without an operation receipt",
                "SELECT COUNT(*) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL ORDER BY d.id LIMIT 8", now);
    }

    private static void auditCompanyMarketRelations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "trader_bindings_trader", "NPC bindings without a trader",
                "SELECT COUNT(*) FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader WHERE t.id IS NULL",
                "SELECT b.npc_key FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader "
                        + "WHERE t.id IS NULL ORDER BY b.npc_key LIMIT 8", now);
        auditRelation(tx, "trader_offers_trader", "Trader offers without a trader",
                "SELECT COUNT(*) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader WHERE t.id IS NULL",
                "SELECT CAST(o.id AS TEXT) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader "
                        + "WHERE t.id IS NULL ORDER BY o.id LIMIT 8", now);
        auditRelation(tx, "company_members_company", "Company members without a company",
                "SELECT COUNT(*) FROM company_members m LEFT JOIN companies c ON c.id=m.company WHERE c.id IS NULL",
                "SELECT CONCAT(m.company,'/',m.uuid) FROM company_members m LEFT JOIN companies c ON c.id=m.company "
                        + "WHERE c.id IS NULL ORDER BY m.company,m.uuid LIMIT 8", now);
        auditRelation(tx, "company_products_company", "Company products without a company",
                "SELECT COUNT(*) FROM company_products p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM company_products p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "company_products_negative_stock", "Company products with negative stock",
                "SELECT COUNT(*) FROM company_products WHERE kind='PRODUCT' AND stock<0",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE kind='PRODUCT' AND stock<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_products_stock_cost_known_invalid", "Company products with an invalid stock-cost certainty flag",
                "SELECT COUNT(*) FROM company_products WHERE stock_cost_known NOT IN (0,1)",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE stock_cost_known NOT IN (0,1) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_product", "Inventory movements without a product",
                "SELECT COUNT(*) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id WHERE p.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id "
                        + "WHERE p.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_negative_quantity", "Inventory movements with negative quantities",
                "SELECT COUNT(*) FROM company_inventory_ledger WHERE quantity<0",
                "SELECT CAST(id AS TEXT) FROM company_inventory_ledger WHERE quantity<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_ledger_company", "Company ledger rows without a company",
                "SELECT COUNT(*) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company WHERE c.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company "
                        + "WHERE c.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "holdings_company", "Share holdings without a company",
                "SELECT COUNT(*) FROM holdings h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT CONCAT(h.owner,'/',h.company) FROM holdings h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company,h.owner LIMIT 8", now);
        auditRelation(tx, "stock_trades_company", "Stock trades without a company",
                "SELECT COUNT(*) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company WHERE c.id IS NULL",
                "SELECT CAST(t.id AS TEXT) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company "
                        + "WHERE c.id IS NULL ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "stock_history_company", "Stock history without a company",
                "SELECT COUNT(*) FROM stock_history h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT h.company FROM stock_history h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company LIMIT 8", now);
        auditRelation(tx, "dividends_company", "Dividend records without a company",
                "SELECT COUNT(*) FROM dividends d LEFT JOIN companies c ON c.id=d.company WHERE c.id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM dividends d LEFT JOIN companies c ON c.id=d.company "
                        + "WHERE c.id IS NULL ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "payroll_log_company", "Payroll records without a company",
                "SELECT COUNT(*) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "reward_cooldowns_reward", "Reward cooldowns without a reward",
                "SELECT COUNT(*) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id WHERE r.id IS NULL",
                "SELECT CAST(c.reward_id AS TEXT) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id "
                        + "WHERE r.id IS NULL ORDER BY c.reward_id LIMIT 8", now);
        auditRelation(tx, "treasury_votes_project", "Treasury votes without a project",
                "SELECT COUNT(*) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id WHERE p.id IS NULL",
                "SELECT CAST(v.project_id AS TEXT) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id "
                        + "WHERE p.id IS NULL ORDER BY v.project_id LIMIT 8", now);
        auditRelation(tx, "subsidies_budget", "Subsidies with missing budget references",
                "SELECT COUNT(*) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL",
                "SELECT CAST(s.id AS TEXT) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL ORDER BY s.id LIMIT 8", now);
    }

    private static void auditMailboxAndOperations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "mailbox_quarantine_pending_state", "Mailbox quarantine receipts inconsistent with retained payload state",
                "SELECT COUNT(*) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED')",
                "SELECT CAST(q.id AS TEXT) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED') "
                        + "ORDER BY q.id LIMIT 8", now);
        auditRelation(tx, "pending_items_quarantine_receipt", "Quarantined mailbox rows without an open or replacement receipt",
                "SELECT COUNT(*) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED'))",
                "SELECT CAST(p.id AS TEXT) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED')) "
                        + "ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "mailbox_quarantine_open", "Mailbox payloads awaiting manual recovery",
                "SELECT COUNT(*) FROM mailbox_quarantine WHERE status='OPEN'",
                "SELECT CAST(id AS TEXT) FROM mailbox_quarantine WHERE status='OPEN' ORDER BY detected_at LIMIT 8", now);
        auditRelation(tx, "economic_operations_pending", "Economic operation receipts left pending",
                "SELECT COUNT(*) FROM economic_operations WHERE state='PENDING'",
                "SELECT operation_id FROM economic_operations WHERE state='PENDING' ORDER BY created LIMIT 8", now);
        auditRelation(tx, "economic_operations_invalid", "Economic operation receipts with invalid identity or state",
                "SELECT COUNT(*) FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0)",
                "SELECT operation_id FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0) ORDER BY created LIMIT 8", now);
        auditRelation(tx, "transactions_operation_receipt", "Ledger transactions without a committed operation receipt",
                "SELECT COUNT(*) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED')",
                "SELECT CAST(t.id AS TEXT) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED') "
                        + "ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "bank_interest_operation_receipt", "Bank interest payouts without a committed operation receipt",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED'",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r "
                        + "LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED' "
                        + "ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_uncommitted_operation", "Company service deliveries linked to incomplete operations",
                "SELECT COUNT(*) FROM company_service_deliveries d JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED'",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d "
                        + "JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED' ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "pending_items_invalid_claim", "Mailbox rows with invalid delivery claim state",
                "SELECT COUNT(*) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0))",
                "SELECT CAST(id AS TEXT) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0)) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "item_operations_invalid", "Item operation receipts with invalid inventory markers",
                "SELECT COUNT(*) FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED')",
                "SELECT operation_id FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED') "
                        + "ORDER BY created LIMIT 8", now);
        auditShareSupply(tx, now);
        resolveFinding(tx, "orphan:stock_sell_reservations_invalid");
        auditRelation(tx, "stock_open_orders_invalid", "Open stock orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "bazaar_open_orders_invalid", "Open Bazaar orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "stock_negative_holdings", "Negative share holdings",
                "SELECT COUNT(*) FROM holdings WHERE shares<0",
                "SELECT CONCAT(owner,'/',company) FROM holdings WHERE shares<0 ORDER BY company,owner LIMIT 8", now);
        auditRelation(tx, "stock_negative_company_supply", "Companies with negative issued or IPO share counts",
                "SELECT COUNT(*) FROM companies WHERE total_shares<0 OR ipo_remaining<0",
                "SELECT id FROM companies WHERE total_shares<0 OR ipo_remaining<0 ORDER BY id LIMIT 8", now);
    }

    /**
     * Share supply must be represented by player holdings, shares committed to
     * open SELL orders, and unsold IPO inventory. The audit is read-only.
     */
    private static void auditShareSupply(Tx tx, long now) throws SQLException {
        List<ShareSupply> rows = Sql.list(tx,
                "SELECT c.id,c.total_shares,c.ipo_remaining,"
                        + "COALESCE((SELECT SUM(h.shares) FROM holdings h WHERE h.company=c.id),0),"
                        + "COALESCE((SELECT SUM(o.amount-o.filled) FROM stock_orders o "
                        + "WHERE o.product=c.id AND o.state='OPEN' AND o.side='SELL' "
                        + "AND o.amount>0 AND o.filled>=0 AND o.amount>o.filled),0) "
                        + "FROM companies c ORDER BY c.id",
                rs -> new ShareSupply(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)));
        for (ShareSupply row : rows) {
            String key = "stock-share-supply:" + row.company();
            long represented = row.ipoRemaining() + row.holdings() + row.openSellOrders();
            if (row.total() == represented && row.total() >= 0 && row.ipoRemaining() >= 0
                    && row.holdings() >= 0 && row.openSellOrders() >= 0) {
                resolveFinding(tx, key);
                continue;
            }
            String detail = "Company " + row.company() + ": issued=" + row.total()
                    + ", holdings=" + row.holdings() + ", open SELL reservations=" + row.openSellOrders()
                    + ", unsold IPO=" + row.ipoRemaining() + ", represented=" + represented
                    + ". No shares were created, deleted, or reassigned.";
            reportFinding(tx, key, "stock-share-supply", detail, now);
        }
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
        Sql.execUpsert(tx, "INSERT INTO economy_integrity_findings(finding_key,relationship,detail,first_seen,last_seen,resolved_at) "
                        + "VALUES(?,?,?,?,?,NULL)", "finding_key",
                new String[]{"relationship","detail","last_seen","resolved_at"},
                key, relationship, detail, now, now);
        if (notify) Alerts.raise(tx, "WARN", "data-integrity", detail);
    }

    private static void resolveFinding(Tx tx, String key) throws SQLException {
        Sql.exec(tx, "UPDATE economy_integrity_findings SET resolved_at=? WHERE finding_key=? AND resolved_at IS NULL",
                System.currentTimeMillis(), key);
    }
}
 OR "
                    + "CASE WHEN " + expression + " ~ '^[0-9]+([.][0-9]+)?
    /** Run one minute after startup, then hourly; the queries are bounded to active reservations. */
    public static void start(SourceEconomyPlugin plugin) {
        plugin.track(Tasks.timer(1_200L, 72_000L, () -> audit(plugin)));
    }

    private static void audit(SourceEconomyPlugin plugin) {
        if (!plugin.isEnabled() || !RUNNING.compareAndSet(false, true)) return;
        long now = System.currentTimeMillis();
        // Each reconciliation family is a separate low-priority transaction. Economic
        // writes can run between audit batches instead of waiting behind one long scan.
        CompletableFuture<Void> work = CompletableFuture.completedFuture(null)
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditEscrow(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditBalances(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyLedger(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyInventory(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditOrphansCore(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyMarketRelations(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditMailboxAndOperations(tx, now); return null; }));
        work.whenComplete((ignored, error) -> {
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
                resolveFinding(tx, "escrow-invalid-balance:" + row.account() + ":" + row.currency());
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
            Sql.execUpsert(tx, "INSERT INTO escrow_audit_findings(account,currency,expected,actual,delta,first_seen,last_seen,active) "
                            + "VALUES(?,?,?,?,?,?,?,1)", "account,currency",
                    new String[]{"expected","actual","delta","last_seen","active"},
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

    /** Detects malformed or negative non-system balances without changing any account. */
    private static void auditBalances(Tx tx, long now) throws SQLException {
        Set<String> validTypes = Set.of("PLAYER", "BANK", "COMPANY", "TREASURY", "ESCROW", "SYSTEM");
        for (BalanceRow row : Sql.list(tx,
                "SELECT owner_type,owner_id,currency,amount FROM balances ORDER BY owner_type,owner_id,currency",
                rs -> new BalanceRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))) {
            String key = "balance-invalid:" + row.ownerType() + ":" + row.ownerId() + ":" + row.currency();
            String problem = null;
            if (row.ownerType() == null || !validTypes.contains(row.ownerType())) {
                problem = "unknown owner type";
            } else if (row.ownerId() == null || row.ownerId().isBlank()
                    || row.currency() == null || row.currency().isBlank()) {
                problem = "missing account or currency identifier";
            } else if (!SourceEconomyPlugin.get().currencies().exists(row.currency())) {
                problem = "unknown currency identifier";
            } else {
                try {
                    if ("PLAYER".equals(row.ownerType())
                            && !java.util.UUID.fromString(row.ownerId()).toString().equals(row.ownerId())) {
                        problem = "non-canonical player UUID";
                    }
                } catch (RuntimeException invalidOwner) {
                    problem = "invalid player UUID";
                }
                try {
                    BigDecimal amount = new BigDecimal(row.amount());
                    if (problem == null && !"SYSTEM".equals(row.ownerType()) && amount.signum() < 0) {
                        problem = "negative non-system balance";
                    }
                } catch (RuntimeException invalidAmount) {
                    problem = "unreadable decimal amount";
                }
            }
            if (problem == null) resolveFinding(tx, key);
            else reportFinding(tx, key, "balance-integrity",
                    "Balance " + row.ownerType() + ":" + row.ownerId() + " / " + row.currency()
                            + " has " + problem + "; no automatic correction was made.", now);
        }
    }

    /**
     * Compares the exact decimal company ledger total with the authoritative balance.
     * This is read-only: historical mismatches are reported, never silently repaired.
     */
    private static void auditCompanyLedger(Tx tx, long now) throws SQLException {
        List<CompanyAccount> companies = Sql.list(tx,
                "SELECT c.id,c.currency,COALESCE(b.amount,'0') FROM companies c "
                        + "LEFT JOIN balances b ON b.owner_type='COMPANY' AND b.owner_id=c.id AND b.currency=c.currency "
                        + "ORDER BY c.id",
                rs -> new CompanyAccount(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (CompanyAccount company : companies) {
            BigDecimal ledgerTotal = BigDecimal.ZERO;
            boolean valid = true;
            for (String amount : Sql.list(tx, "SELECT amount FROM company_ledger WHERE company=? ORDER BY id",
                    rs -> rs.getString(1), company.company())) {
                try {
                    ledgerTotal = ledgerTotal.add(new BigDecimal(amount));
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            String key = "company-ledger-balance:" + company.company();
            if (!valid) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable company-ledger amount; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal actual = new BigDecimal(company.balance());
                if (ledgerTotal.compareTo(actual) == 0) {
                    resolveFinding(tx, key);
                } else {
                    reportFinding(tx, key, "company-ledger-balance",
                            "Company " + company.company() + " ledger total=" + ledgerTotal.toPlainString()
                                    + ", account balance=" + actual.toPlainString()
                                    + ". No money or ledger rows were modified.", now);
                }
            } catch (RuntimeException invalidBalance) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable account balance; no automatic repair was attempted.", now);
            }
        }
    }

    /** Reconciles each product's remaining cost basis against its immutable movement journal. */
    private static void auditCompanyInventory(Tx tx, long now) throws SQLException {
        List<ProductInventory> products = Sql.list(tx,
                "SELECT id,company,kind,stock,stock_cost,stock_cost_known FROM company_products ORDER BY id",
                rs -> new ProductInventory(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5), rs.getInt(6) == 1));
        for (ProductInventory product : products) {
            String key = "company-inventory-cost:" + product.productId();
            BigDecimal journalTotal = BigDecimal.ZERO;
            long journalStock = 0;
            boolean valid = true;
            for (InventoryMovement movement : Sql.list(tx,
                    "SELECT kind,quantity,total_cost FROM company_inventory_ledger WHERE product_id=? ORDER BY id",
                    rs -> new InventoryMovement(rs.getString(1), rs.getInt(2), rs.getString(3)),
                    product.productId())) {
                try {
                    BigDecimal movementCost = new BigDecimal(movement.totalCost());
                    if (("PURCHASE".equals(movement.kind()) || "CONTRIBUTION".equals(movement.kind())
                            || "PRODUCTION".equals(movement.kind())) && movementCost.signum() < 0
                            || ("COGS".equals(movement.kind()) || "TRANSFER_OUT".equals(movement.kind()))
                            && movementCost.signum() > 0) {
                        throw new IllegalArgumentException("inventory movement has an invalid cost sign");
                    }
                    journalTotal = journalTotal.add(movementCost);
                    journalStock += switch (movement.kind()) {
                        case "PURCHASE", "CONTRIBUTION", "PRODUCTION" -> movement.quantity();
                        case "COGS", "TRANSFER_OUT" -> -((long) movement.quantity());
                        default -> throw new IllegalArgumentException("unknown inventory movement");
                    };
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable inventory movement; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal stored = new BigDecimal(product.stockCost());
                boolean costMismatch = product.costKnown()
                        ? stored.signum() < 0 || journalTotal.compareTo(stored) != 0
                        : stored.signum() != 0 || journalTotal.signum() != 0;
                boolean stockMismatch = "PRODUCT".equals(product.kind())
                        && (product.stock() < 0 || journalStock != product.stock());
                if (costMismatch || stockMismatch) {
                    reportFinding(tx, key, "company-inventory-cost",
                            "Product " + product.productId() + " in company " + product.company()
                                    + " stored stock/cost=" + product.stock() + "/"
                                    + (product.costKnown() ? stored.toPlainString() : "UNKNOWN")
                                    + ", movement journal stock/cost=" + journalStock + "/" + journalTotal.toPlainString()
                                    + ". No stock or cost basis was modified.", now);
                } else {
                    resolveFinding(tx, key);
                }
            } catch (RuntimeException invalidCost) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable stored inventory cost; no automatic repair was attempted.", now);
            }
        }
    }

    private static void auditOrphansCore(Tx tx, long now) throws SQLException {
        auditRelation(tx, "auction_active_bid_state", "Active auctions with an inconsistent bidder/price pair",
                "SELECT COUNT(*) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + ")))",
                "SELECT CAST(id AS TEXT) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + "))) "
                        + "ORDER BY id LIMIT 8", now);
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
                "SELECT CONCAT(c.market,'/',c.id) FROM market_categories c LEFT JOIN markets m ON m.id=c.market "
                        + "WHERE m.id IS NULL ORDER BY c.market,c.id LIMIT 8", now);
        auditRelation(tx, "trader_uses_offer", "Trader usage records without an offer",
                "SELECT COUNT(*) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id WHERE o.id IS NULL",
                "SELECT CAST(u.offer_id AS TEXT) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id "
                        + "WHERE o.id IS NULL ORDER BY u.offer_id LIMIT 8", now);
        auditRelation(tx, "balances_company_account", "Company balances without a company",
                "SELECT COUNT(*) FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_bank_account", "Bank balances without a bank account",
                "SELECT COUNT(*) FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_unknown_escrow", "Balances assigned to an unknown escrow account",
                "SELECT COUNT(*) FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS')",
                "SELECT owner_id FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS') "
                        + "ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_treasury_owner", "Balances with an invalid Treasury account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main'",
                "SELECT owner_id FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_system_owner", "Balances with an invalid system account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server'",
                "SELECT owner_id FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "bank_members_account", "Bank members without an account",
                "SELECT COUNT(*) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account WHERE a.id IS NULL",
                "SELECT CONCAT(m.account,'/',m.uuid) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account "
                        + "WHERE a.id IS NULL ORDER BY m.account,m.uuid LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_account", "Bank interest runs without an account",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account WHERE a.id IS NULL",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account "
                        + "WHERE a.id IS NULL ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_invalid", "Invalid bank interest payout receipts",
                "SELECT COUNT(*) FROM bank_interest_runs WHERE period_key<0 OR " + invalidPositiveDecimal(tx, "amount") + " "
                        + "OR operation_id IS NULL OR trim(operation_id)=''",
                "SELECT CONCAT(account,'/',period_key) FROM bank_interest_runs WHERE period_key<0 "
                        + "OR " + invalidPositiveDecimal(tx, "amount") + " OR operation_id IS NULL OR trim(operation_id)='' "
                        + "ORDER BY account,period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_invalid", "Invalid durable company service deliveries",
                "SELECT COUNT(*) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 OR next_attempt<0 "
                        + "OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED')",
                "SELECT CAST(id AS TEXT) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 "
                        + "OR next_attempt<0 OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED') "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_operation", "Company service deliveries without an operation receipt",
                "SELECT COUNT(*) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL ORDER BY d.id LIMIT 8", now);
    }

    private static void auditCompanyMarketRelations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "trader_bindings_trader", "NPC bindings without a trader",
                "SELECT COUNT(*) FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader WHERE t.id IS NULL",
                "SELECT b.npc_key FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader "
                        + "WHERE t.id IS NULL ORDER BY b.npc_key LIMIT 8", now);
        auditRelation(tx, "trader_offers_trader", "Trader offers without a trader",
                "SELECT COUNT(*) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader WHERE t.id IS NULL",
                "SELECT CAST(o.id AS TEXT) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader "
                        + "WHERE t.id IS NULL ORDER BY o.id LIMIT 8", now);
        auditRelation(tx, "company_members_company", "Company members without a company",
                "SELECT COUNT(*) FROM company_members m LEFT JOIN companies c ON c.id=m.company WHERE c.id IS NULL",
                "SELECT CONCAT(m.company,'/',m.uuid) FROM company_members m LEFT JOIN companies c ON c.id=m.company "
                        + "WHERE c.id IS NULL ORDER BY m.company,m.uuid LIMIT 8", now);
        auditRelation(tx, "company_products_company", "Company products without a company",
                "SELECT COUNT(*) FROM company_products p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM company_products p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "company_products_negative_stock", "Company products with negative stock",
                "SELECT COUNT(*) FROM company_products WHERE kind='PRODUCT' AND stock<0",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE kind='PRODUCT' AND stock<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_products_stock_cost_known_invalid", "Company products with an invalid stock-cost certainty flag",
                "SELECT COUNT(*) FROM company_products WHERE stock_cost_known NOT IN (0,1)",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE stock_cost_known NOT IN (0,1) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_product", "Inventory movements without a product",
                "SELECT COUNT(*) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id WHERE p.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id "
                        + "WHERE p.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_negative_quantity", "Inventory movements with negative quantities",
                "SELECT COUNT(*) FROM company_inventory_ledger WHERE quantity<0",
                "SELECT CAST(id AS TEXT) FROM company_inventory_ledger WHERE quantity<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_ledger_company", "Company ledger rows without a company",
                "SELECT COUNT(*) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company WHERE c.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company "
                        + "WHERE c.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "holdings_company", "Share holdings without a company",
                "SELECT COUNT(*) FROM holdings h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT CONCAT(h.owner,'/',h.company) FROM holdings h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company,h.owner LIMIT 8", now);
        auditRelation(tx, "stock_trades_company", "Stock trades without a company",
                "SELECT COUNT(*) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company WHERE c.id IS NULL",
                "SELECT CAST(t.id AS TEXT) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company "
                        + "WHERE c.id IS NULL ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "stock_history_company", "Stock history without a company",
                "SELECT COUNT(*) FROM stock_history h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT h.company FROM stock_history h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company LIMIT 8", now);
        auditRelation(tx, "dividends_company", "Dividend records without a company",
                "SELECT COUNT(*) FROM dividends d LEFT JOIN companies c ON c.id=d.company WHERE c.id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM dividends d LEFT JOIN companies c ON c.id=d.company "
                        + "WHERE c.id IS NULL ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "payroll_log_company", "Payroll records without a company",
                "SELECT COUNT(*) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "reward_cooldowns_reward", "Reward cooldowns without a reward",
                "SELECT COUNT(*) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id WHERE r.id IS NULL",
                "SELECT CAST(c.reward_id AS TEXT) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id "
                        + "WHERE r.id IS NULL ORDER BY c.reward_id LIMIT 8", now);
        auditRelation(tx, "treasury_votes_project", "Treasury votes without a project",
                "SELECT COUNT(*) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id WHERE p.id IS NULL",
                "SELECT CAST(v.project_id AS TEXT) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id "
                        + "WHERE p.id IS NULL ORDER BY v.project_id LIMIT 8", now);
        auditRelation(tx, "subsidies_budget", "Subsidies with missing budget references",
                "SELECT COUNT(*) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL",
                "SELECT CAST(s.id AS TEXT) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL ORDER BY s.id LIMIT 8", now);
    }

    private static void auditMailboxAndOperations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "mailbox_quarantine_pending_state", "Mailbox quarantine receipts inconsistent with retained payload state",
                "SELECT COUNT(*) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED')",
                "SELECT CAST(q.id AS TEXT) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED') "
                        + "ORDER BY q.id LIMIT 8", now);
        auditRelation(tx, "pending_items_quarantine_receipt", "Quarantined mailbox rows without an open or replacement receipt",
                "SELECT COUNT(*) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED'))",
                "SELECT CAST(p.id AS TEXT) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED')) "
                        + "ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "mailbox_quarantine_open", "Mailbox payloads awaiting manual recovery",
                "SELECT COUNT(*) FROM mailbox_quarantine WHERE status='OPEN'",
                "SELECT CAST(id AS TEXT) FROM mailbox_quarantine WHERE status='OPEN' ORDER BY detected_at LIMIT 8", now);
        auditRelation(tx, "economic_operations_pending", "Economic operation receipts left pending",
                "SELECT COUNT(*) FROM economic_operations WHERE state='PENDING'",
                "SELECT operation_id FROM economic_operations WHERE state='PENDING' ORDER BY created LIMIT 8", now);
        auditRelation(tx, "economic_operations_invalid", "Economic operation receipts with invalid identity or state",
                "SELECT COUNT(*) FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0)",
                "SELECT operation_id FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0) ORDER BY created LIMIT 8", now);
        auditRelation(tx, "transactions_operation_receipt", "Ledger transactions without a committed operation receipt",
                "SELECT COUNT(*) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED')",
                "SELECT CAST(t.id AS TEXT) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED') "
                        + "ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "bank_interest_operation_receipt", "Bank interest payouts without a committed operation receipt",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED'",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r "
                        + "LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED' "
                        + "ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_uncommitted_operation", "Company service deliveries linked to incomplete operations",
                "SELECT COUNT(*) FROM company_service_deliveries d JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED'",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d "
                        + "JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED' ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "pending_items_invalid_claim", "Mailbox rows with invalid delivery claim state",
                "SELECT COUNT(*) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0))",
                "SELECT CAST(id AS TEXT) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0)) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "item_operations_invalid", "Item operation receipts with invalid inventory markers",
                "SELECT COUNT(*) FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED')",
                "SELECT operation_id FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED') "
                        + "ORDER BY created LIMIT 8", now);
        auditShareSupply(tx, now);
        resolveFinding(tx, "orphan:stock_sell_reservations_invalid");
        auditRelation(tx, "stock_open_orders_invalid", "Open stock orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "bazaar_open_orders_invalid", "Open Bazaar orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "stock_negative_holdings", "Negative share holdings",
                "SELECT COUNT(*) FROM holdings WHERE shares<0",
                "SELECT CONCAT(owner,'/',company) FROM holdings WHERE shares<0 ORDER BY company,owner LIMIT 8", now);
        auditRelation(tx, "stock_negative_company_supply", "Companies with negative issued or IPO share counts",
                "SELECT COUNT(*) FROM companies WHERE total_shares<0 OR ipo_remaining<0",
                "SELECT id FROM companies WHERE total_shares<0 OR ipo_remaining<0 ORDER BY id LIMIT 8", now);
    }

    /**
     * Share supply must be represented by player holdings, shares committed to
     * open SELL orders, and unsold IPO inventory. The audit is read-only.
     */
    private static void auditShareSupply(Tx tx, long now) throws SQLException {
        List<ShareSupply> rows = Sql.list(tx,
                "SELECT c.id,c.total_shares,c.ipo_remaining,"
                        + "COALESCE((SELECT SUM(h.shares) FROM holdings h WHERE h.company=c.id),0),"
                        + "COALESCE((SELECT SUM(o.amount-o.filled) FROM stock_orders o "
                        + "WHERE o.product=c.id AND o.state='OPEN' AND o.side='SELL' "
                        + "AND o.amount>0 AND o.filled>=0 AND o.amount>o.filled),0) "
                        + "FROM companies c ORDER BY c.id",
                rs -> new ShareSupply(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)));
        for (ShareSupply row : rows) {
            String key = "stock-share-supply:" + row.company();
            long represented = row.ipoRemaining() + row.holdings() + row.openSellOrders();
            if (row.total() == represented && row.total() >= 0 && row.ipoRemaining() >= 0
                    && row.holdings() >= 0 && row.openSellOrders() >= 0) {
                resolveFinding(tx, key);
                continue;
            }
            String detail = "Company " + row.company() + ": issued=" + row.total()
                    + ", holdings=" + row.holdings() + ", open SELL reservations=" + row.openSellOrders()
                    + ", unsold IPO=" + row.ipoRemaining() + ", represented=" + represented
                    + ". No shares were created, deleted, or reassigned.";
            reportFinding(tx, key, "stock-share-supply", detail, now);
        }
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
        Sql.execUpsert(tx, "INSERT INTO economy_integrity_findings(finding_key,relationship,detail,first_seen,last_seen,resolved_at) "
                        + "VALUES(?,?,?,?,?,NULL)", "finding_key",
                new String[]{"relationship","detail","last_seen","resolved_at"},
                key, relationship, detail, now, now);
        if (notify) Alerts.raise(tx, "WARN", "data-integrity", detail);
    }

    private static void resolveFinding(Tx tx, String key) throws SQLException {
        Sql.exec(tx, "UPDATE economy_integrity_findings SET resolved_at=? WHERE finding_key=? AND resolved_at IS NULL",
                System.currentTimeMillis(), key);
    }
}
 "
                    + "THEN CAST(" + expression + " AS NUMERIC)<=0 ELSE TRUE END)";
        };
    }

    /** Run one minute after startup, then hourly; the queries are bounded to active reservations. */
    public static void start(SourceEconomyPlugin plugin) {
        plugin.track(Tasks.timer(1_200L, 72_000L, () -> audit(plugin)));
    }

    private static void audit(SourceEconomyPlugin plugin) {
        if (!plugin.isEnabled() || !RUNNING.compareAndSet(false, true)) return;
        long now = System.currentTimeMillis();
        // Each reconciliation family is a separate low-priority transaction. Economic
        // writes can run between audit batches instead of waiting behind one long scan.
        CompletableFuture<Void> work = CompletableFuture.completedFuture(null)
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditEscrow(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditBalances(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyLedger(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyInventory(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditOrphansCore(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditCompanyMarketRelations(tx, now); return null; }))
                .thenCompose(ignored -> plugin.db().txMaintenance(tx -> { auditMailboxAndOperations(tx, now); return null; }));
        work.whenComplete((ignored, error) -> {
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
                resolveFinding(tx, "escrow-invalid-balance:" + row.account() + ":" + row.currency());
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
            Sql.execUpsert(tx, "INSERT INTO escrow_audit_findings(account,currency,expected,actual,delta,first_seen,last_seen,active) "
                            + "VALUES(?,?,?,?,?,?,?,1)", "account,currency",
                    new String[]{"expected","actual","delta","last_seen","active"},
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

    /** Detects malformed or negative non-system balances without changing any account. */
    private static void auditBalances(Tx tx, long now) throws SQLException {
        Set<String> validTypes = Set.of("PLAYER", "BANK", "COMPANY", "TREASURY", "ESCROW", "SYSTEM");
        for (BalanceRow row : Sql.list(tx,
                "SELECT owner_type,owner_id,currency,amount FROM balances ORDER BY owner_type,owner_id,currency",
                rs -> new BalanceRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)))) {
            String key = "balance-invalid:" + row.ownerType() + ":" + row.ownerId() + ":" + row.currency();
            String problem = null;
            if (row.ownerType() == null || !validTypes.contains(row.ownerType())) {
                problem = "unknown owner type";
            } else if (row.ownerId() == null || row.ownerId().isBlank()
                    || row.currency() == null || row.currency().isBlank()) {
                problem = "missing account or currency identifier";
            } else if (!SourceEconomyPlugin.get().currencies().exists(row.currency())) {
                problem = "unknown currency identifier";
            } else {
                try {
                    if ("PLAYER".equals(row.ownerType())
                            && !java.util.UUID.fromString(row.ownerId()).toString().equals(row.ownerId())) {
                        problem = "non-canonical player UUID";
                    }
                } catch (RuntimeException invalidOwner) {
                    problem = "invalid player UUID";
                }
                try {
                    BigDecimal amount = new BigDecimal(row.amount());
                    if (problem == null && !"SYSTEM".equals(row.ownerType()) && amount.signum() < 0) {
                        problem = "negative non-system balance";
                    }
                } catch (RuntimeException invalidAmount) {
                    problem = "unreadable decimal amount";
                }
            }
            if (problem == null) resolveFinding(tx, key);
            else reportFinding(tx, key, "balance-integrity",
                    "Balance " + row.ownerType() + ":" + row.ownerId() + " / " + row.currency()
                            + " has " + problem + "; no automatic correction was made.", now);
        }
    }

    /**
     * Compares the exact decimal company ledger total with the authoritative balance.
     * This is read-only: historical mismatches are reported, never silently repaired.
     */
    private static void auditCompanyLedger(Tx tx, long now) throws SQLException {
        List<CompanyAccount> companies = Sql.list(tx,
                "SELECT c.id,c.currency,COALESCE(b.amount,'0') FROM companies c "
                        + "LEFT JOIN balances b ON b.owner_type='COMPANY' AND b.owner_id=c.id AND b.currency=c.currency "
                        + "ORDER BY c.id",
                rs -> new CompanyAccount(rs.getString(1), rs.getString(2), rs.getString(3)));
        for (CompanyAccount company : companies) {
            BigDecimal ledgerTotal = BigDecimal.ZERO;
            boolean valid = true;
            for (String amount : Sql.list(tx, "SELECT amount FROM company_ledger WHERE company=? ORDER BY id",
                    rs -> rs.getString(1), company.company())) {
                try {
                    ledgerTotal = ledgerTotal.add(new BigDecimal(amount));
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            String key = "company-ledger-balance:" + company.company();
            if (!valid) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable company-ledger amount; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal actual = new BigDecimal(company.balance());
                if (ledgerTotal.compareTo(actual) == 0) {
                    resolveFinding(tx, key);
                } else {
                    reportFinding(tx, key, "company-ledger-balance",
                            "Company " + company.company() + " ledger total=" + ledgerTotal.toPlainString()
                                    + ", account balance=" + actual.toPlainString()
                                    + ". No money or ledger rows were modified.", now);
                }
            } catch (RuntimeException invalidBalance) {
                reportFinding(tx, key, "company-ledger-balance",
                        "Company " + company.company() + " has an unreadable account balance; no automatic repair was attempted.", now);
            }
        }
    }

    /** Reconciles each product's remaining cost basis against its immutable movement journal. */
    private static void auditCompanyInventory(Tx tx, long now) throws SQLException {
        List<ProductInventory> products = Sql.list(tx,
                "SELECT id,company,kind,stock,stock_cost,stock_cost_known FROM company_products ORDER BY id",
                rs -> new ProductInventory(rs.getLong(1), rs.getString(2), rs.getString(3),
                        rs.getInt(4), rs.getString(5), rs.getInt(6) == 1));
        for (ProductInventory product : products) {
            String key = "company-inventory-cost:" + product.productId();
            BigDecimal journalTotal = BigDecimal.ZERO;
            long journalStock = 0;
            boolean valid = true;
            for (InventoryMovement movement : Sql.list(tx,
                    "SELECT kind,quantity,total_cost FROM company_inventory_ledger WHERE product_id=? ORDER BY id",
                    rs -> new InventoryMovement(rs.getString(1), rs.getInt(2), rs.getString(3)),
                    product.productId())) {
                try {
                    BigDecimal movementCost = new BigDecimal(movement.totalCost());
                    if (("PURCHASE".equals(movement.kind()) || "CONTRIBUTION".equals(movement.kind())
                            || "PRODUCTION".equals(movement.kind())) && movementCost.signum() < 0
                            || ("COGS".equals(movement.kind()) || "TRANSFER_OUT".equals(movement.kind()))
                            && movementCost.signum() > 0) {
                        throw new IllegalArgumentException("inventory movement has an invalid cost sign");
                    }
                    journalTotal = journalTotal.add(movementCost);
                    journalStock += switch (movement.kind()) {
                        case "PURCHASE", "CONTRIBUTION", "PRODUCTION" -> movement.quantity();
                        case "COGS", "TRANSFER_OUT" -> -((long) movement.quantity());
                        default -> throw new IllegalArgumentException("unknown inventory movement");
                    };
                } catch (RuntimeException invalid) {
                    valid = false;
                    break;
                }
            }
            if (!valid) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable inventory movement; no automatic repair was attempted.", now);
                continue;
            }
            try {
                BigDecimal stored = new BigDecimal(product.stockCost());
                boolean costMismatch = product.costKnown()
                        ? stored.signum() < 0 || journalTotal.compareTo(stored) != 0
                        : stored.signum() != 0 || journalTotal.signum() != 0;
                boolean stockMismatch = "PRODUCT".equals(product.kind())
                        && (product.stock() < 0 || journalStock != product.stock());
                if (costMismatch || stockMismatch) {
                    reportFinding(tx, key, "company-inventory-cost",
                            "Product " + product.productId() + " in company " + product.company()
                                    + " stored stock/cost=" + product.stock() + "/"
                                    + (product.costKnown() ? stored.toPlainString() : "UNKNOWN")
                                    + ", movement journal stock/cost=" + journalStock + "/" + journalTotal.toPlainString()
                                    + ". No stock or cost basis was modified.", now);
                } else {
                    resolveFinding(tx, key);
                }
            } catch (RuntimeException invalidCost) {
                reportFinding(tx, key, "company-inventory-cost",
                        "Product " + product.productId() + " in company " + product.company()
                                + " has an unreadable stored inventory cost; no automatic repair was attempted.", now);
            }
        }
    }

    private static void auditOrphansCore(Tx tx, long now) throws SQLException {
        auditRelation(tx, "auction_active_bid_state", "Active auctions with an inconsistent bidder/price pair",
                "SELECT COUNT(*) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + ")))",
                "SELECT CAST(id AS TEXT) FROM auctions WHERE state='ACTIVE' AND "
                        + "((bidder IS NULL AND current_bid IS NOT NULL) OR "
                        + "(bidder IS NOT NULL AND (current_bid IS NULL OR " + invalidPositiveDecimal(tx, "current_bid") + "))) "
                        + "ORDER BY id LIMIT 8", now);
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
                "SELECT CONCAT(c.market,'/',c.id) FROM market_categories c LEFT JOIN markets m ON m.id=c.market "
                        + "WHERE m.id IS NULL ORDER BY c.market,c.id LIMIT 8", now);
        auditRelation(tx, "trader_uses_offer", "Trader usage records without an offer",
                "SELECT COUNT(*) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id WHERE o.id IS NULL",
                "SELECT CAST(u.offer_id AS TEXT) FROM trader_uses u LEFT JOIN trader_offers o ON o.id=u.offer_id "
                        + "WHERE o.id IS NULL ORDER BY u.offer_id LIMIT 8", now);
        auditRelation(tx, "balances_company_account", "Company balances without a company",
                "SELECT COUNT(*) FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN companies c ON c.id=b.owner_id "
                        + "WHERE b.owner_type='COMPANY' AND c.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_bank_account", "Bank balances without a bank account",
                "SELECT COUNT(*) FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL",
                "SELECT b.owner_id FROM balances b LEFT JOIN bank_accounts a ON a.id=b.owner_id "
                        + "WHERE b.owner_type='BANK' AND a.id IS NULL ORDER BY b.owner_id LIMIT 8", now);
        auditRelation(tx, "balances_unknown_escrow", "Balances assigned to an unknown escrow account",
                "SELECT COUNT(*) FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS')",
                "SELECT owner_id FROM balances WHERE owner_type='ESCROW' AND owner_id NOT IN ('AH','BAZAAR','STOCKS') "
                        + "ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_treasury_owner", "Balances with an invalid Treasury account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main'",
                "SELECT owner_id FROM balances WHERE owner_type='TREASURY' AND owner_id<>'main' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "balances_system_owner", "Balances with an invalid system account identifier",
                "SELECT COUNT(*) FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server'",
                "SELECT owner_id FROM balances WHERE owner_type='SYSTEM' AND owner_id<>'server' ORDER BY owner_id LIMIT 8", now);
        auditRelation(tx, "bank_members_account", "Bank members without an account",
                "SELECT COUNT(*) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account WHERE a.id IS NULL",
                "SELECT CONCAT(m.account,'/',m.uuid) FROM bank_members m LEFT JOIN bank_accounts a ON a.id=m.account "
                        + "WHERE a.id IS NULL ORDER BY m.account,m.uuid LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_account", "Bank interest runs without an account",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account WHERE a.id IS NULL",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r LEFT JOIN bank_accounts a ON a.id=r.account "
                        + "WHERE a.id IS NULL ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "bank_interest_runs_invalid", "Invalid bank interest payout receipts",
                "SELECT COUNT(*) FROM bank_interest_runs WHERE period_key<0 OR " + invalidPositiveDecimal(tx, "amount") + " "
                        + "OR operation_id IS NULL OR trim(operation_id)=''",
                "SELECT CONCAT(account,'/',period_key) FROM bank_interest_runs WHERE period_key<0 "
                        + "OR " + invalidPositiveDecimal(tx, "amount") + " OR operation_id IS NULL OR trim(operation_id)='' "
                        + "ORDER BY account,period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_invalid", "Invalid durable company service deliveries",
                "SELECT COUNT(*) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 OR next_attempt<0 "
                        + "OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED')",
                "SELECT CAST(id AS TEXT) FROM company_service_deliveries WHERE sequence<=0 OR attempts<0 "
                        + "OR next_attempt<0 OR command IS NULL OR trim(command)='' OR state NOT IN ('PENDING','DELIVERED') "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_operation", "Company service deliveries without an operation receipt",
                "SELECT COUNT(*) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d LEFT JOIN economic_operations o "
                        + "ON o.operation_id=d.operation_id WHERE o.operation_id IS NULL ORDER BY d.id LIMIT 8", now);
    }

    private static void auditCompanyMarketRelations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "trader_bindings_trader", "NPC bindings without a trader",
                "SELECT COUNT(*) FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader WHERE t.id IS NULL",
                "SELECT b.npc_key FROM trader_bindings b LEFT JOIN traders t ON t.id=b.trader "
                        + "WHERE t.id IS NULL ORDER BY b.npc_key LIMIT 8", now);
        auditRelation(tx, "trader_offers_trader", "Trader offers without a trader",
                "SELECT COUNT(*) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader WHERE t.id IS NULL",
                "SELECT CAST(o.id AS TEXT) FROM trader_offers o LEFT JOIN traders t ON t.id=o.trader "
                        + "WHERE t.id IS NULL ORDER BY o.id LIMIT 8", now);
        auditRelation(tx, "company_members_company", "Company members without a company",
                "SELECT COUNT(*) FROM company_members m LEFT JOIN companies c ON c.id=m.company WHERE c.id IS NULL",
                "SELECT CONCAT(m.company,'/',m.uuid) FROM company_members m LEFT JOIN companies c ON c.id=m.company "
                        + "WHERE c.id IS NULL ORDER BY m.company,m.uuid LIMIT 8", now);
        auditRelation(tx, "company_products_company", "Company products without a company",
                "SELECT COUNT(*) FROM company_products p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM company_products p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "company_products_negative_stock", "Company products with negative stock",
                "SELECT COUNT(*) FROM company_products WHERE kind='PRODUCT' AND stock<0",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE kind='PRODUCT' AND stock<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_products_stock_cost_known_invalid", "Company products with an invalid stock-cost certainty flag",
                "SELECT COUNT(*) FROM company_products WHERE stock_cost_known NOT IN (0,1)",
                "SELECT CAST(id AS TEXT) FROM company_products WHERE stock_cost_known NOT IN (0,1) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_product", "Inventory movements without a product",
                "SELECT COUNT(*) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id WHERE p.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_inventory_ledger l LEFT JOIN company_products p ON p.id=l.product_id "
                        + "WHERE p.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "company_inventory_ledger_negative_quantity", "Inventory movements with negative quantities",
                "SELECT COUNT(*) FROM company_inventory_ledger WHERE quantity<0",
                "SELECT CAST(id AS TEXT) FROM company_inventory_ledger WHERE quantity<0 ORDER BY id LIMIT 8", now);
        auditRelation(tx, "company_ledger_company", "Company ledger rows without a company",
                "SELECT COUNT(*) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company WHERE c.id IS NULL",
                "SELECT CAST(l.id AS TEXT) FROM company_ledger l LEFT JOIN companies c ON c.id=l.company "
                        + "WHERE c.id IS NULL ORDER BY l.id LIMIT 8", now);
        auditRelation(tx, "holdings_company", "Share holdings without a company",
                "SELECT COUNT(*) FROM holdings h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT CONCAT(h.owner,'/',h.company) FROM holdings h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company,h.owner LIMIT 8", now);
        auditRelation(tx, "stock_trades_company", "Stock trades without a company",
                "SELECT COUNT(*) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company WHERE c.id IS NULL",
                "SELECT CAST(t.id AS TEXT) FROM stock_trades t LEFT JOIN companies c ON c.id=t.company "
                        + "WHERE c.id IS NULL ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "stock_history_company", "Stock history without a company",
                "SELECT COUNT(*) FROM stock_history h LEFT JOIN companies c ON c.id=h.company WHERE c.id IS NULL",
                "SELECT h.company FROM stock_history h LEFT JOIN companies c ON c.id=h.company "
                        + "WHERE c.id IS NULL ORDER BY h.company LIMIT 8", now);
        auditRelation(tx, "dividends_company", "Dividend records without a company",
                "SELECT COUNT(*) FROM dividends d LEFT JOIN companies c ON c.id=d.company WHERE c.id IS NULL",
                "SELECT CAST(d.id AS TEXT) FROM dividends d LEFT JOIN companies c ON c.id=d.company "
                        + "WHERE c.id IS NULL ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "payroll_log_company", "Payroll records without a company",
                "SELECT COUNT(*) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company WHERE c.id IS NULL",
                "SELECT CAST(p.id AS TEXT) FROM payroll_log p LEFT JOIN companies c ON c.id=p.company "
                        + "WHERE c.id IS NULL ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "reward_cooldowns_reward", "Reward cooldowns without a reward",
                "SELECT COUNT(*) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id WHERE r.id IS NULL",
                "SELECT CAST(c.reward_id AS TEXT) FROM reward_cooldowns c LEFT JOIN rewards r ON r.id=c.reward_id "
                        + "WHERE r.id IS NULL ORDER BY c.reward_id LIMIT 8", now);
        auditRelation(tx, "treasury_votes_project", "Treasury votes without a project",
                "SELECT COUNT(*) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id WHERE p.id IS NULL",
                "SELECT CAST(v.project_id AS TEXT) FROM treasury_votes v LEFT JOIN treasury_projects p ON p.id=v.project_id "
                        + "WHERE p.id IS NULL ORDER BY v.project_id LIMIT 8", now);
        auditRelation(tx, "subsidies_budget", "Subsidies with missing budget references",
                "SELECT COUNT(*) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL",
                "SELECT CAST(s.id AS TEXT) FROM subsidies s LEFT JOIN treasury_budgets b ON b.id=s.budget_id "
                        + "WHERE s.budget_id>0 AND b.id IS NULL ORDER BY s.id LIMIT 8", now);
    }

    private static void auditMailboxAndOperations(Tx tx, long now) throws SQLException {
        auditRelation(tx, "mailbox_quarantine_pending_state", "Mailbox quarantine receipts inconsistent with retained payload state",
                "SELECT COUNT(*) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED')",
                "SELECT CAST(q.id AS TEXT) FROM mailbox_quarantine q LEFT JOIN pending_items p ON p.id=q.pending_item_id "
                        + "WHERE (q.status IN ('OPEN','REPLACED') AND (p.id IS NULL OR p.owner<>q.owner OR p.quarantined<>1)) "
                        + "OR (q.status='RELEASED' AND p.id IS NOT NULL AND (p.owner<>q.owner OR p.quarantined<>0)) "
                        + "OR q.status NOT IN ('OPEN','RELEASED','REPLACED') "
                        + "ORDER BY q.id LIMIT 8", now);
        auditRelation(tx, "pending_items_quarantine_receipt", "Quarantined mailbox rows without an open or replacement receipt",
                "SELECT COUNT(*) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED'))",
                "SELECT CAST(p.id AS TEXT) FROM pending_items p LEFT JOIN mailbox_quarantine q ON q.pending_item_id=p.id "
                        + "WHERE p.quarantined=1 AND (q.id IS NULL OR q.status NOT IN ('OPEN','REPLACED')) "
                        + "ORDER BY p.id LIMIT 8", now);
        auditRelation(tx, "mailbox_quarantine_open", "Mailbox payloads awaiting manual recovery",
                "SELECT COUNT(*) FROM mailbox_quarantine WHERE status='OPEN'",
                "SELECT CAST(id AS TEXT) FROM mailbox_quarantine WHERE status='OPEN' ORDER BY detected_at LIMIT 8", now);
        auditRelation(tx, "economic_operations_pending", "Economic operation receipts left pending",
                "SELECT COUNT(*) FROM economic_operations WHERE state='PENDING'",
                "SELECT operation_id FROM economic_operations WHERE state='PENDING' ORDER BY created LIMIT 8", now);
        auditRelation(tx, "economic_operations_invalid", "Economic operation receipts with invalid identity or state",
                "SELECT COUNT(*) FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0)",
                "SELECT operation_id FROM economic_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR length(operation_id)>128 OR kind IS NULL OR trim(kind)='' "
                        + "OR length(kind)>64 OR " + invalidPattern(tx, "kind", "^[A-Z0-9_]+$", "*[^A-Z0-9_]*") + " "
                        + "OR fingerprint IS NULL OR length(fingerprint)<>64 OR " + invalidPattern(tx, "fingerprint", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " "
                        + "OR state NOT IN ('PENDING','COMMITTED') "
                        + "OR (state='PENDING' AND (completed_at<>0 OR result<>'')) "
                        + "OR (state='COMMITTED' AND completed_at<=0) ORDER BY created LIMIT 8", now);
        auditRelation(tx, "transactions_operation_receipt", "Ledger transactions without a committed operation receipt",
                "SELECT COUNT(*) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED')",
                "SELECT CAST(t.id AS TEXT) FROM transactions t LEFT JOIN economic_operations o ON o.operation_id=t.operation_id "
                        + "WHERE t.operation_id IS NOT NULL AND (o.operation_id IS NULL OR o.state<>'COMMITTED') "
                        + "ORDER BY t.id LIMIT 8", now);
        auditRelation(tx, "bank_interest_operation_receipt", "Bank interest payouts without a committed operation receipt",
                "SELECT COUNT(*) FROM bank_interest_runs r LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED'",
                "SELECT CONCAT(r.account,'/',r.period_key) FROM bank_interest_runs r "
                        + "LEFT JOIN economic_operations o ON o.operation_id=r.operation_id "
                        + "WHERE r.operation_id IS NULL OR o.operation_id IS NULL OR o.state<>'COMMITTED' "
                        + "ORDER BY r.account,r.period_key LIMIT 8", now);
        auditRelation(tx, "company_service_deliveries_uncommitted_operation", "Company service deliveries linked to incomplete operations",
                "SELECT COUNT(*) FROM company_service_deliveries d JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED'",
                "SELECT CAST(d.id AS TEXT) FROM company_service_deliveries d "
                        + "JOIN economic_operations o ON o.operation_id=d.operation_id "
                        + "WHERE o.state<>'COMMITTED' ORDER BY d.id LIMIT 8", now);
        auditRelation(tx, "pending_items_invalid_claim", "Mailbox rows with invalid delivery claim state",
                "SELECT COUNT(*) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0))",
                "SELECT CAST(id AS TEXT) FROM pending_items WHERE amount<=0 OR item_data IS NULL OR trim(item_data)='' "
                        + "OR (claim_token IS NULL AND (claim_amount<>0 OR claim_baseline<>0 OR claimed_at<>0)) "
                        + "OR (claim_token IS NOT NULL AND (trim(claim_token)='' OR claim_amount<=0 "
                        + "OR claim_amount>amount OR claim_baseline<0 OR claimed_at<=0)) ORDER BY id LIMIT 8", now);
        auditRelation(tx, "item_operations_invalid", "Item operation receipts with invalid inventory markers",
                "SELECT COUNT(*) FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED')",
                "SELECT operation_id FROM item_operations WHERE operation_id IS NULL OR trim(operation_id)='' "
                        + "OR owner IS NULL OR trim(owner)='' OR payload_hash IS NULL OR length(payload_hash)<>64 "
                        + "OR " + invalidPattern(tx, "payload_hash", "^[0-9a-f]{64}$", "*[^0-9a-f]*") + " OR amount<=0 OR baseline<amount "
                        + "OR source IS NULL OR trim(source)='' OR state NOT IN ('COMMITTED','REFUNDED') "
                        + "ORDER BY created LIMIT 8", now);
        auditShareSupply(tx, now);
        resolveFinding(tx, "orphan:stock_sell_reservations_invalid");
        auditRelation(tx, "stock_open_orders_invalid", "Open stock orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM stock_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "bazaar_open_orders_invalid", "Open Bazaar orders with invalid quantities or prices",
                "SELECT COUNT(*) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ")",
                "SELECT CAST(id AS TEXT) FROM bazaar_orders WHERE state='OPEN' "
                        + "AND (amount<=0 OR amount>10000000 OR filled<0 OR filled>=amount OR price IS NULL OR " + invalidPositiveDecimal(tx, "price") + ") "
                        + "ORDER BY id LIMIT 8", now);
        auditRelation(tx, "stock_negative_holdings", "Negative share holdings",
                "SELECT COUNT(*) FROM holdings WHERE shares<0",
                "SELECT CONCAT(owner,'/',company) FROM holdings WHERE shares<0 ORDER BY company,owner LIMIT 8", now);
        auditRelation(tx, "stock_negative_company_supply", "Companies with negative issued or IPO share counts",
                "SELECT COUNT(*) FROM companies WHERE total_shares<0 OR ipo_remaining<0",
                "SELECT id FROM companies WHERE total_shares<0 OR ipo_remaining<0 ORDER BY id LIMIT 8", now);
    }

    /**
     * Share supply must be represented by player holdings, shares committed to
     * open SELL orders, and unsold IPO inventory. The audit is read-only.
     */
    private static void auditShareSupply(Tx tx, long now) throws SQLException {
        List<ShareSupply> rows = Sql.list(tx,
                "SELECT c.id,c.total_shares,c.ipo_remaining,"
                        + "COALESCE((SELECT SUM(h.shares) FROM holdings h WHERE h.company=c.id),0),"
                        + "COALESCE((SELECT SUM(o.amount-o.filled) FROM stock_orders o "
                        + "WHERE o.product=c.id AND o.state='OPEN' AND o.side='SELL' "
                        + "AND o.amount>0 AND o.filled>=0 AND o.amount>o.filled),0) "
                        + "FROM companies c ORDER BY c.id",
                rs -> new ShareSupply(rs.getString(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), rs.getLong(5)));
        for (ShareSupply row : rows) {
            String key = "stock-share-supply:" + row.company();
            long represented = row.ipoRemaining() + row.holdings() + row.openSellOrders();
            if (row.total() == represented && row.total() >= 0 && row.ipoRemaining() >= 0
                    && row.holdings() >= 0 && row.openSellOrders() >= 0) {
                resolveFinding(tx, key);
                continue;
            }
            String detail = "Company " + row.company() + ": issued=" + row.total()
                    + ", holdings=" + row.holdings() + ", open SELL reservations=" + row.openSellOrders()
                    + ", unsold IPO=" + row.ipoRemaining() + ", represented=" + represented
                    + ". No shares were created, deleted, or reassigned.";
            reportFinding(tx, key, "stock-share-supply", detail, now);
        }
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
        Sql.execUpsert(tx, "INSERT INTO economy_integrity_findings(finding_key,relationship,detail,first_seen,last_seen,resolved_at) "
                        + "VALUES(?,?,?,?,?,NULL)", "finding_key",
                new String[]{"relationship","detail","last_seen","resolved_at"},
                key, relationship, detail, now, now);
        if (notify) Alerts.raise(tx, "WARN", "data-integrity", detail);
    }

    private static void resolveFinding(Tx tx, String key) throws SQLException {
        Sql.exec(tx, "UPDATE economy_integrity_findings SET resolved_at=? WHERE finding_key=? AND resolved_at IS NULL",
                System.currentTimeMillis(), key);
    }
}
