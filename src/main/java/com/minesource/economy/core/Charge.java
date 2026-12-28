package com.minesource.economy.core;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

/**
 * Synchronous-event charge gate. It reserves funds in memory, then uses a cancellable
 * database transaction. Before commit, timeouts cancel the charge. If commit has already
 * started and cannot be confirmed in time, the action is allowed and the reservation remains
 * until SQLite resolves, preventing a later debit for a denied action.
 */
public final class Charge {
    private Charge() {}

    private static final Map<String, BigDecimal> PENDING = new ConcurrentHashMap<>();
    private static final long MAIN_THREAD_BUDGET_MS = 100L;
    private static final long COMMIT_SETTLE_BUDGET_MS = 750L;

    private static String key(UUID u, String cur) { return Acct.player(u).key(cur); }

    private static void releasePending(String pendingKey, BigDecimal amount) {
        PENDING.compute(pendingKey, (k, current) -> {
            BigDecimal remaining = (current == null ? BigDecimal.ZERO : current).subtract(amount);
            return remaining.signum() <= 0 ? null : remaining;
        });
    }

    public static BigDecimal available(UUID u, String cur) {
        String key = key(u, cur);
        return Ledger.cached(u, cur).subtract(PENDING.getOrDefault(key, BigDecimal.ZERO));
    }

    public static boolean take(Player p, String cur, BigDecimal amount, Acct dest, String type, String note) {
        SourceEconomyPlugin pl = SourceEconomyPlugin.get();
        if (pl == null || p == null || !pl.isEnabled()) return false;

        UUID u = p.getUniqueId();
        BigDecimal a = Money.scale(cur, amount);
        if (a.signum() <= 0) return true;

        String pendingKey = key(u, cur);
        final boolean[] reserved = {false};
        PENDING.compute(pendingKey, (k, current) -> {
            BigDecimal pending = current == null ? BigDecimal.ZERO : current;
            if (Ledger.cached(u, cur).subtract(pending).compareTo(a) < 0) return current;
            reserved[0] = true;
            return pending.add(a);
        });
        if (!reserved[0]) return false;

        boolean releaseImmediately = true;
        try {
            Db.CancellableTransaction<Void> operation = pl.db().txCancellable(tx -> {
                Ledger.transferOnce(tx, Acct.player(u), dest, cur, a, type, note, UUID.randomUUID().toString());
                return null;
            });

            long budget = Bukkit.isPrimaryThread() ? MAIN_THREAD_BUDGET_MS : 2000L;
            try {
                operation.future().get(budget, TimeUnit.MILLISECONDS);
                return true;
            } catch (TimeoutException timeout) {
                if (operation.cancelBeforeCommit()) return false;
                try {
                    operation.future().get(COMMIT_SETTLE_BUDGET_MS, TimeUnit.MILLISECONDS);
                    return true;
                } catch (TimeoutException unresolved) {
                    releaseImmediately = false;
                    operation.future().whenComplete((result, error) -> {
                        releasePending(pendingKey, a);
                        if (error != null) {
                            pl.getLogger().log(java.util.logging.Level.SEVERE,
                                    "Anvil action was allowed while its fee commit was unresolved; the transaction later failed.",
                                    Db.unwrap(error));
                            Tasks.sync(() -> {
                                if (p.isOnline()) Msg.send(p, "sink-charge-unconfirmed");
                            });
                        }
                    });
                    pl.getLogger().severe("Charge commit crossed its boundary but did not settle in time. "
                            + "The action is allowed to prevent a later debit after a denied action; the reservation remains until SQLite resolves.");
                    return true;
                } catch (InterruptedException unresolvedInterrupt) {
                    releaseImmediately = false;
                    operation.future().whenComplete((result, error) -> {
                        releasePending(pendingKey, a);
                        if (error != null) {
                            pl.getLogger().log(java.util.logging.Level.SEVERE,
                                    "Anvil fee commit failed after interruption; the action was already allowed.",
                                    Db.unwrap(error));
                            Tasks.sync(() -> {
                                if (p.isOnline()) Msg.send(p, "sink-charge-unconfirmed");
                            });
                        }
                    });
                    pl.getLogger().severe("Anvil fee commit remained unresolved after interruption; action allowed and reservation retained.");
                    Thread.currentThread().interrupt();
                    return true;
                } catch (java.util.concurrent.ExecutionException failed) {
                    return false;
                }
            } catch (InterruptedException interrupted) {
                if (operation.cancelBeforeCommit()) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                try {
                    operation.future().get(COMMIT_SETTLE_BUDGET_MS, TimeUnit.MILLISECONDS);
                    return true;
                } catch (TimeoutException unresolved) {
                    releaseImmediately = false;
                    operation.future().whenComplete((result, error) -> {
                        releasePending(pendingKey, a);
                        if (error != null) {
                            pl.getLogger().log(java.util.logging.Level.SEVERE,
                                    "Interrupted anvil action was allowed while its fee commit was unresolved; the transaction later failed.",
                                    Db.unwrap(error));
                            Tasks.sync(() -> {
                                if (p.isOnline()) Msg.send(p, "sink-charge-unconfirmed");
                            });
                        }
                    });
                    pl.getLogger().severe("Interrupted Charge commit did not settle in time. "
                            + "The action is allowed to prevent a later debit after a denied action; reservation retained until outcome.");
                    return true;
                } catch (InterruptedException unresolvedInterrupt) {
                    releaseImmediately = false;
                    operation.future().whenComplete((result, error) -> {
                        releasePending(pendingKey, a);
                        if (error != null) {
                            pl.getLogger().log(java.util.logging.Level.SEVERE,
                                    "Interrupted anvil action was allowed while its fee commit was unresolved; the transaction later failed.",
                                    Db.unwrap(error));
                            Tasks.sync(() -> {
                                if (p.isOnline()) Msg.send(p, "sink-charge-unconfirmed");
                            });
                        }
                    });
                    pl.getLogger().severe("Anvil fee commit remained unresolved after repeated interruption; action allowed and reservation retained.");
                    return true;
                } catch (Exception failure) {
                    return false;
                } finally {
                    Thread.currentThread().interrupt();
                }
            } catch (Exception failure) {
                return false;
            }
        } finally {
            if (releaseImmediately) releasePending(pendingKey, a);
        }
    }
}
