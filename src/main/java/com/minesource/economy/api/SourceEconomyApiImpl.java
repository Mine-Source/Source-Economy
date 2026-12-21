package com.minesource.economy.api;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Money;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class SourceEconomyApiImpl implements SourceEconomyAPI {
    private final SourceEconomyPlugin pl;

    public SourceEconomyApiImpl(SourceEconomyPlugin pl) { this.pl = pl; }

    private String cur(String currency) {
        var resolved = pl.currencies().get(currency);
        if (resolved == null) throw new IllegalArgumentException("Unknown currency: " + currency);
        return resolved.id();
    }

    private static <T> CompletableFuture<T> invalid(String message) {
        return CompletableFuture.failedFuture(new IllegalArgumentException(message));
    }

    @Override public String defaultCurrency() { return pl.currencies().defId(); }

    @Override public Collection<String> currencies() {
        Collection<String> l = new ArrayList<>();
        pl.currencies().all().forEach(c -> l.add(c.id()));
        return java.util.Collections.unmodifiableCollection(l);
    }

    @Override public String format(String currency, BigDecimal amount) {
        return Money.plain(cur(currency), amount);
    }

    @Override public BigDecimal getCachedBalance(UUID player, String currency) {
        if (player == null) throw new IllegalArgumentException("Player UUID cannot be null");
        return Ledger.cached(player, cur(currency));
    }

    @Override public CompletableFuture<BigDecimal> getBalance(UUID player, String currency) {
        if (player == null) return invalid("Player UUID cannot be null");
        final String resolved;
        try { resolved = cur(currency); } catch (RuntimeException e) { return CompletableFuture.failedFuture(e); }
        return pl.db().tx(tx -> Ledger.bal(tx, Acct.player(player), resolved));
    }

    @Override public CompletableFuture<Boolean> has(UUID player, String currency, BigDecimal amount) {
        if (amount == null || amount.signum() < 0) return CompletableFuture.completedFuture(false);
        return getBalance(player, currency).thenApply(balance -> balance.compareTo(amount) >= 0);
    }

    @Override public CompletableFuture<Boolean> deposit(UUID player, String currency, BigDecimal amount, String reason) {
        return deposit(player, currency, amount, reason, UUID.randomUUID().toString());
    }

    @Override public CompletableFuture<Boolean> deposit(UUID player, String currency, BigDecimal amount,
                                                         String reason, String operationId) {
        if (player == null || amount == null || amount.signum() <= 0 || operationId == null
                || operationId.isBlank() || operationId.length() > 80) return CompletableFuture.completedFuture(false);
        final String resolved;
        try { resolved = cur(currency); } catch (RuntimeException e) { return CompletableFuture.completedFuture(false); }
        return pl.db().tx(tx -> {
            Ledger.transferOnce(tx, Acct.SYSTEM, Acct.player(player), resolved, amount,
                    "API_DEPOSIT", reason, operationId);
            return true;
        }).exceptionally(t -> false);
    }

    @Override public CompletableFuture<Boolean> withdraw(UUID player, String currency, BigDecimal amount, String reason) {
        return withdraw(player, currency, amount, reason, UUID.randomUUID().toString());
    }

    @Override public CompletableFuture<Boolean> withdraw(UUID player, String currency, BigDecimal amount,
                                                          String reason, String operationId) {
        if (player == null || amount == null || amount.signum() <= 0 || operationId == null
                || operationId.isBlank() || operationId.length() > 80) return CompletableFuture.completedFuture(false);
        final String resolved;
        try { resolved = cur(currency); } catch (RuntimeException e) { return CompletableFuture.completedFuture(false); }
        return pl.db().tx(tx -> {
            Ledger.transferOnce(tx, Acct.player(player), Acct.SYSTEM, resolved, amount,
                    "API_WITHDRAW", reason, operationId);
            return true;
        }).exceptionally(t -> false);
    }

    @Override public CompletableFuture<Boolean> transfer(UUID from, UUID to, String currency, BigDecimal amount, String reason) {
        return transfer(from, to, currency, amount, reason, UUID.randomUUID().toString());
    }

    @Override public CompletableFuture<Boolean> transfer(UUID from, UUID to, String currency, BigDecimal amount,
                                                          String reason, String operationId) {
        if (from == null || to == null || from.equals(to) || amount == null || amount.signum() <= 0
                || operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.completedFuture(false);
        }
        final String resolved;
        try { resolved = cur(currency); } catch (RuntimeException e) { return CompletableFuture.completedFuture(false); }
        return pl.db().tx(tx -> {
            Ledger.transferOnce(tx, Acct.player(from), Acct.player(to), resolved, amount,
                    "API_TRANSFER", reason, operationId);
            return true;
        }).exceptionally(t -> false);
    }
}
