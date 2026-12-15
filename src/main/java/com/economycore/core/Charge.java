package com.economycore.core;

import java.math.BigDecimal;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.bukkit.entity.Player;

/** Confirmed charge for synchronous gameplay events: never lets an action proceed before the debit commits. */
public final class Charge {
    private Charge() {}

    private static final Map<String, BigDecimal> PENDING = new ConcurrentHashMap<>();

    private static String key(UUID u, String cur) { return Acct.player(u).key(cur); }

    public static BigDecimal available(UUID u, String cur) {
        String key = key(u, cur);
        return Ledger.cached(u, cur).subtract(PENDING.getOrDefault(key, BigDecimal.ZERO));
    }

    private static boolean awaitOutcome(CompletableFuture<?> future) {
        boolean interrupted = false;
        try {
            while (true) {
                try {
                    future.get();
                    return true;
                } catch (InterruptedException e) {
                    interrupted = true;
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.CancellationException e) {
                    return false;
                }
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * Returns true only after SQLite confirms the debit. A queued transaction is abandoned on timeout;
     * if it has already started, the event waits for its real outcome rather than granting a free action.
     */
    public static boolean take(Player p, String cur, BigDecimal amount, Acct dest, String type, String note) {
        EconomyCore pl = EconomyCore.get();
        UUID u = p.getUniqueId();
        BigDecimal a = Money.scale(cur, amount);
        if (a.signum() <= 0) return true;

        String key = key(u, cur);
        AtomicBoolean reserved = new AtomicBoolean(false);
        PENDING.compute(key, (k, current) -> {
            BigDecimal pending = current == null ? BigDecimal.ZERO : current;
            if (Ledger.cached(u, cur).subtract(pending).compareTo(a) < 0) return current;
            reserved.set(true);
            return pending.add(a);
        });
        if (!reserved.get()) return false;

        AtomicInteger state = new AtomicInteger(0); // 0 queued, 1 running, 2 cancelled before start
        try {
            var future = pl.db().tx(tx -> {
                if (!state.compareAndSet(0, 1)) throw new EcoException("charge-cancelled");
                Ledger.transfer(tx, Acct.player(u), dest, cur, a, type, note);
                return null;
            });
            try {
                future.get(1500, TimeUnit.MILLISECONDS);
                return true;
            } catch (TimeoutException timeout) {
                if (state.compareAndSet(0, 2)) return false;
                // The writer already started this transaction. Wait for its commit/rollback so the
                // inventory event cannot succeed without payment or be charged after being cancelled.
                return awaitOutcome(future);
            } catch (InterruptedException interrupted) {
                if (state.compareAndSet(0, 2)) {
                    Thread.currentThread().interrupt();
                    return false;
                }
                return awaitOutcome(future);
            } catch (Exception failure) {
                return false;
            }
        } finally {
            PENDING.compute(key, (k, current) -> {
                BigDecimal remaining = (current == null ? BigDecimal.ZERO : current).subtract(a);
                return remaining.signum() <= 0 ? null : remaining;
            });
        }
    }
}
