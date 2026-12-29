package com.minesource.economy.treasury;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.ClusterJobGuard;
import com.minesource.economy.core.ClusterEvents;
import com.minesource.economy.core.Alerts;
import com.minesource.economy.core.Audit;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.Db;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.OperationStore;
import com.minesource.economy.core.Msg;
import com.minesource.economy.core.Players;
import com.minesource.economy.core.Sql;
import com.minesource.economy.core.Taxes;
import com.minesource.economy.core.Tx;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

public final class TreasuryService {
    private final SourceEconomyPlugin pl;

    public record Budget(long id, String name, String currency, BigDecimal allocated, BigDecimal spent) {
        public BigDecimal left() { return allocated.subtract(spent); }
    }

    public record Subsidy(long id, String name, String targetType, String targetId, String currency, BigDecimal amount, int intervalMin, long lastPaid, boolean active, long budgetId) {}

    public record Reward(long id, String name, String trigger, String key, String currency, BigDecimal amount, String source, int cooldown, boolean active) {}

    public record Project(long id, String name, String description, String currency, BigDecimal cost, String payeeType, String payeeId, String creator, long created, long votingEnds,
                          String status, int yes, int no) {}

    private final Map<String, Long> rewardCooldown = new ConcurrentHashMap<>();
    private volatile List<Reward> rewardCache = new ArrayList<>();

    public TreasuryService(SourceEconomyPlugin pl) { this.pl = pl; }

    // ---------- mappers ----------
    private static Budget budget(ResultSet rs) throws SQLException {
        return new Budget(rs.getLong("id"), rs.getString("name"), rs.getString("currency"), Sql.decOr0(rs, "allocated"), Sql.decOr0(rs, "spent"));
    }

    private static Subsidy subsidy(ResultSet rs) throws SQLException {
        return new Subsidy(rs.getLong("id"), rs.getString("name"), rs.getString("target_type"), rs.getString("target_id"), rs.getString("currency"), Sql.decOr0(rs, "amount"),
                rs.getInt("interval_min"), rs.getLong("last_paid"), rs.getInt("active") == 1, rs.getLong("budget_id"));
    }

    private static Reward reward(ResultSet rs) throws SQLException {
        return new Reward(rs.getLong("id"), rs.getString("name"), rs.getString("trigger_type"), rs.getString("trigger_key"), rs.getString("currency"), Sql.decOr0(rs, "amount"),
                rs.getString("source"), rs.getInt("cooldown_sec"), rs.getInt("active") == 1);
    }

    private static Project project(ResultSet rs) throws SQLException {
        return new Project(rs.getLong("id"), rs.getString("name"), rs.getString("description") == null ? "" : rs.getString("description"), rs.getString("currency"), Sql.decOr0(rs, "cost"),
                rs.getString("payee_type"), rs.getString("payee_id"), rs.getString("creator"), rs.getLong("created"), rs.getLong("voting_ends"), rs.getString("status"),
                rs.getInt("yes_votes"), rs.getInt("no_votes"));
    }

    // ---------- treasury overview ----------
    public CompletableFuture<Map<String, BigDecimal>> balances() {
        return pl.db().read(tx -> {
            Map<String, BigDecimal> m = new LinkedHashMap<>();
            for (var c : pl.currencies().all()) m.put(c.id(), Ledger.bal(tx, Acct.TREASURY, c.id()));
            return m;
        });
    }

