package com.minesource.economy.api;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

/**
 * Versioned public API, registered in Bukkit's ServicesManager.
 * All database operations are asynchronous. Never block the server thread on a returned future.
 */
public interface SourceEconomyAPI {
    /** Semantic version of this API contract, independent of the plugin release version. */
    String API_VERSION = "1.1.0";
    String apiVersion();

    String defaultCurrency();
    Collection<String> currencies();
    Collection<CurrencyInfo> currencyInfo();
    String format(String currency, BigDecimal amount);

    /** Last known committed balance of an online player (0 when offline/unknown). */
    BigDecimal getCachedBalance(UUID player, String currency);
    CompletableFuture<BigDecimal> getBalance(UUID player, String currency);
    CompletableFuture<BigDecimal> getAccountBalance(AccountRef account, String currency);
    CompletableFuture<List<TransactionRecord>> getTransactions(UUID player, String currency, int limit);

    CompletableFuture<Boolean> has(UUID player, String currency, BigDecimal amount);

    /** Legacy-compatible money operations. False indicates a rejected or failed operation. */
    CompletableFuture<Boolean> deposit(UUID player, String currency, BigDecimal amount, String reason);
    default CompletableFuture<Boolean> deposit(UUID player, String currency, BigDecimal amount, String reason, String operationId) {
        return deposit(player, currency, amount, reason);
    }
    CompletableFuture<Boolean> withdraw(UUID player, String currency, BigDecimal amount, String reason);
    default CompletableFuture<Boolean> withdraw(UUID player, String currency, BigDecimal amount, String reason, String operationId) {
        return withdraw(player, currency, amount, reason);
    }
    CompletableFuture<Boolean> transfer(UUID from, UUID to, String currency, BigDecimal amount, String reason);
    default CompletableFuture<Boolean> transfer(UUID from, UUID to, String currency, BigDecimal amount, String reason, String operationId) {
        return transfer(from, to, currency, amount, reason);
    }

    /**
     * Typed, idempotent operations. Reuse the same operationId only when retrying the exact same request.
     * Reusing a key for a different request completes exceptionally with OPERATION_ID_CONFLICT.
     */
    CompletableFuture<OperationReceipt> depositDetailed(UUID player, String currency, BigDecimal amount,
                                                          String reason, String operationId);
    CompletableFuture<OperationReceipt> withdrawDetailed(UUID player, String currency, BigDecimal amount,
                                                           String reason, String operationId);
    CompletableFuture<OperationReceipt> transferDetailed(UUID from, UUID to, String currency, BigDecimal amount,
                                                           String reason, String operationId);

    /** Move funds into a namespaced escrow bucket; no funds are created or destroyed. */
    CompletableFuture<OperationReceipt> reserve(UUID player, EscrowRef escrow, String currency,
                                                 BigDecimal amount, String reason, String operationId);
    /** Return reserved funds to the specified player. */
    CompletableFuture<OperationReceipt> release(UUID player, EscrowRef escrow, String currency,
                                                 BigDecimal amount, String reason, String operationId);
    /** Pay reserved funds to a recipient. */
    CompletableFuture<OperationReceipt> settle(UUID recipient, EscrowRef escrow, String currency,
                                                BigDecimal amount, String reason, String operationId);
}
