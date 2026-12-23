package com.minesource.economy.eco;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.Currency;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.OperationStore;
import com.minesource.economy.core.Players;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.SqlDialect;
import com.minesource.economy.core.Taxes;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

public final class EconomyService {
    private final SourceEconomyPlugin pl;

    public EconomyService(SourceEconomyPlugin pl) { this.pl = pl; }

    public record PayResult(UUID to, String toName, String currency, BigDecimal amount, BigDecimal fee, BigDecimal tax) {}
    public record TxRow(long id, long ts, String type, String fromType, String fromId, String toType, String toId,
                        String currency, BigDecimal amount, BigDecimal fee, BigDecimal tax, String note, String fromName, String toName) {}
    public record Top(String uuid, String name, BigDecimal amount) {}
    public record AuditRow(long id, long ts, String actor, String action, String target, String detail) {}

    public CompletableFuture<PayResult> pay(Player from, String toName, String curId, BigDecimal amount) {
        return pay(from, toName, curId, amount, UUID.randomUUID().toString());
    }

    public CompletableFuture<PayResult> pay(Player from, String toName, String curId, BigDecimal amount, String operationId) {
        if (from == null || toName == null || amount == null || operationId == null
                || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        UUID fromId = from.getUniqueId();
        UUID taxSubject = Taxes.subject(from);
        String fromName = from.getName();
        return pl.db().tx(tx -> {
            Currency cur = pl.currencies().get(curId);
            if (cur == null) throw new EcoException("unknown-currency", curId);
            if (!cur.transferable()) throw new EcoException("currency-not-transferable", cur.name());
            BigDecimal amt = Money.scale(cur.id(), amount);
            BigDecimal min = Money.dec(pl.getConfig().getString("economy.min-transfer", "0.01"), BigDecimal.ZERO);
            if (amt.signum() <= 0 || amt.compareTo(min) < 0) throw new EcoException("invalid-amount");
            Players.Ref to = Players.require(tx, toName);
            if (to.uuid().equals(fromId)) throw new EcoException("pay-self");
            String fingerprint = OperationStore.fingerprint("PLAYER_PAY", fromId.toString(), to.uuid().toString(),
                    cur.id(), amt.toPlainString());
            if (!OperationStore.begin(tx, operationId, "PLAYER_PAY", fingerprint)) {
                String stored = OperationStore.result(tx, operationId);
                if (stored == null) throw new EcoException("operation-incomplete");
                String[] fields = stored.split("\\|", 6);
                if (fields.length != 6) throw new EcoException("operation-incomplete");
                try {
                    String recipientName = new String(java.util.Base64.getUrlDecoder().decode(fields[1]),
                            java.nio.charset.StandardCharsets.UTF_8);
                    return new PayResult(UUID.fromString(fields[0]), recipientName, fields[2],
                            new BigDecimal(fields[3]), new BigDecimal(fields[4]), new BigDecimal(fields[5]));
                } catch (RuntimeException invalid) {
                    throw new EcoException("operation-incomplete");
                }
            }
            BigDecimal feePct = Money.dec(pl.getConfig().getString("economy.transfer-fee-percent", "0"), BigDecimal.ZERO);
            if (feePct.signum() < 0 || feePct.compareTo(BigDecimal.valueOf(100)) > 0) throw new EcoException("invalid-number");
            BigDecimal fee = feePct.signum() > 0 ? Money.scale(cur.id(), Money.pct(amt, feePct)) : BigDecimal.ZERO;
            BigDecimal tax = Money.scale(cur.id(), Taxes.compute(tx, "TRANSFER", cur.id(), amt, taxSubject));
            // The sender pays the transfer plus fees, but combined fees can never exceed the transfer amount.
            Ledger.Fees fees = Ledger.capFees(amt, fee, tax);
            fee = fees.fee();
            tax = fees.tax();
            BigDecimal totalFees = fee.add(tax);
            Ledger.add(tx, Acct.player(fromId), cur.id(), amt.add(totalFees).negate());
            Ledger.add(tx, Acct.player(to.uuid()), cur.id(), amt);
            if (totalFees.signum() > 0) Ledger.add(tx, Acct.TREASURY, cur.id(), totalFees);
            Ledger.recordLinked(tx, "PAY", Acct.player(fromId), Acct.player(to.uuid()), cur.id(), amt, fee, tax, "",
                    operationId);
            tx.afterCommit(() -> {
                Player tp = Bukkit.getPlayer(to.uuid());
                if (tp != null) com.minesource.economy.core.Msg.send(tp, "pay-received-cur", Money.fmt(cur.id(), amt), fromName, cur.name());
            });
            PayResult result = new PayResult(to.uuid(), to.name(), cur.id(), amt, fee, tax);
            String encodedName = java.util.Base64.getUrlEncoder().withoutPadding()
                    .encodeToString(to.name().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            OperationStore.complete(tx, operationId, to.uuid() + "|" + encodedName + "|" + cur.id() + "|"
                    + amt.toPlainString() + "|" + fee.toPlainString() + "|" + tax.toPlainString());
            return result;
        });
    }

    /** op: give | take | set */
    public CompletableFuture<BigDecimal> admin(String actor, String op, String targetName, String curId, BigDecimal amount) {
        return admin(actor, op, targetName, curId, amount, UUID.randomUUID().toString());
    }

    public CompletableFuture<BigDecimal> admin(String actor, String op, String targetName, String curId,
                                                BigDecimal amount, String operationId) {
        if (actor == null || op == null || targetName == null || amount == null
                || operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        return pl.db().tx(tx -> {
            Currency cur = pl.currencies().get(curId);
            if (cur == null) throw new EcoException("unknown-currency", curId);
            Players.Ref t = Players.require(tx, targetName);
            Acct account = Acct.player(t.uuid());
            BigDecimal amt = Money.scale(cur.id(), amount);
            if (amt.signum() < 0 || (!op.equals("set") && amt.signum() == 0)) throw new EcoException("invalid-amount");
            if (!List.of("give", "take", "set").contains(op)) throw new EcoException("internal-error");

            String fingerprint = OperationStore.fingerprint("ADMIN_BALANCE", actor, op, t.uuid().toString(),
                    cur.id(), amt.toPlainString());
            if (!OperationStore.begin(tx, operationId, "ADMIN_BALANCE", fingerprint)) {
                String previous = OperationStore.result(tx, operationId);
                if (previous == null) throw new EcoException("operation-incomplete");
                try { return new BigDecimal(previous); }
                catch (NumberFormatException invalid) { throw new EcoException("operation-incomplete"); }
            }

            switch (op) {
                case "give" -> Ledger.transferLinked(tx, Acct.SYSTEM, account, cur.id(), amt, "ADMIN_GIVE", actor, operationId);
                case "take" -> Ledger.transferLinked(tx, account, Acct.SYSTEM, cur.id(), amt, "ADMIN_TAKE", actor, operationId);
                case "set" -> {
                    BigDecimal current = Ledger.bal(tx, account, cur.id());
                    int comparison = amt.compareTo(current);
                    if (comparison > 0) {
                        Ledger.transferLinked(tx, Acct.SYSTEM, account, cur.id(), amt.subtract(current),
                                "ADMIN_SET", actor, operationId);
                    } else if (comparison < 0) {
                        Ledger.transferLinked(tx, account, Acct.SYSTEM, cur.id(), current.subtract(amt),
                                "ADMIN_SET", actor, operationId);
                    }
                }
                default -> throw new EcoException("internal-error");
            }
            Audit.log(tx, actor, "balance." + op, t.name(), cur.id() + " " + amt.toPlainString());
            BigDecimal balance = Ledger.bal(tx, account, cur.id());
            OperationStore.complete(tx, operationId, balance.toPlainString());
            return balance;
        });
    }

    public CompletableFuture<Map<String, BigDecimal>> balances(UUID id) {
        return pl.db().read(tx -> {
            Map<String, BigDecimal> m = new LinkedHashMap<>();
            for (Currency c : pl.currencies().all()) m.put(c.id(), Ledger.bal(tx, Acct.player(id), c.id()));
            return m;
        });
    }

    public CompletableFuture<Map<String, BigDecimal>> balancesByName(String name) {
        return pl.db().read(tx -> {
            Players.Ref r = Players.require(tx, name);
            Map<String, BigDecimal> m = new LinkedHashMap<>();
            for (Currency c : pl.currencies().all()) m.put(c.id(), Ledger.bal(tx, Acct.player(r.uuid()), c.id()));
            return m;
        });
    }

    private static TxRow row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new TxRow(rs.getLong("id"), rs.getLong("ts"), rs.getString("type"), rs.getString("from_type"), rs.getString("from_id"),
                rs.getString("to_type"), rs.getString("to_id"), rs.getString("currency"), Sql.decOr0(rs, "amount"), Sql.decOr0(rs, "fee"), Sql.decOr0(rs, "tax"), rs.getString("note"), rs.getString("fname"), rs.getString("tname"));
    }

    private static int safeLimit(int limit) { return Math.max(1, Math.min(500, limit)); }

    public CompletableFuture<List<TxRow>> history(UUID id, int limit) {
        limit = safeLimit(limit);
        final int bounded = limit;
        return pl.db().read(tx -> Sql.list(tx, "SELECT t.*, pf.name AS fname, pt.name AS tname FROM transactions t LEFT JOIN players pf ON pf.uuid=t.from_id LEFT JOIN players pt ON pt.uuid=t.to_id WHERE t.from_id=? OR t.to_id=? ORDER BY t.id DESC LIMIT ?", EconomyService::row, id.toString(), id.toString(), bounded));
    }

    public CompletableFuture<List<TxRow>> recent(int limit) {
        int bounded = safeLimit(limit);
        return pl.db().read(tx -> Sql.list(tx, "SELECT t.*, pf.name AS fname, pt.name AS tname FROM transactions t LEFT JOIN players pf ON pf.uuid=t.from_id LEFT JOIN players pt ON pt.uuid=t.to_id ORDER BY t.id DESC LIMIT ?", EconomyService::row, bounded));
    }

    public CompletableFuture<List<AuditRow>> audit(int limit) {
        int bounded = safeLimit(limit);
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM audit ORDER BY id DESC LIMIT ?",
                rs -> new AuditRow(rs.getLong("id"), rs.getLong("ts"), rs.getString("actor"), rs.getString("action"), rs.getString("target"), rs.getString("detail")), bounded));
    }

