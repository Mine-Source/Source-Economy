package com.minesource.economy.bank;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.ClusterJobGuard;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.OperationStore;
import com.minesource.economy.core.Players;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.Tx;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class BankService {
    private final SourceEconomyPlugin pl;

    public BankService(SourceEconomyPlugin pl) { this.pl = pl; }

    public record Account(String id, String name, String type, String owner, String currency, long created, boolean interest, BigDecimal balance, String role) {
        public boolean canWithdraw() { return "OWNER".equals(role) || "ADMIN".equals(role); }
    }

    static final String SEL = "SELECT a.*, COALESCE((SELECT amount FROM balances b WHERE b.owner_type='BANK' AND b.owner_id=a.id AND b.currency=a.currency),'0') AS bal, ";

    static Account map(ResultSet rs) throws SQLException {
        return new Account(rs.getString("id"), rs.getString("name"), rs.getString("type"), rs.getString("owner"), rs.getString("currency"), rs.getLong("created"),
                rs.getInt("interest_enabled") == 1, new BigDecimal(rs.getString("bal")), rs.getString("role"));
    }

    public CompletableFuture<List<Account>> mine(UUID u) {
        return pl.db().read(tx -> Sql.list(tx, SEL + "m.role AS role FROM bank_accounts a JOIN bank_members m ON m.account=a.id WHERE m.uuid=? ORDER BY a.created", BankService::map, u.toString()));
    }

    public CompletableFuture<List<Account>> all() {
        return pl.db().read(tx -> Sql.list(tx, SEL + "'ADMIN' AS role FROM bank_accounts a ORDER BY a.created", BankService::map));
    }

    public CompletableFuture<Account> get(String id, UUID viewer, boolean admin) {
        return pl.db().read(tx -> load(tx, id, viewer, admin));
    }

    private Account load(Tx tx, String id, UUID viewer, boolean admin) throws SQLException {
        Account a = Sql.one(tx, SEL + "COALESCE((SELECT role FROM bank_members m WHERE m.account=a.id AND m.uuid=?), '') AS role FROM bank_accounts a WHERE a.id=?", BankService::map, viewer.toString(), id);
        if (a == null) throw new EcoException("bank-not-found", id);
        if (admin && a.role().isEmpty()) return new Account(a.id(), a.name(), a.type(), a.owner(), a.currency(), a.created(), a.interest(), a.balance(), "ADMIN");
        if (a.role().isEmpty()) throw new EcoException("no-permission");
        return a;
    }

    /** Locks multiple account rows in a stable order so reciprocal bank transfers cannot deadlock. */
    private void lockAccounts(Tx tx, String... ids) throws SQLException {
        java.util.TreeSet<String> ordered = new java.util.TreeSet<>();
        if (ids != null) for (String id : ids) if (id != null && !id.isBlank()) ordered.add(id);
        if (ordered.isEmpty()) return;
        String placeholders = String.join(",", java.util.Collections.nCopies(ordered.size(), "?"));
        Sql.list(tx, tx.dialect().selectForUpdate(
                        "SELECT id FROM bank_accounts WHERE id IN (" + placeholders + ") ORDER BY id"),
                rs -> rs.getString(1), ordered.toArray());
    }

    /** Locks the account row before any transaction reads and mutates account-scoped state. */
    private Account loadForUpdate(Tx tx, String id, UUID viewer, boolean admin) throws SQLException {
        Account a = Sql.one(tx, tx.dialect().selectForUpdate(
                SEL + "COALESCE((SELECT role FROM bank_members m WHERE m.account=a.id AND m.uuid=?), '') AS role FROM bank_accounts a WHERE a.id=?"),
                BankService::map, viewer.toString(), id);
        if (a == null) throw new EcoException("bank-not-found", id);
        if (admin && a.role().isEmpty()) return new Account(a.id(), a.name(), a.type(), a.owner(), a.currency(), a.created(), a.interest(), a.balance(), "ADMIN");
        if (a.role().isEmpty()) throw new EcoException("no-permission");
        return a;
    }

    public CompletableFuture<String> create(UUID owner, String ownerName, String name, String type, String currency) {
        return create(owner, ownerName, name, type, currency, UUID.randomUUID().toString());
    }

    public CompletableFuture<String> create(UUID owner, String ownerName, String name, String type,
                                            String currency, String operationId) {
        int max = Math.max(0, Math.min(1000, pl.getConfig().getInt("bank.max-accounts", 5)));
        BigDecimal fee = Money.dec(pl.getConfig().getString("bank.creation-fee", "0"), BigDecimal.ZERO);
        if (owner == null || ownerName == null || name == null || name.isBlank() || name.length() > 32
                || (!"PERSONAL".equals(type) && !"SHARED".equals(type)) || !pl.currencies().exists(currency)
                || fee.signum() < 0 || operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-number"));
        }
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("BANK_CREATE", owner.toString(),
                    name, type, currency);
            if (!OperationStore.begin(tx, operationId, "BANK_CREATE", fingerprint)) {
                String previous = OperationStore.result(tx, operationId);
                if (previous == null || previous.isBlank()) throw new EcoException("operation-incomplete");
                return previous;
            }
            if (Sql.count(tx, "SELECT COUNT(*) FROM bank_accounts WHERE owner=?", owner.toString()) >= max) {
                throw new EcoException("bank-limit", max);
            }
            if (fee.signum() > 0) {
                Ledger.transferLinked(tx, Acct.player(owner), Acct.TREASURY, currency, fee,
                        "BANK_FEE", name, operationId);
            }
            Long mx = Sql.one(tx, "SELECT MAX(" + tx.dialect().castInteger("SUBSTR(id,2)") + ") FROM bank_accounts", rs -> rs.getLong(1));
            String id = "B" + ((mx == null || mx < 1000 ? 1000 : mx) + 1);
            Sql.exec(tx, "INSERT INTO bank_accounts(id,name,type,owner,currency,created) VALUES(?,?,?,?,?,?)",
                    id, name, type, owner, currency, Sql.now(tx));
            Sql.exec(tx, "INSERT INTO bank_members(account,uuid,name,role) VALUES(?,?,?,'OWNER')",
                    id, owner, ownerName);
            OperationStore.complete(tx, operationId, id);
            return id;
        });
    }

    public CompletableFuture<Void> deposit(UUID u, String id, BigDecimal amt) {
        return deposit(u, id, amt, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> deposit(UUID u, String id, BigDecimal amt, String operationId) {
        if (u == null || id == null || amt == null || amt.signum() <= 0
                || operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("BANK_DEPOSIT", u.toString(), id, amt.stripTrailingZeros().toPlainString());
            if (!OperationStore.begin(tx, operationId, "BANK_DEPOSIT", fingerprint)) return null;
            Account a = loadForUpdate(tx, id, u, false);
            Ledger.transferLinked(tx, Acct.player(u), Acct.bank(id), a.currency(), amt,
                    "BANK_DEPOSIT", a.name(), operationId);
            OperationStore.complete(tx, operationId, "deposited");
            return null;
        });
    }

    public CompletableFuture<Void> withdraw(UUID u, String id, BigDecimal amt) {
        return withdraw(u, id, amt, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> withdraw(UUID u, String id, BigDecimal amt, String operationId) {
        if (u == null || id == null || amt == null || amt.signum() <= 0
                || operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("BANK_WITHDRAW", u.toString(), id, amt.stripTrailingZeros().toPlainString());
            if (!OperationStore.begin(tx, operationId, "BANK_WITHDRAW", fingerprint)) return null;
            Account a = loadForUpdate(tx, id, u, false);
            if (!a.canWithdraw()) throw new EcoException("bank-no-withdraw");
            Ledger.transferLinked(tx, Acct.bank(id), Acct.player(u), a.currency(), amt,
                    "BANK_WITHDRAW", a.name(), operationId);
            OperationStore.complete(tx, operationId, "withdrawn");
            return null;
        });
    }

    /** target is another bank account id (B1234) or a player name. */
    public CompletableFuture<String> transfer(UUID u, String id, String target, BigDecimal amt) {
        return transfer(u, id, target, amt, UUID.randomUUID().toString());
    }

    public CompletableFuture<String> transfer(UUID u, String id, String target, BigDecimal amt, String operationId) {
        if (u == null || id == null || target == null || target.isBlank() || amt == null || amt.signum() <= 0
                || operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("BANK_TRANSFER", u.toString(), id,
                    target.trim(), amt.stripTrailingZeros().toPlainString());
            if (!OperationStore.begin(tx, operationId, "BANK_TRANSFER", fingerprint)) {
                String previous = OperationStore.result(tx, operationId);
                if (previous == null) throw new EcoException("operation-incomplete");
                return previous;
            }
            String targetBankId = target.matches("(?i)B\\d+") ? target.toUpperCase(java.util.Locale.ROOT) : null;
            if (targetBankId == null) lockAccounts(tx, id);
            else lockAccounts(tx, id, targetBankId);
            Account a = loadForUpdate(tx, id, u, false);
            if (!a.canWithdraw()) throw new EcoException("no-permission");
            Account other = targetBankId != null ? Sql.one(tx,
                    tx.dialect().selectForUpdate(SEL + "'' AS role FROM bank_accounts a WHERE a.id=?"),
                    BankService::map, targetBankId) : null;
            String recipientName;
            if (other != null) {
                if (!other.currency().equals(a.currency())) throw new EcoException("bank-currency-mismatch");
                if (other.id().equals(a.id())) throw new EcoException("pay-self");
                recipientName = other.name();
                Ledger.transferLinked(tx, Acct.bank(id), Acct.bank(other.id()), a.currency(), amt,
                        "BANK_TRANSFER", a.name() + " -> " + other.name(), operationId);
            } else {
                Players.Ref r = Players.require(tx, target);
                recipientName = r.name();
                Ledger.transferLinked(tx, Acct.bank(id), Acct.player(r.uuid()), a.currency(), amt,
                        "BANK_TRANSFER", a.name() + " -> " + r.name(), operationId);
            }
            OperationStore.complete(tx, operationId, recipientName);
            return recipientName;
        });
    }

    public CompletableFuture<List<String[]>> members(String id) {
        return pl.db().read(tx -> Sql.list(tx, "SELECT uuid,name,role FROM bank_members WHERE account=? ORDER BY role", rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3)}, id));
    }

    public CompletableFuture<Void> addMember(UUID actor, String id, String name) {
        return pl.db().tx(tx -> {
            Account a = loadForUpdate(tx, id, actor, false);
            if (!a.role().equals("OWNER")) throw new EcoException("no-permission");
            if (!a.type().equals("SHARED")) throw new EcoException("bank-not-shared");
            int maxMembers = Math.max(1, Math.min(100, pl.getConfig().getInt("bank.max-members", 20)));
            Players.Ref r = Players.require(tx, name);
            if (Sql.count(tx, "SELECT COUNT(*) FROM bank_members WHERE account=?", id) >= maxMembers
                    && Sql.count(tx, "SELECT COUNT(*) FROM bank_members WHERE account=? AND uuid=?", id, r.uuid()) == 0) throw new EcoException("bank-limit", maxMembers);
            Sql.execIgnore(tx, "INSERT INTO bank_members(account,uuid,name,role) VALUES(?,?,?,'MEMBER')", "account,uuid", id, r.uuid(), r.name());
            return null;
        });
    }

    public CompletableFuture<Void> setRole(UUID actor, String id, String member, String role) {
        return pl.db().tx(tx -> {
            Account a = loadForUpdate(tx, id, actor, false);
            if (!a.role().equals("OWNER")) throw new EcoException("no-permission");
            if (member.equals(a.owner())) throw new EcoException("bank-owner-fixed");
            if (role == null) {
                Sql.exec(tx, "DELETE FROM bank_members WHERE account=? AND uuid=?", id, member);
            } else {
                if (!"ADMIN".equals(role) && !"MEMBER".equals(role)) throw new EcoException("invalid-number");
                if (Sql.count(tx, "SELECT COUNT(*) FROM bank_members WHERE account=? AND uuid=?", id, member) == 0) throw new EcoException("player-not-found", member);
                Sql.exec(tx, "UPDATE bank_members SET role=? WHERE account=? AND uuid=?", role, id, member);
            }
            return null;
        });
    }

    /** Owner closes the account; remaining funds go to the owner's wallet. */
    public CompletableFuture<Void> close(UUID actor, String id, boolean admin) {
        return close(actor, id, admin, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> close(UUID actor, String id, boolean admin, String operationId) {
        if (actor == null || id == null || id.isBlank() || operationId == null
                || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("BANK_CLOSE", actor.toString(), id, Boolean.toString(admin));
            if (!OperationStore.begin(tx, operationId, "BANK_CLOSE", fingerprint)) return null;
            Account a = loadForUpdate(tx, id, actor, admin);
            if (!a.role().equals("OWNER") && !admin) throw new EcoException("no-permission");
            if (a.balance().signum() > 0) {
                Ledger.transferLinked(tx, Acct.bank(id), Acct.player(a.owner()), a.currency(), a.balance(),
                        "BANK_CLOSE", a.name(), operationId);
            }
            Sql.exec(tx, "DELETE FROM bank_members WHERE account=?", id);
            Sql.exec(tx, "DELETE FROM bank_accounts WHERE id=?", id);
            if (admin) Audit.log(tx, actor.toString(), "bank.close", id, a.name());
            OperationStore.complete(tx, operationId, "closed");
            return null;
        });
    }

    public CompletableFuture<Void> toggleInterest(String actor, String id) {
        return pl.db().tx(tx -> {
            Sql.exec(tx, "UPDATE bank_accounts SET interest_enabled=1-interest_enabled WHERE id=?", id);
            Audit.log(tx, actor, "bank.interest.toggle", id, "");
            return null;
        });
    }

    public record Line(long ts, String type, boolean incoming, BigDecimal amount, String note) {}

    public CompletableFuture<List<Line>> statement(String id) {
        return pl.db().read(tx -> Sql.list(tx, "SELECT ts,type,from_type,from_id,amount,note FROM transactions WHERE (from_type='BANK' AND from_id=?) OR (to_type='BANK' AND to_id=?) ORDER BY id DESC LIMIT 200",
                rs -> new Line(rs.getLong(1), rs.getString(2), !(rs.getString(3).equals("BANK") && rs.getString(4).equals(id)), new BigDecimal(rs.getString(5)), rs.getString(6)), id, id));
    }

    /**
     * Pays optional, treasury-funded interest at most once per persisted interval.
     * SYSTEM is never used as a source: interest must not mint currency.
     */
    public void payInterest() {
        if (!pl.getConfig().getBoolean("bank.interest.enabled", false)) return;

        long intervalMinutes = Math.max(1440L, Math.min(525600L,
                pl.getConfig().getLong("bank.interest.interval-minutes", 1440L)));
        long intervalMillis = intervalMinutes * 60_000L;

        BigDecimal personalRate = Money.dec(pl.getConfig().getString("bank.interest.personal-percent", "0.02"), BigDecimal.ZERO)
                .max(BigDecimal.ZERO).min(BigDecimal.valueOf(100));
        BigDecimal sharedRate = Money.dec(pl.getConfig().getString("bank.interest.shared-percent", "0.01"), BigDecimal.ZERO)
                .max(BigDecimal.ZERO).min(BigDecimal.valueOf(100));
        BigDecimal principalCap = Money.dec(pl.getConfig().getString("bank.interest.max-balance", "1000000"), BigDecimal.ZERO)
                .max(BigDecimal.ZERO);
        BigDecimal payoutCap = Money.dec(pl.getConfig().getString("bank.interest.max-payout-per-account", "1000"), BigDecimal.ZERO)
                .max(BigDecimal.ZERO);

        if (principalCap.signum() <= 0 || payoutCap.signum() <= 0
                || (personalRate.signum() <= 0 && sharedRate.signum() <= 0)) return;

        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "bank:interest");
            if (guard == null) return null;
            try (guard) {
            long now = Sql.now(tx);
            long periodKey = Math.floorDiv(now, intervalMillis);
            List<Account> accounts = new ArrayList<>(Sql.list(tx,
                    tx.dialect().selectForUpdate(SEL + "'' AS role FROM bank_accounts a WHERE a.interest_enabled=1 ORDER BY a.id"),
                    BankService::map));
            accounts.removeIf(account -> account.balance().signum() <= 0);
            if (!accounts.isEmpty()) {
                int offset = (int) Math.floorMod(periodKey, (long) accounts.size());
                Collections.rotate(accounts, -offset);
            }
            for (Account account : accounts) {

                BigDecimal rate = account.type().equals("SHARED") ? sharedRate : personalRate;
                BigDecimal principal = account.balance().min(principalCap);
                BigDecimal requested = Money.scale(account.currency(), Money.pct(principal, rate)).min(payoutCap);
                if (requested.signum() <= 0) continue;

                BigDecimal treasuryFunds = Ledger.bal(tx, Acct.TREASURY, account.currency()).max(BigDecimal.ZERO);
                // Apply currency precision after every cap; a config payout cap may contain
                // more decimals than the account currency and must match the ledger amount.
                BigDecimal paid = Money.scale(account.currency(), requested.min(treasuryFunds).min(payoutCap));
                if (paid.signum() <= 0) continue;

                // Do not consume this period when the treasury cannot fund any payout.
                // The next scheduled run may pay it if funds arrive before the period ends.
                // A prior legacy or current receipt already paid this account for the period.
                // Check it before constructing the idempotency fingerprint: Treasury funds may
                // have changed since the original payout, but that must not turn a valid retry
                // into an operation-id conflict.
                if (Sql.count(tx, "SELECT COUNT(*) FROM bank_interest_runs WHERE account=? AND period_key=?",
                        account.id(), periodKey) > 0) continue;

                String operationId = "bank-interest:" + account.id() + ":" + periodKey;
                String fingerprint = OperationStore.fingerprint("BANK_INTEREST", account.id(),
                        Long.toString(periodKey), account.currency(), paid.stripTrailingZeros().toPlainString());
                if (!OperationStore.begin(tx, operationId, "BANK_INTEREST", fingerprint)) continue;

                int claimed = Sql.execIgnore(tx,
                        "INSERT INTO bank_interest_runs(account,period_key,currency,amount,ts,operation_id) VALUES(?,?,?,?,?,?)",
                        "account,period_key", account.id(), periodKey, account.currency(), paid, now, operationId);
                if (claimed != 1) throw new SQLException("Bank interest period could not be claimed: " + account.id());

                Ledger.transferLinked(tx, Acct.TREASURY, Acct.bank(account.id()), account.currency(),
                        paid, "BANK_INTEREST", "interés financiado por tesorería", operationId);
                OperationStore.complete(tx, operationId, paid.toPlainString());
            }
            return null;
            }
        });
    }
}
