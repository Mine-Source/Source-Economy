package com.minesource.economy.core;

import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.Map;
import java.util.UUID;
import com.minesource.economy.events.EconomyTransactionEvent;
import java.util.concurrent.ConcurrentHashMap;

/** Atomic money movements. Every method must run inside a Tx (DB thread). */
public final class Ledger {
    private Ledger() {}

    /** Write-through cache of committed balances (key = type:id:currency). */
    public static final Map<String, BigDecimal> CACHE = new ConcurrentHashMap<>();

    public record Settlement(BigDecimal gross, BigDecimal commission, BigDecimal tax, BigDecimal net) {}
    public record Fees(BigDecimal fee, BigDecimal tax, BigDecimal net) {}

    /** Tax is prioritized; discretionary fees are capped to the remaining gross amount. */
    public static Fees capFees(BigDecimal gross, BigDecimal fee, BigDecimal tax) {
        if (gross == null || fee == null || tax == null || gross.signum() <= 0
                || fee.signum() < 0 || tax.signum() < 0) throw new EcoException("invalid-number");
        BigDecimal cappedTax = tax.min(gross);
        BigDecimal cappedFee = fee.min(gross.subtract(cappedTax));
        return new Fees(cappedFee, cappedTax, gross.subtract(cappedFee).subtract(cappedTax));
    }

    public static BigDecimal cached(UUID u, String cur) {
        BigDecimal b = CACHE.get(Acct.player(u).key(cur));
        return b == null ? BigDecimal.ZERO : b;
    }

    public static BigDecimal bal(Tx tx, Acct a, String cur) throws SQLException {
        String s = Sql.one(tx, "SELECT amount FROM balances WHERE owner_type=? AND owner_id=? AND currency=?", rs -> rs.getString(1), a.type(), a.id(), cur);
        return s == null ? BigDecimal.ZERO : new BigDecimal(s);
    }

    /**
     * Acquires a transaction-scoped mutex for one balance key. Lock rows are permanent
     * so even a not-yet-created balance has a stable lock identity on every SQL backend.
     */
    private static void lockBalance(Tx tx, Acct account, String currency) throws SQLException {
        // The local SQLite backend already serializes every writer on one connection.
        // Cross-process SQL engines must acquire a real row lock before read/modify/write.
        if (!tx.dialect().supportsSelectForUpdate()) return;
        String insert = tx.dialect().insertIgnore(
                "INSERT INTO balance_locks(owner_type,owner_id,currency) VALUES(?,?,?)",
                "owner_type,owner_id,currency");
        Sql.exec(tx, insert, account.type(), account.id(), currency);
        String lock = tx.dialect().selectForUpdate(
                "SELECT owner_type FROM balance_locks WHERE owner_type=? AND owner_id=? AND currency=?");
        String found = Sql.one(tx, lock, rs -> rs.getString(1), account.type(), account.id(), currency);
        if (found == null) throw new SQLException("Could not acquire balance lock for "
                + account.type() + ":" + account.id() + ":" + currency);
    }

    /** Locks multiple balances in a stable global order to avoid transfer deadlocks. */
    private static void lockBalances(Tx tx, String currency, Acct... accounts) throws SQLException {
        java.util.TreeMap<String, Acct> ordered = new java.util.TreeMap<>();
        for (Acct account : accounts) {
            if (account != null) ordered.put(account.type() + ":" + account.id(), account);
        }
        for (Acct account : ordered.values()) lockBalance(tx, account, currency);
    }

    /** Adds delta (may be negative). Non-system accounts can never go below zero. */
    public static BigDecimal add(Tx tx, Acct a, String cur, BigDecimal delta) throws SQLException {
        if (cur == null || !SourceEconomyPlugin.get().currencies().exists(cur)) throw new EcoException("unknown-currency", cur);
        if (a == null || delta == null) throw new EcoException("invalid-amount");
        lockBalance(tx, a, cur);
        BigDecimal now = bal(tx, a, cur).add(Money.scale(cur, delta));
        if (now.signum() < 0 && !a.isSystem()) throw new EcoException("insufficient-funds");
        if (now.precision() - now.scale() > 24) throw new EcoException("invalid-amount"); // overflow guard
        Sql.exec(tx, tx.dialect().upsert(
                "INSERT INTO balances(owner_type,owner_id,currency,amount) VALUES(?,?,?,?)",
                "owner_type,owner_id,currency", "amount"),
                a.type(), a.id(), cur, now);
        tx.cache(a.key(cur), now);
        enqueueClusterCacheInvalidation(tx, a, cur);
        return now;
    }