    /** Exact ordering for canonical positive decimal balances; never round through SQLite REAL. */
    /** Exact ordering for canonical positive decimal balances without floating-point conversion. */
    private static String exactBalanceOrder(SqlDialect dialect) {
        String value = "b.amount";
        String position;
        String substring;
        if (dialect == SqlDialect.POSTGRESQL) {
            position = "POSITION('.' IN " + value + ")";
            substring = "SUBSTRING";
        } else if (dialect == SqlDialect.MYSQL || dialect == SqlDialect.MARIADB) {
            position = "LOCATE('.', " + value + ")";
            substring = "SUBSTRING";
        } else {
            position = "INSTR(" + value + ",'.')";
            substring = "SUBSTR";
        }
        String integerPart = dialect == SqlDialect.POSTGRESQL
                ? substring + "(" + value + " FROM 1 FOR " + position + "-1)"
                : substring + "(" + value + ",1," + position + "-1)";
        String fractionPart = dialect == SqlDialect.POSTGRESQL
                ? substring + "(" + value + " FROM " + position + "+1)"
                : substring + "(" + value + "," + position + "+1)";
        String integer = "CASE WHEN " + position + ">0 THEN " + integerPart + " ELSE " + value + " END";
        String trimmedFraction = dialect == SqlDialect.MYSQL || dialect == SqlDialect.MARIADB
                ? "TRIM(TRAILING '0' FROM " + fractionPart + ")"
                : "RTRIM(" + fractionPart + ",'0')";
        String fraction = "CASE WHEN " + position + ">0 THEN " + trimmedFraction + " ELSE '' END";
        String padded = dialect == SqlDialect.MYSQL || dialect == SqlDialect.MARIADB
                ? "SUBSTRING(CONCAT(" + fraction + ",'000000000000000000000000000000'),1,30)"
                : "SUBSTR((" + fraction + " || '000000000000000000000000000000'),1,30)";
        return "LENGTH(" + integer + ") DESC, " + integer + " DESC, " + padded + " DESC";
    }

    public CompletableFuture<List<Top>> top(String cur, int n) {
        int bounded = Math.max(1, Math.min(100, n));
        return pl.db().read(tx -> {
            if (!pl.currencies().exists(cur)) throw new EcoException("unknown-currency", cur);
            return Sql.list(tx, "SELECT b.owner_id, COALESCE(p.name, b.owner_id) AS name, b.amount FROM balances b LEFT JOIN players p ON p.uuid=b.owner_id WHERE b.owner_type='PLAYER' AND b.currency=? ORDER BY " + exactBalanceOrder(tx.dialect()) + " LIMIT ?",
                rs -> new Top(rs.getString(1), rs.getString(2), new BigDecimal(rs.getString(3))), cur, bounded);
        });
    }
}