    /** Collected by the treasury during the last `sinceMs`, grouped by transaction type (all currencies of `cur`). */
    public CompletableFuture<Map<String, BigDecimal>> collection(String cur, long since) {
        return pl.db().read(tx -> {
            Map<String, BigDecimal> m = new LinkedHashMap<>();
            for (String[] r : Sql.list(tx, "SELECT type, fee, tax, amount, to_type FROM transactions WHERE ts>=? AND currency=?",
                    rs -> new String[]{rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5)}, since, cur)) {
                BigDecimal fee = Money.dec(r[1], BigDecimal.ZERO).add(Money.dec(r[2], BigDecimal.ZERO));
                if ("TREASURY".equals(r[4])) m.merge(r[0] + " (directo)", Money.dec(r[3], BigDecimal.ZERO), BigDecimal::add);
                else if (fee.signum() > 0) m.merge(r[0], fee, BigDecimal::add);
            }
            return m;
        });
    }

    public CompletableFuture<Void> deposit(Player p, String cur, BigDecimal amt) {
        return deposit(p, cur, amt, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> deposit(Player p, String cur, BigDecimal amt, String operationId) {
        if (p == null || cur == null || amt == null || amt.signum() <= 0
                || !pl.currencies().exists(cur) || operationId == null
                || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        UUID owner = p.getUniqueId();
        String actor = p.getName();
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("TREASURY_DEPOSIT", owner.toString(),
                    cur, amt.stripTrailingZeros().toPlainString());
            if (!OperationStore.begin(tx, operationId, "TREASURY_DEPOSIT", fingerprint)) return null;
            Ledger.transferLinked(tx, Acct.player(owner), Acct.TREASURY, cur, amt,
                    "TREASURY_DEPOSIT", actor, operationId);
            OperationStore.complete(tx, operationId, "deposited");
            return null;
        });
    }

    /** Admin payout. Reuse operationId to resume the same payout after an uncertain response. */
    public CompletableFuture<Void> payout(Player admin, String target, String cur, BigDecimal amt,
                                          long budgetId, String note) {
        return payout(admin, target, cur, amt, budgetId, note, UUID.randomUUID().toString());
    }

    public CompletableFuture<Void> payout(Player admin, String target, String cur, BigDecimal amt,
                                          long budgetId, String note, String operationId) {
        if (admin == null || target == null || target.isBlank() || cur == null || amt == null || amt.signum() <= 0
                || !pl.currencies().exists(cur) || budgetId < 0 || operationId == null
                || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        String actor = admin.getName();
        return pl.db().tx(tx -> {
            String fingerprint = OperationStore.fingerprint("TREASURY_PAYOUT", actor, target.trim(), cur,
                    amt.stripTrailingZeros().toPlainString(), Long.toString(budgetId), note);
            if (!OperationStore.begin(tx, operationId, "TREASURY_PAYOUT", fingerprint)) return null;
            Players.Ref recipient = Players.require(tx, target);
            spend(tx, budgetId, cur, amt);
            Ledger.transferLinked(tx, Acct.TREASURY, Acct.player(recipient.uuid()), cur, amt,
                    "TREASURY_PAYOUT", note, operationId);
            Audit.log(tx, actor, "treasury.payout", recipient.name(), Money.plain(cur, amt) + " " + note);
            OperationStore.complete(tx, operationId, recipient.uuid().toString());
            return null;
        });
    }

    private void spend(Tx tx, long budgetId, String cur, BigDecimal amt) throws SQLException {
        if (budgetId <= 0) return;
        Budget b = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM treasury_budgets WHERE id=?"), TreasuryService::budget, budgetId);
        if (b == null) throw new EcoException("budget-gone");
        if (!b.currency().equals(cur)) throw new EcoException("budget-currency");
        if (b.left().compareTo(amt) < 0) throw new EcoException("budget-exceeded");
        Sql.exec(tx, "UPDATE treasury_budgets SET spent=? WHERE id=?", b.spent().add(amt), budgetId);
    }

    // ---------- budgets ----------
    public CompletableFuture<List<Budget>> budgets() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM treasury_budgets ORDER BY name", TreasuryService::budget));
    }

    public CompletableFuture<Void> createBudget(Player p, String name, String cur, BigDecimal allocated) {
        if (p == null || name == null || cur == null || allocated == null || !pl.currencies().exists(cur)
                || name.trim().isEmpty() || name.trim().length() > 48 || allocated.signum() <= 0) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        String actor = p.getName();
        String safeName = name.trim();
        BigDecimal scaledAllocation = Money.scale(cur, allocated);
        if (scaledAllocation.signum() <= 0) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        return pl.db().tx(tx -> {
            if (Sql.count(tx, "SELECT COUNT(*) FROM treasury_budgets WHERE " + tx.dialect().lower("name") + "=" + tx.dialect().lower("?"), safeName) > 0) throw new EcoException("budget-exists");
            Sql.exec(tx, "INSERT INTO treasury_budgets(name,currency,allocated,spent,created) VALUES(?,?,?,'0',?)", safeName, cur, scaledAllocation, Sql.now(tx));
            Audit.log(tx, actor, "budget.create", safeName, Money.plain(cur, allocated));
            return null;
        });
    }

    public CompletableFuture<Void> setBudget(Player p, long id, BigDecimal allocated, boolean resetSpent) {
        if (p == null || id <= 0 || allocated == null || allocated.signum() <= 0) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        String actor = p.getName();
        return pl.db().tx(tx -> {
            Budget b = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM treasury_budgets WHERE id=?"), TreasuryService::budget, id);
            if (b == null) throw new EcoException("budget-gone");
            BigDecimal scaled = Money.scale(b.currency(), allocated);
            if (scaled.signum() <= 0) throw new EcoException("invalid-amount");
            if (!resetSpent && scaled.compareTo(b.spent()) < 0) throw new EcoException("budget-exceeded");
            Sql.exec(tx, "UPDATE treasury_budgets SET allocated=?, spent=? WHERE id=?", scaled, resetSpent ? BigDecimal.ZERO : b.spent(), id);
            Audit.log(tx, actor, "budget.set", b.name(), Money.plain(b.currency(), scaled));
            return null;
        });
    }

    public CompletableFuture<Void> deleteBudget(Player p, long id) {
        if (p == null || id <= 0) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        String actor = p.getName();
        return pl.db().tx(tx -> {
            Sql.exec(tx, "UPDATE subsidies SET budget_id=0 WHERE budget_id=?", id);
            Sql.exec(tx, "DELETE FROM treasury_budgets WHERE id=?", id);
            Audit.log(tx, actor, "budget.delete", String.valueOf(id), "");
            return null;
        });
    }

    // ---------- subsidies ----------
    public CompletableFuture<List<Subsidy>> subsidies() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM subsidies ORDER BY id DESC", TreasuryService::subsidy));
    }

    public CompletableFuture<Void> createSubsidy(Player p, String targetType, String target, String cur, BigDecimal amount, int intervalMin, long budgetId) {
        if (p == null || targetType == null || target == null || target.isBlank() || cur == null || amount == null
                || !pl.currencies().exists(cur) || amount.signum() <= 0 || intervalMin <= 0
                || intervalMin > 525_600 || budgetId < 0) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        String safeType = targetType.trim().toUpperCase(java.util.Locale.ROOT);
        String safeTarget = target.trim();
        String actor = p.getName();
        BigDecimal scaledAmount = Money.scale(cur, amount);
        if (scaledAmount.signum() <= 0) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        return pl.db().tx(tx -> {
            if (budgetId > 0) {
                Budget budget = Sql.one(tx, "SELECT * FROM treasury_budgets WHERE id=?", TreasuryService::budget, budgetId);
                if (budget == null) throw new EcoException("budget-gone");
                if (!budget.currency().equals(cur)) throw new EcoException("budget-currency");
            }
            String tid, label;
            switch (safeType) {
                case "PLAYER" -> { Players.Ref r = Players.require(tx, safeTarget); tid = r.uuid().toString(); label = r.name(); }
                case "COMPANY" -> {
                    if (Sql.count(tx, "SELECT COUNT(*) FROM companies WHERE id=? AND active=1", safeTarget.toLowerCase()) == 0) throw new EcoException("company-gone");
                    tid = safeTarget.toLowerCase(); label = tid;
                }
                case "BANK" -> {
                    if (Sql.count(tx, "SELECT COUNT(*) FROM bank_accounts WHERE id=?", safeTarget.toUpperCase()) == 0) throw new EcoException("bank-gone");
                    tid = safeTarget.toUpperCase(); label = tid;
                }
                default -> throw new EcoException("invalid-number");
            }
            Sql.exec(tx, "INSERT INTO subsidies(name,target_type,target_id,currency,amount,interval_min,last_paid,active,budget_id) VALUES(?,?,?,?,?,?,?,1,?)",
                    safeType + ":" + label, safeType, tid, cur, scaledAmount, intervalMin, Sql.now(tx), budgetId);
            Audit.log(tx, actor, "subsidy.create", label, Money.plain(cur, amount) + "/" + intervalMin + "min");
            return null;
        });
    }

    public CompletableFuture<Void> toggleSubsidy(long id) {
        if (id <= 0) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        return pl.db().tx(tx -> { Sql.exec(tx, "UPDATE subsidies SET active=1-active WHERE id=?", id); return null; });
    }

    public CompletableFuture<Void> deleteSubsidy(Player p, long id) {
        if (p == null || id <= 0) return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        String actor = p.getName();
        return pl.db().tx(tx -> { Sql.exec(tx, "DELETE FROM subsidies WHERE id=?", id); Audit.log(tx, actor, "subsidy.delete", String.valueOf(id), ""); return null; });
    }

    /** Periodic job: pays due subsidies from the treasury. */
    public void paySubsidies() {
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "treasury:subsidies");
            if (guard == null) return null;
            try (guard) {
            long now = Sql.now(tx);
            for (Subsidy s : Sql.list(tx, tx.dialect().selectForUpdate("SELECT * FROM subsidies WHERE active=1 ORDER BY id"), TreasuryService::subsidy)) {
                if (s.lastPaid() + s.intervalMin() * 60_000L > now) continue;
                Tx.Mark mk = tx.savepoint("sub");
                String operationId = "subsidy:" + s.id() + ":" + s.lastPaid();
                try {
                    String fingerprint = OperationStore.fingerprint("SUBSIDY", Long.toString(s.id()),
                            Long.toString(s.lastPaid()), s.targetType(), s.targetId(),
                            s.currency(), s.amount().toPlainString());
                    if (!OperationStore.begin(tx, operationId, "SUBSIDY", fingerprint)) {
                        Sql.exec(tx, "UPDATE subsidies SET last_paid=? WHERE id=?", now, s.id());
                        tx.release(mk);
                        continue;
                    }
                    spend(tx, s.budgetId(), s.currency(), s.amount());
                    Acct to = new Acct(s.targetType(), s.targetId());
                    Ledger.transferLinked(tx, Acct.TREASURY, to, s.currency(), s.amount(),
                            "SUBSIDY", s.name(), operationId);
                    Sql.exec(tx, "UPDATE subsidies SET last_paid=? WHERE id=?", now, s.id());
                    if (s.targetType().equals("COMPANY")) {
                        Sql.exec(tx, "INSERT INTO company_ledger(company,ts,kind,amount,note) VALUES(?,?,'SUBSIDY',?,?)",
                                s.targetId(), now, s.amount(), "subsidio");
                    }
                    if (s.targetType().equals("PLAYER")) {
                        UUID pu = UUID.fromString(s.targetId());
                        tx.afterCommit(() -> {
                            Player pp = Bukkit.getPlayer(pu);
                            if (pp != null) Msg.send(pp, "subsidy-received", Money.fmt(s.currency(), s.amount()));
                        });
                    }
                    OperationStore.complete(tx, operationId, "paid");
                    tx.release(mk);
                } catch (EcoException e) {
                    tx.rollbackTo(mk);
                    Sql.exec(tx, "UPDATE subsidies SET last_paid=? WHERE id=?", now, s.id());
                    Alerts.raise(tx, "WARN", "subsidy-failed", s.name() + ": " + e.getMessage());
                }
            }
            return null;
            }
        });
    }

    // ---------- rewards ----------
    public CompletableFuture<List<Reward>> rewards() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM rewards ORDER BY id DESC", TreasuryService::reward));
    }

    public CompletableFuture<Void> reloadRewards() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM rewards WHERE active=1", TreasuryService::reward)).thenAccept(l -> rewardCache = l);
    }

    public CompletableFuture<Void> createReward(Player p, String name, String trigger, String key,
                                                   String cur, BigDecimal amount, String source, int cooldown) {
        if (p == null || name == null || trigger == null || key == null || cur == null
                || amount == null || source == null) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        String safeName = name.trim();
        String safeTrigger = trigger.trim().toUpperCase(java.util.Locale.ROOT);
        String safeKey = key.trim().toUpperCase(java.util.Locale.ROOT);
        String safeSource = source.trim().toUpperCase(java.util.Locale.ROOT);
        String safeCurrency = cur.trim().toUpperCase(java.util.Locale.ROOT);
        if (safeName.isBlank() || safeName.length() > 48 || !List.of("JOIN", "KILL_MOB", "BREAK").contains(safeTrigger)
                || !safeKey.isEmpty() && !safeKey.equals("*") && !safeKey.matches("[A-Z0-9_:-]{1,64}")
                || !safeTrigger.equals("JOIN") && safeKey.isEmpty()
                || !List.of("SYSTEM", "TREASURY").contains(safeSource)
                || !pl.currencies().exists(safeCurrency)
                || cooldown < 0 || cooldown > 31_536_000 || amount.signum() <= 0) {
            return CompletableFuture.failedFuture(new EcoException("invalid-amount"));
        }
        int safeCooldown = Math.max(cooldown, 1);
        String actor = p.getName();
        return pl.db().tx(tx -> {
            BigDecimal scaled = Money.scale(safeCurrency, amount);
            if (scaled.signum() <= 0) throw new EcoException("invalid-amount");
            Sql.exec(tx, "INSERT INTO rewards(name,trigger_type,trigger_key,currency,amount,source,cooldown_sec,active) VALUES(?,?,?,?,?,?,?,1)",
                    safeName, safeTrigger, safeKey, safeCurrency, scaled, safeSource, safeCooldown);
            Audit.log(tx, actor, "reward.create", safeName, safeTrigger + ":" + safeKey);
            ClusterEvents.publish(tx, pl, "TREASURY_REWARDS_RELOAD", "");
            return null;
        }).thenCompose(v -> reloadRewards());
    }

    public CompletableFuture<Void> toggleReward(long id) {
        return pl.db().tx(tx -> {
            Sql.exec(tx, "UPDATE rewards SET active=1-active WHERE id=?", id);
            ClusterEvents.publish(tx, pl, "TREASURY_REWARDS_RELOAD", "");
            return null;
        }).thenCompose(v -> reloadRewards());
    }

    public CompletableFuture<Void> deleteReward(Player p, long id) {
        String actor = p.getName();
        return pl.db().tx(tx -> {
            Sql.exec(tx, "DELETE FROM reward_cooldowns WHERE reward_id=?", id);
            Sql.exec(tx, "DELETE FROM rewards WHERE id=?", id);
            Audit.log(tx, actor, "reward.delete", String.valueOf(id), "");
            ClusterEvents.publish(tx, pl, "TREASURY_REWARDS_RELOAD", "");
            return null;
        }).thenRun(() -> rewardCooldown.keySet().removeIf(k -> k.startsWith(id + ":")))
                .thenCompose(v -> reloadRewards());
    }

    /** Called from game events (main thread). key is entity type / material / "" for JOIN. */
    public void trigger(Player p, String trigger, String key) {
        if (p == null || trigger == null || key == null) return;
        List<Reward> rs = rewardCache;
        if (rs.isEmpty()) return;
        long now = System.currentTimeMillis();
        UUID u = p.getUniqueId();
        boolean clustered = pl.getConfig().getBoolean("database.cluster.enabled", false);
        // A node-local cache cannot decide a shared cooldown; SQL is authoritative in cluster mode.
        if (rewardCooldown.size() > 20_000) rewardCooldown.clear();
        for (Reward r : rs) {
            if (!r.trigger().equals(trigger)) continue;
            if (!r.key().equals("*") && !r.key().equalsIgnoreCase(key)) continue;
            String ck = r.id() + ":" + u;
            long cooldownMs = Math.max(r.cooldown(), 1) * 1000L;
            Long last = clustered ? null : rewardCooldown.get(ck);
            if (last != null) {
                if (now - last < cooldownMs) continue;
                rewardCooldown.remove(ck, last);
            }
            pl.db().tx(tx -> {
                long databaseNow = Sql.now(tx);
                Sql.execIgnore(tx, "INSERT INTO reward_cooldowns(reward_id,player,last) VALUES(?,?,0)",
                        "reward_id,player", r.id(), u.toString());
                Long dbLast = Sql.one(tx,
                        tx.dialect().selectForUpdate("SELECT last FROM reward_cooldowns WHERE reward_id=? AND player=?"),
                        rs2 -> rs2.getLong(1), r.id(), u.toString());
                if (dbLast != null && databaseNow - dbLast < Math.max(r.cooldown(), 1) * 1000L) return false;
                Acct from = r.source().equals("SYSTEM") ? Acct.SYSTEM : Acct.TREASURY;
                Tx.Mark mk = tx.savepoint("reward");
                try {
                    Ledger.transfer(tx, from, Acct.player(u), r.currency(), r.amount(), "REWARD", r.name());
                    tx.release(mk);
                } catch (EcoException e) {
                    tx.rollbackTo(mk);
                    return false;
                }
                Sql.exec(tx, "UPDATE reward_cooldowns SET last=? WHERE reward_id=? AND player=?",
                        databaseNow, r.id(), u.toString());
                tx.afterCommit(() -> { Player pp = Bukkit.getPlayer(u); if (pp != null) Msg.send(pp, "reward-received", r.name(), Money.fmt(r.currency(), r.amount())); });
                return true;
            }).whenComplete((applied, error) -> {
                if (error != null) {
                    pl.getLogger().log(java.util.logging.Level.SEVERE,
                            "Failed to process reward " + r.id() + " for player " + u,
                            Db.unwrap(error));
                } else if (Boolean.TRUE.equals(applied) && !clustered) {
                    rewardCooldown.put(ck, now);
                }
            });
        }
    }

    // ---------- projects & votes ----------
    public CompletableFuture<List<Project>> projects() {
        return pl.db().read(tx -> Sql.list(tx, "SELECT * FROM treasury_projects ORDER BY CASE status WHEN 'VOTING' THEN 0 WHEN 'APPROVED' THEN 1 ELSE 2 END, id DESC LIMIT 300", TreasuryService::project));
    }

    public CompletableFuture<Void> createProject(Player p, boolean admin, String name, String desc, String cur, BigDecimal cost, String payeeName, int votingHours) {
        UUID u = p.getUniqueId();
        String playerName = p.getName();
        boolean allowPlayerProposals = pl.getConfig().getBoolean("treasury.allow-player-proposals", true);
        int maxOpenProposals = Math.max(1, pl.getConfig().getInt("treasury.max-open-proposals", 2));
        return pl.db().tx(tx -> {
            if (name.isBlank() || cost.signum() <= 0 || votingHours <= 0) throw new EcoException("invalid-amount");
            if (!admin) {
                if (!allowPlayerProposals) throw new EcoException("no-permission");
                if (Sql.count(tx, "SELECT COUNT(*) FROM treasury_projects WHERE creator=? AND status='VOTING'", u.toString()) >= maxOpenProposals) throw new EcoException("project-limit");
            }
            Players.Ref payee = admin && payeeName != null && !payeeName.isBlank() ? Players.require(tx, payeeName) : new Players.Ref(u, playerName);
            long now = Sql.now(tx);
            Sql.exec(tx, "INSERT INTO treasury_projects(name,description,currency,cost,payee_type,payee_id,creator,created,voting_ends,status) VALUES(?,?,?,?,'PLAYER',?,?,?,?,'VOTING')",
                    name, desc, cur, Money.scale(cur, cost), payee.uuid().toString(), u.toString(), now, now + votingHours * 3_600_000L);
            return null;
        });
    }

    public CompletableFuture<Void> vote(Player p, long id, boolean yes) {
        UUID u = p.getUniqueId();
        return pl.db().tx(tx -> {
            Project pr = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM treasury_projects WHERE id=?"), TreasuryService::project, id);
            if (pr == null) throw new EcoException("project-gone");
            long now = Sql.now(tx);
            if (!pr.status().equals("VOTING") || pr.votingEnds() < now) throw new EcoException("project-closed");
            Sql.execUpsert(tx, "INSERT INTO treasury_votes(project_id,voter,vote,ts) VALUES(?,?,?,?)", "project_id,voter", new String[]{"vote","ts"}, id, u.toString(), yes ? 1 : 0, now);
            Sql.exec(tx, "UPDATE treasury_projects SET yes_votes=(SELECT COUNT(*) FROM treasury_votes WHERE project_id=? AND vote=1), no_votes=(SELECT COUNT(*) FROM treasury_votes WHERE project_id=? AND vote=0) WHERE id=?", id, id, id);
            return null;
        });
    }

    public CompletableFuture<Void> decide(Player admin, long id, boolean approve) {
        String actor = admin.getName();
        return pl.db().tx(tx -> {
            Project pr = Sql.one(tx, tx.dialect().selectForUpdate("SELECT * FROM treasury_projects WHERE id=?"), TreasuryService::project, id);
            if (pr == null) throw new EcoException("project-gone");
            if (pr.status().equals("FUNDED") || pr.status().equals("REJECTED")) throw new EcoException("project-closed");
            if (approve) { Sql.exec(tx, "UPDATE treasury_projects SET status='APPROVED' WHERE id=?", id); fund(tx, pr); }
            else Sql.exec(tx, "UPDATE treasury_projects SET status='REJECTED' WHERE id=?", id);
            Audit.log(tx, actor, approve ? "project.approve" : "project.reject", pr.name(), "");
            return null;
        });
    }

    private void fund(Tx tx, Project pr) throws SQLException {
        Tx.Mark mk = tx.savepoint("fund");
        try {
            Ledger.transfer(tx, Acct.TREASURY, new Acct(pr.payeeType(), pr.payeeId()), pr.currency(), pr.cost(), "PROJECT", pr.name());
            Sql.exec(tx, "UPDATE treasury_projects SET status='FUNDED' WHERE id=?", pr.id());
            tx.release(mk);
        } catch (EcoException e) {
            tx.rollbackTo(mk);
            Alerts.raise(tx, "WARN", "project-unfunded", pr.name() + ": " + e.getMessage());
        }
    }

    /** Periodic: closes finished votes and retries funding of approved projects. */
    public void resolveProjects() {
        int minVotes = Math.max(1, pl.getConfig().getInt("treasury.min-votes", 1));
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "treasury:projects");
            if (guard == null) return null;
            try (guard) {
            long now = Sql.now(tx);
            for (Project pr : Sql.list(tx, tx.dialect().selectForUpdate("SELECT * FROM treasury_projects WHERE status IN ('VOTING','APPROVED')"), TreasuryService::project)) {
                if (pr.status().equals("APPROVED")) { fund(tx, pr); continue; }
                if (pr.votingEnds() > now) continue;
                if (pr.yes() > pr.no() && pr.yes() + pr.no() >= minVotes) { Sql.exec(tx, "UPDATE treasury_projects SET status='APPROVED' WHERE id=?", pr.id()); fund(tx, pr); }
                else Sql.exec(tx, "UPDATE treasury_projects SET status='REJECTED' WHERE id=?", pr.id());
            }
            return null;
            }
        });
    }

    // ---------- wealth tax ----------
    public void wealthTax() {
        long hours = Math.max(1L, Math.min(8760L, pl.getConfig().getLong("treasury.wealth-tax-interval-hours", 24L)));
        long intervalMillis = hours * 3_600_000L;
        pl.db().tx(tx -> {
            ClusterJobGuard guard = ClusterJobGuard.acquire(tx, pl, "treasury:wealth-tax");
            if (guard == null) return null;
            try (guard) {
            long now = Sql.now(tx);
            long periodKey = Math.floorDiv(now, intervalMillis);
            for (var c : pl.currencies().all()) {
                if (Taxes.brackets(tx, "WEALTH", c.id()).isEmpty()) continue;
                for (String[] r : Sql.list(tx, "SELECT owner_id, amount FROM balances WHERE owner_type='PLAYER' AND currency=?",
                        rs -> new String[]{rs.getString(1), rs.getString(2)}, c.id())) {
                    BigDecimal bal = new BigDecimal(r[1]);
                    UUID u = UUID.fromString(r[0]);
                    BigDecimal tax = Money.scale(c.id(), Taxes.compute(tx, "WEALTH", c.id(), bal, u));
                    if (tax.signum() <= 0 || tax.compareTo(bal) > 0) continue;

                    String operationId = "wealth-tax:" + periodKey + ":" + u + ":" + c.id();
                    String fingerprint = OperationStore.fingerprint("WEALTH_TAX", Long.toString(periodKey),
                            u.toString(), c.id());
                    if (!OperationStore.begin(tx, operationId, "WEALTH_TAX", fingerprint)) continue;

                    Ledger.add(tx, Acct.player(u), c.id(), tax.negate());
                    Ledger.add(tx, Acct.TREASURY, c.id(), tax);
                    Ledger.recordLinked(tx, "WEALTH_TAX", Acct.player(u), Acct.TREASURY, c.id(),
                            tax, BigDecimal.ZERO, tax, "wealth tax", operationId);
                    OperationStore.complete(tx, operationId, tax.toPlainString());
                }
            }
            return null;
            }
        });
    }
}