    public static void set(Tx tx, Acct a, String cur, BigDecimal value) throws SQLException {
        if (cur == null || !SourceEconomyPlugin.get().currencies().exists(cur)) throw new EcoException("unknown-currency", cur);
        if (a == null || value == null) throw new EcoException("invalid-amount");
        BigDecimal v = Money.scale(cur, value);
        lockBalance(tx, a, cur);
        if (v.signum() < 0 || v.precision() - v.scale() > 24) throw new EcoException("invalid-amount");
        Sql.exec(tx, tx.dialect().upsert(
                "INSERT INTO balances(owner_type,owner_id,currency,amount) VALUES(?,?,?,?)",
                "owner_type,owner_id,currency", "amount"),
                a.type(), a.id(), cur, v);
        tx.cache(a.key(cur), v);
        enqueueClusterCacheInvalidation(tx, a, cur);
    }


    /**
     * Invalidates other instances' in-memory balance views in the same transaction
     * as the balance write. SQL remains authoritative; a lost wake-up is recovered
     * by the durable per-node outbox polling.
     */
    private static void enqueueClusterCacheInvalidation(Tx tx, Acct account, String currency) throws SQLException {
        SourceEconomyPlugin plugin = SourceEconomyPlugin.get();
        if (plugin == null || !plugin.getConfig().getBoolean("database.cluster.enabled", false)) return;
        long now = Sql.now(tx);
        String serverId = plugin.getConfig().getString("database.cluster.server-id", "").trim();
        ClusterNodeStore.touchOnline(tx, serverId, now);
        String eventId = "balance-cache:" + UUID.randomUUID();
        OutboxStore.enqueue(tx, eventId, "BALANCE_INVALIDATE", account.key(currency), now, now);
        OutboxStore.fanOutToOnlineNodes(tx, eventId, now, ClusterNodeStore.onlineWindowMillis(plugin));
        tx.afterCommit(() -> {
            Ledger.CACHE.remove(account.key(currency));
            plugin.signalClusterEvent(eventId);
        });
    }

    public static void record(Tx tx, String type, Acct from, Acct to, String cur, BigDecimal amt, BigDecimal fee, BigDecimal tax, String note) throws SQLException {
        record(tx, type, from, to, cur, amt, fee, tax, note, null);
    }

