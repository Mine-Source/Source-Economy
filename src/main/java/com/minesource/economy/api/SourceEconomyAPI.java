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
    CompletableFuture<BigDecimal> getBankAccountBalance(org.bukkit.entity.Player viewer, String accountId);
    CompletableFuture<BigDecimal> getEscrowBalance(EscrowRef escrow, String currency);
    CompletableFuture<BigDecimal> getTreasuryBalance(org.bukkit.entity.Player viewer, String currency);
    CompletableFuture<List<TransactionRecord>> getTransactions(org.bukkit.entity.Player viewer, UUID target, String currency, int limit);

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

    record MarketInfo(String id, String name, String currency, boolean enabled, boolean shop,
                      BigDecimal taxPercent, BigDecimal commissionPercent) {}
    record MarketProductInfo(long id, String market, String category, String name, String material,
                             String currency, BigDecimal buyPrice, BigDecimal sellPrice, int stock, boolean active) {}
    record MarketPurchaseReceipt(BigDecimal unitPrice, BigDecimal total, BigDecimal tax, int quantity, String currency) {}
    record AuctionInfo(long id, String seller, String sellerName, String material, String itemName, int amount,
                       String category, String currency, String type, BigDecimal currentPrice,
                       BigDecimal buyNowPrice, long endsAt, int bidCount) {}
    record AuctionBidReceipt(BigDecimal amount, boolean bought, long endsAt) {}
    record BazaarProductInfo(String id, String name, String material, String category, String currency, boolean active) {}
    record OrderLevel(BigDecimal price, int quantity) {}
    record BazaarBookInfo(List<OrderLevel> asks, List<OrderLevel> bids, BigDecimal lastPrice) {}
    record BazaarOrderReceipt(long orderId, int filled, int remaining, BigDecimal money) {}
    record CompanyInfo(String id, String name, String ticker, String industry, String currency,
                       boolean listed, int totalShares, BigDecimal sharePrice) {}
    record CompanyProductInfo(long id, String company, String kind, String name, BigDecimal price,
                              int stock, boolean active) {}
    record CompanyPurchaseReceipt(BigDecimal total, String currency, String productName) {}
    record BankAccountInfo(String id, String name, String type, String owner, String currency,
                           boolean interestEnabled, BigDecimal balance, String memberRole) {}
    record TreasuryBudgetInfo(long id, String name, String currency, BigDecimal allocated, BigDecimal spent) {}
    record PendingDelivery(long id, int amount, String source, long createdAt) {}

    /** Read-only discovery and trading access. Disabled modules fail with MODULE_DISABLED. */
    CompletableFuture<List<MarketInfo>> listMarkets();
    CompletableFuture<List<MarketProductInfo>> listMarketProducts(String marketId, String category);
    CompletableFuture<MarketPurchaseReceipt> buyMarketProduct(org.bukkit.entity.Player buyer, long productId,
                                                               int quantity, String operationId);
    CompletableFuture<List<AuctionInfo>> listAuctions(String category, String type, String sort, int limit);
    CompletableFuture<AuctionBidReceipt> bidAuction(org.bukkit.entity.Player bidder, long auctionId,
                                                     BigDecimal amount, String operationId);
    CompletableFuture<AuctionBidReceipt> buyAuctionNow(org.bukkit.entity.Player buyer, long auctionId, String operationId);
    CompletableFuture<Void> cancelAuction(org.bukkit.entity.Player actor, long auctionId, String operationId);
    CompletableFuture<List<BazaarProductInfo>> listBazaarProducts();
    CompletableFuture<BazaarBookInfo> bazaarBook(String productId);
    CompletableFuture<BazaarOrderReceipt> placeBazaarOrder(org.bukkit.entity.Player owner, String productId,
                                                            String side, BigDecimal price, int quantity, String operationId);
    CompletableFuture<Void> cancelBazaarOrder(org.bukkit.entity.Player owner, long orderId, String operationId);
    CompletableFuture<List<CompanyInfo>> listCompanies();
    CompletableFuture<List<CompanyProductInfo>> listCompanyProducts(String companyId);
    CompletableFuture<CompanyPurchaseReceipt> buyCompanyProduct(org.bukkit.entity.Player buyer, long productId,
                                                                  int quantity, String operationId);
    CompletableFuture<List<BankAccountInfo>> listBankAccounts(org.bukkit.entity.Player owner);
    CompletableFuture<String> createBankAccount(org.bukkit.entity.Player owner, String name, String type,
                                                 String currency, String operationId);
    CompletableFuture<Void> depositBankAccount(org.bukkit.entity.Player actor, String accountId, BigDecimal amount, String operationId);
    CompletableFuture<Void> withdrawBankAccount(org.bukkit.entity.Player actor, String accountId, BigDecimal amount, String operationId);
    CompletableFuture<String> transferBankAccount(org.bukkit.entity.Player actor, String accountId, String target,
                                                   BigDecimal amount, String operationId);
    CompletableFuture<java.util.Map<String, BigDecimal>> treasuryBalances(org.bukkit.entity.Player viewer);
    CompletableFuture<List<TreasuryBudgetInfo>> treasuryBudgets(org.bukkit.entity.Player viewer);
    CompletableFuture<Void> depositTreasury(org.bukkit.entity.Player depositor, String currency,
                                             BigDecimal amount, String operationId);
    CompletableFuture<BigDecimal> quoteTax(String kind, org.bukkit.entity.Player subject, String currency, BigDecimal gross);
    CompletableFuture<List<PendingDelivery>> pendingDeliveries(org.bukkit.entity.Player viewer, int limit);
    void claimDeliveries(org.bukkit.entity.Player player);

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