    private static void record(Tx tx, String type, Acct from, Acct to, String cur, BigDecimal amt,
                               BigDecimal fee, BigDecimal tax, String note, String operationId) throws SQLException {
        long timestamp = Sql.now(tx);
        Sql.exec(tx, "INSERT INTO transactions(ts,type,from_type,from_id,to_type,to_id,currency,amount,fee,tax,note,operation_id) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                timestamp, type, from.type(), from.id(), to.type(), to.id(), cur, amt, fee, tax, note, operationId);
        // Publish only after commit: consumers observe durable journal entries and cannot cancel committed money.
        tx.afterCommit(() -> {
            SourceEconomyPlugin plugin = SourceEconomyPlugin.get();
            if (plugin != null && plugin.isEnabled()) {
                plugin.getServer().getPluginManager().callEvent(new EconomyTransactionEvent(timestamp, type,
                        from.type(), from.id(), to.type(), to.id(), cur, amt, fee, tax, note, operationId));
            }
        });
        BigDecimal th = Money.dec(SourceEconomyPlugin.get().getConfig().getString("analytics.alerts.large-transfer", "1000000"), null);
        if (th != null && amt.compareTo(th) >= 0 && !from.isSystem() && !to.isSystem()) {
            Alerts.raise(tx, "WARN", "large-transfer", type + ": " + Money.plain(cur, amt) + " " + from.type() + ":" + shortId(from) + " -> " + to.type() + ":" + shortId(to));
        }
    }

    public static void recordLinked(Tx tx, String type, Acct from, Acct to, String cur, BigDecimal amt,
                                    BigDecimal fee, BigDecimal tax, String note, String operationId) throws SQLException {
        if (operationId == null || operationId.isBlank()
                || Sql.count(tx, "SELECT COUNT(*) FROM economic_operations WHERE operation_id=? AND state='PENDING'", operationId) != 1) {
            throw new SQLException("Ledger transaction is not linked to an active economic operation.");
        }
        record(tx, type, from, to, cur, amt, fee, tax, note, operationId);
    }

    private static String shortId(Acct a) { return a.id().length() > 8 ? a.id().substring(0, 8) : a.id(); }

    public static void transfer(Tx tx, Acct from, Acct to, String cur, BigDecimal amt, String type, String note) throws SQLException {
        transferInternal(tx, from, to, cur, amt, type, note, null);
    }

    /**
     * Executes a transfer at most once for a stable caller-supplied key. The receipt,
     * balance changes, and ledger row commit or roll back together. Returns false when
     * the same request was already committed.
     */
    public static boolean transferOnce(Tx tx, Acct from, Acct to, String cur, BigDecimal amt,
                                       String type, String note, String operationId) throws SQLException {
        BigDecimal scaled = validateTransfer(from, to, cur, amt);
        lockBalances(tx, cur, from, to);
        String fingerprint = OperationStore.fingerprint("TRANSFER", from.type(), from.id(), to.type(), to.id(),
                cur, scaled.toPlainString(), type, note);
        if (!OperationStore.begin(tx, operationId, "LEDGER_TRANSFER", fingerprint)) return false;
        transferInternal(tx, from, to, cur, scaled, type, note, operationId);
        OperationStore.complete(tx, operationId, "LEDGER_TRANSFER");
        return true;
    }

    /** Transfers under an already-pending outer operation receipt. */
    public static void transferLinked(Tx tx, Acct from, Acct to, String cur, BigDecimal amount,
                                      String type, String note, String operationId) throws SQLException {
        if (operationId == null || operationId.isBlank()
                || Sql.count(tx, "SELECT COUNT(*) FROM economic_operations WHERE operation_id=? AND state='PENDING'", operationId) != 1) {
            throw new SQLException("Transfer is not linked to an active economic operation.");
        }
        BigDecimal scaled = validateTransfer(from, to, cur, amount);
        lockBalances(tx, cur, from, to);
        transferInternal(tx, from, to, cur, scaled, type, note, operationId);
    }

    private static BigDecimal validateTransfer(Acct from, Acct to, String cur, BigDecimal amount) {
        if (cur == null || !SourceEconomyPlugin.get().currencies().exists(cur)) throw new EcoException("unknown-currency", cur);
        if (from == null || to == null || from.equals(to) || amount == null) throw new EcoException("invalid-amount");
        BigDecimal scaled = Money.scale(cur, amount);
        if (scaled.signum() <= 0) throw new EcoException("invalid-amount");
        return scaled;
    }

    private static void transferInternal(Tx tx, Acct from, Acct to, String cur, BigDecimal amount,
                                         String type, String note, String operationId) throws SQLException {
        BigDecimal scaled = validateTransfer(from, to, cur, amount);
        lockBalances(tx, cur, from, to);
        add(tx, from, cur, scaled.negate());
        add(tx, to, cur, scaled);
        record(tx, type, from, to, cur, scaled, BigDecimal.ZERO, BigDecimal.ZERO, note, operationId);
    }

    /**
     * Payer pays gross; payee receives gross minus commission and progressive tax; the fees go to the treasury.
     * taxSubject null means no tax is applied.
     */
    public static Settlement settle(Tx tx, Acct payer, Acct payee, String cur, BigDecimal gross, BigDecimal commissionPct,
                                    String taxKind, UUID taxSubject, String type, String note) throws SQLException {
        return settleInternal(tx, payer, payee, cur, gross, commissionPct, taxKind, taxSubject, type, note, null);
    }

    public static Settlement settleLinked(Tx tx, Acct payer, Acct payee, String cur, BigDecimal gross,
                                           BigDecimal commissionPct, String taxKind, UUID taxSubject,
                                           String type, String note, String operationId) throws SQLException {
        if (operationId == null || operationId.isBlank()
                || Sql.count(tx, "SELECT COUNT(*) FROM economic_operations WHERE operation_id=? AND state='PENDING'", operationId) != 1) {
            throw new SQLException("Settlement is not linked to an active economic operation.");
        }
        return settleInternal(tx, payer, payee, cur, gross, commissionPct, taxKind, taxSubject, type, note, operationId);
    }



    /** Idempotent settlement counterpart of transferOnce. */
    public record OnceSettlement(Settlement settlement, boolean applied) {}

    public static boolean settleOnce(Tx tx, Acct payer, Acct payee, String cur, BigDecimal gross,
                                     BigDecimal commissionPct, String taxKind, UUID taxSubject,
                                     String type, String note, String operationId) throws SQLException {
        return settleOnceDetailed(tx, payer, payee, cur, gross, commissionPct, taxKind, taxSubject,
                type, note, operationId).applied();
    }

    public static Settlement settleOnceResult(Tx tx, Acct payer, Acct payee, String cur, BigDecimal gross,
                                              BigDecimal commissionPct, String taxKind, UUID taxSubject,
                                              String type, String note, String operationId) throws SQLException {
        return settleOnceDetailed(tx, payer, payee, cur, gross, commissionPct, taxKind, taxSubject,
                type, note, operationId).settlement();
    }

    private static OnceSettlement settleOnceDetailed(Tx tx, Acct payer, Acct payee, String cur, BigDecimal gross,
                                                      BigDecimal commissionPct, String taxKind, UUID taxSubject,
                                                      String type, String note, String operationId) throws SQLException {
        if (cur == null || !SourceEconomyPlugin.get().currencies().exists(cur)) throw new EcoException("unknown-currency", cur);
        if (payer == null || payee == null || payer.equals(payee) || gross == null) throw new EcoException("invalid-amount");
        BigDecimal scaled = Money.scale(cur, gross);
        if (scaled.signum() <= 0) throw new EcoException("invalid-amount");
        BigDecimal rate = commissionPct == null ? BigDecimal.ZERO : commissionPct;
        if (rate.signum() < 0 || rate.compareTo(BigDecimal.valueOf(100)) > 0) throw new EcoException("invalid-number");
        lockBalances(tx, cur, payer, payee, Acct.TREASURY);
        String fingerprint = OperationStore.fingerprint("SETTLEMENT", payer.type(), payer.id(), payee.type(), payee.id(),
                cur, scaled.toPlainString(), rate.toPlainString(), taxKind, taxSubject == null ? "" : taxSubject.toString(),
                type, note);
        if (!OperationStore.begin(tx, operationId, "LEDGER_SETTLEMENT", fingerprint)) {
            String stored = OperationStore.result(tx, operationId);
            if (stored == null) throw new EcoException("operation-incomplete");
            String[] fields = stored.split("\\|", 4);
            if (fields.length != 4) throw new EcoException("operation-incomplete");
            try {
                Settlement prior = new Settlement(new BigDecimal(fields[0]), new BigDecimal(fields[1]),
                        new BigDecimal(fields[2]), new BigDecimal(fields[3]));
                return new OnceSettlement(prior, false);
            } catch (NumberFormatException invalid) {
                throw new EcoException("operation-incomplete");
            }
        }
        Settlement settlement = settleInternal(tx, payer, payee, cur, scaled, rate, taxKind, taxSubject, type, note, operationId);
        OperationStore.complete(tx, operationId, settlement.gross().toPlainString() + "|"
                + settlement.commission().toPlainString() + "|" + settlement.tax().toPlainString() + "|"
                + settlement.net().toPlainString());
        return new OnceSettlement(settlement, true);
    }

    private static Settlement settleInternal(Tx tx, Acct payer, Acct payee, String cur, BigDecimal gross,
                                              BigDecimal commissionPct, String taxKind, UUID taxSubject,
                                              String type, String note, String operationId) throws SQLException {
        if (cur == null || !SourceEconomyPlugin.get().currencies().exists(cur)) throw new EcoException("unknown-currency", cur);
        if (payer == null || payee == null || payer.equals(payee) || gross == null) throw new EcoException("invalid-amount");
        gross = Money.scale(cur, gross);
        if (gross.signum() <= 0) throw new EcoException("invalid-amount");
        BigDecimal rate = commissionPct == null ? BigDecimal.ZERO : commissionPct;
        if (rate.signum() < 0 || rate.compareTo(BigDecimal.valueOf(100)) > 0) throw new EcoException("invalid-number");
        lockBalances(tx, cur, payer, payee, Acct.TREASURY);
        BigDecimal commission = rate.signum() == 0 ? BigDecimal.ZERO : Money.scale(cur, Money.pct(gross, rate));
        BigDecimal tax = BigDecimal.ZERO;
        if (taxKind != null && taxSubject != null) tax = Money.scale(cur, Taxes.compute(tx, taxKind, cur, gross, taxSubject));
        Fees fees = capFees(gross, commission, tax);
        commission = fees.fee();
        tax = fees.tax();
        BigDecimal net = fees.net();
        add(tx, payer, cur, gross.negate());
        if (net.signum() > 0) add(tx, payee, cur, net);
        BigDecimal totalFees = commission.add(tax);
        if (totalFees.signum() > 0) add(tx, Acct.TREASURY, cur, totalFees);
        record(tx, type, payer, payee, cur, gross, commission, tax, note, operationId);
        return new Settlement(gross, commission, tax, net);
    }
}
