package com.minesource.economy.api;

import com.minesource.economy.core.Acct;
import com.minesource.economy.core.Currency;
import com.minesource.economy.core.EcoException;
import com.minesource.economy.core.Ledger;
import com.minesource.economy.core.Money;
import com.minesource.economy.core.SourceEconomyPlugin;
import com.minesource.economy.core.Sql;
import java.math.BigDecimal;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;

public final class SourceEconomyApiImpl implements SourceEconomyAPI {
    private final SourceEconomyPlugin pl;

    public SourceEconomyApiImpl(SourceEconomyPlugin pl) { this.pl = pl; }

    private String cur(String currency) {
        var resolved = pl.currencies().get(currency);
        if (resolved == null) throw new ApiException(ApiErrorCode.UNKNOWN_CURRENCY, "Unknown currency: " + currency);
        return resolved.id();
    }

    private static <T> CompletableFuture<T> failed(Throwable failure) {
        return CompletableFuture.failedFuture(ApiException.from(failure));
    }

    private static <T> CompletableFuture<T> typed(CompletableFuture<T> future) {
        return future.exceptionallyCompose(error -> failed(error));
    }

    private static String operationId(String id) { return operationId(id, 128); }

    private static String operationId(String id, int maxLength) {
        if (id == null || id.isBlank() || id.length() > maxLength) {
            throw new ApiException(ApiErrorCode.INVALID_ARGUMENT, "operationId must contain 1.." + maxLength + " characters");
        }
        return id;
    }

    private static BigDecimal amount(String currency, BigDecimal value) {
        if (value == null || value.signum() <= 0) {
            throw new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Amount must be positive");
        }
        BigDecimal scaled = Money.scale(currency, value);
        if (scaled.signum() <= 0) throw new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Amount rounds to zero at this currency precision");
        return scaled;
    }

    private static String reason(String reason) {
        if (reason == null || reason.isBlank()) return "External API operation";
        String value = reason.trim();
        if (value.length() > 256) throw new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Reason must be at most 256 characters");
        return value;
    }

    @Override public String apiVersion() { return API_VERSION; }
    @Override public String defaultCurrency() { return pl.currencies().defId(); }

    @Override public Collection<String> currencies() {
        Collection<String> ids = new ArrayList<>();
        pl.currencies().all().forEach(currency -> ids.add(currency.id()));
        return java.util.Collections.unmodifiableCollection(ids);
    }

    @Override public Collection<CurrencyInfo> currencyInfo() {
        List<CurrencyInfo> info = new ArrayList<>();
        for (Currency c : pl.currencies().all()) {
            info.add(new CurrencyInfo(c.id(), c.name(), c.symbol(), c.decimals(),
                    c.startBalance(), c.transferable(), c.isDefault()));
        }
        return List.copyOf(info);
    }

    @Override public String format(String currency, BigDecimal value) {
        if (value == null) throw new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Amount cannot be null");
        return Money.plain(cur(currency), value);
    }

    @Override public BigDecimal getCachedBalance(UUID player, String currency) {
        if (player == null) throw new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Player UUID cannot be null");
        return Ledger.cached(player, cur(currency));
    }

    @Override public CompletableFuture<BigDecimal> getBalance(UUID player, String currency) {
        if (player == null) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Player UUID cannot be null"));
        final String resolved;
        try { resolved = cur(currency); } catch (RuntimeException e) { return failed(e); }
        return typed(pl.db().read(tx -> Ledger.bal(tx, Acct.player(player), resolved)));
    }

    @Override public CompletableFuture<BigDecimal> getAccountBalance(AccountRef account, String currency) {
        if (account == null) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Account reference is required"));
        final String resolved;
        try { resolved = cur(currency); } catch (RuntimeException e) { return failed(e); }
        return typed(pl.db().read(tx -> {
            Acct target = new Acct(account.type(), account.id());
            switch (account.type()) {
                case "BANK" -> throw new ApiException(ApiErrorCode.PERMISSION_DENIED,
                        "Use getBankAccountBalance(viewer, accountId) to enforce bank membership");
                case "COMPANY" -> {
                    if (Sql.count(tx, "SELECT COUNT(*) FROM companies WHERE id=?", account.id()) == 0)
                        throw new ApiException(ApiErrorCode.ACCOUNT_NOT_FOUND, "Company account does not exist");
                }
                case "TREASURY" -> throw new ApiException(ApiErrorCode.PERMISSION_DENIED,
                        "Use getTreasuryBalance(viewer, currency) to enforce treasury permissions");
                case "PLAYER" -> { }
                case "ESCROW" -> throw new ApiException(ApiErrorCode.INVALID_ARGUMENT,
                        "Use getEscrowBalance with a namespaced EscrowRef");
                default -> throw new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Unsupported account type");
            }
            return Ledger.bal(tx, target, resolved);
        }));
    }

    @Override public CompletableFuture<BigDecimal> getBankAccountBalance(org.bukkit.entity.Player viewer, String accountId) {
        if (viewer == null || !viewer.isOnline() || accountId == null || accountId.isBlank())
            return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "An online viewer and bank account id are required"));
        final com.minesource.economy.bank.BankService service;
        try { service = bankService(); } catch (RuntimeException e) { return failed(e); }
        return typed(service.get(accountId, viewer.getUniqueId(), false)
                .thenApply(com.minesource.economy.bank.BankService.Account::balance));
    }

    @Override public CompletableFuture<BigDecimal> getEscrowBalance(EscrowRef escrow, String currency) {
        if (escrow == null) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Escrow reference is required"));
        final String resolved;
        try { resolved = cur(currency); } catch (RuntimeException e) { return failed(e); }
        return typed(pl.db().read(tx -> Ledger.bal(tx, Acct.escrow(escrow.accountId()), resolved)));
    }

    @Override public CompletableFuture<BigDecimal> getTreasuryBalance(org.bukkit.entity.Player viewer, String currency) {
        if (viewer == null || !viewer.isOnline() || !viewer.hasPermission("sourceeconomy.treasury.admin"))
            return failed(new ApiException(ApiErrorCode.PERMISSION_DENIED, "Treasury balance access requires sourceeconomy.treasury.admin"));
        final String resolved;
        try { treasuryService(); resolved = cur(currency); } catch (RuntimeException e) { return failed(e); }
        return typed(pl.db().read(tx -> Ledger.bal(tx, Acct.TREASURY, resolved)));
    }

    @Override public CompletableFuture<List<TransactionRecord>> getTransactions(org.bukkit.entity.Player viewer, UUID player, String currency, int limit) {
        if (viewer == null || !viewer.isOnline() || player == null || limit < 1 || limit > 500) {
            return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Online viewer, target UUID and a limit between 1 and 500 are required"));
        }
        if (!viewer.getUniqueId().equals(player) && !viewer.hasPermission("sourceeconomy.analytics.admin"))
            return failed(new ApiException(ApiErrorCode.PERMISSION_DENIED, "Viewing another player's transaction history requires sourceeconomy.analytics.admin"));
        final String resolved;
        try { resolved = cur(currency); } catch (RuntimeException e) { return failed(e); }
        return typed(pl.db().read(tx -> Sql.list(tx,
                "SELECT ts,type,from_type,from_id,to_type,to_id,currency,amount,fee,tax,note,operation_id "
                        + "FROM transactions WHERE currency=? AND ((from_type='PLAYER' AND from_id=?) "
                        + "OR (to_type='PLAYER' AND to_id=?)) ORDER BY ts DESC,id DESC LIMIT ?",
                rs -> new TransactionRecord(rs.getLong("ts"), rs.getString("type"),
                        rs.getString("from_type"), rs.getString("from_id"),
                        rs.getString("to_type"), rs.getString("to_id"), rs.getString("currency"),
                        new BigDecimal(rs.getString("amount")), new BigDecimal(rs.getString("fee")),
                        new BigDecimal(rs.getString("tax")), rs.getString("note"),
                        rs.getString("operation_id")), resolved, player.toString(), player.toString(), limit)));
    }

    @Override public CompletableFuture<Boolean> has(UUID player, String currency, BigDecimal value) {
        if (value == null || value.signum() < 0) return CompletableFuture.completedFuture(false);
        return getBalance(player, currency).thenApply(balance -> balance.compareTo(value) >= 0);
    }

    @Override public CompletableFuture<Boolean> deposit(UUID player, String currency, BigDecimal value, String reason) {
        return deposit(player, currency, value, reason, UUID.randomUUID().toString());
    }

    @Override public CompletableFuture<Boolean> deposit(UUID player, String currency, BigDecimal value,
                                                         String reason, String operationId) {
        if (player == null || value == null || value.signum() <= 0 || operationId == null
                || operationId.isBlank() || operationId.length() > 80) return CompletableFuture.completedFuture(false);
        final String resolved;
        try { resolved = cur(currency); } catch (RuntimeException e) { return CompletableFuture.completedFuture(false); }
        return pl.db().tx(tx -> {
            Ledger.transferOnce(tx, Acct.SYSTEM, Acct.player(player), resolved, value,
                    "API_DEPOSIT", reason, operationId);
            return true;
        }).exceptionally(t -> false);
    }

    @Override public CompletableFuture<Boolean> withdraw(UUID player, String currency, BigDecimal value, String reason) {
        return withdraw(player, currency, value, reason, UUID.randomUUID().toString());
    }

    @Override public CompletableFuture<Boolean> withdraw(UUID player, String currency, BigDecimal value,
                                                          String reason, String operationId) {
        if (player == null || value == null || value.signum() <= 0 || operationId == null
                || operationId.isBlank() || operationId.length() > 80) return CompletableFuture.completedFuture(false);
        final String resolved;
        try { resolved = cur(currency); } catch (RuntimeException e) { return CompletableFuture.completedFuture(false); }
        return pl.db().tx(tx -> {
            Ledger.transferOnce(tx, Acct.player(player), Acct.SYSTEM, resolved, value,
                    "API_WITHDRAW", reason, operationId);
            return true;
        }).exceptionally(t -> false);
    }

    @Override public CompletableFuture<Boolean> transfer(UUID from, UUID to, String currency, BigDecimal value, String reason) {
        return transfer(from, to, currency, value, reason, UUID.randomUUID().toString());
    }

    @Override public CompletableFuture<Boolean> transfer(UUID from, UUID to, String currency, BigDecimal value,
                                                          String reason, String operationId) {
        if (from == null || to == null || from.equals(to) || value == null || value.signum() <= 0
                || operationId == null || operationId.isBlank() || operationId.length() > 80) {
            return CompletableFuture.completedFuture(false);
        }
        final String resolved;
        try {
            resolved = cur(currency);
            if (!pl.currencies().get(resolved).transferable()) return CompletableFuture.completedFuture(false);
        } catch (RuntimeException e) { return CompletableFuture.completedFuture(false); }
        return pl.db().tx(tx -> {
            Ledger.transferOnce(tx, Acct.player(from), Acct.player(to), resolved, value,
                    "API_TRANSFER", reason, operationId);
            return true;
        }).exceptionally(t -> false);
    }

    @Override public CompletableFuture<OperationReceipt> depositDetailed(UUID player, String currency,
            BigDecimal value, String reason, String operationId) {
        if (player == null) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Player UUID cannot be null"));
        final String resolved;
        final BigDecimal scaled;
        try { resolved = cur(currency); scaled = amount(resolved, value); operationId = operationId(operationId); reason = reason(reason); }
        catch (RuntimeException e) { return failed(e); }
        final String key = operationId, note = reason;
        return typed(pl.db().txCritical(tx -> {
            boolean applied = Ledger.transferOnce(tx, Acct.SYSTEM, Acct.player(player), resolved, scaled,
                    "API_DEPOSIT", note, key);
            return new OperationReceipt(key, applied, resolved, scaled, null, AccountRef.player(player));
        }));
    }

    @Override public CompletableFuture<OperationReceipt> withdrawDetailed(UUID player, String currency,
            BigDecimal value, String reason, String operationId) {
        if (player == null) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Player UUID cannot be null"));
        final String resolved;
        final BigDecimal scaled;
        try { resolved = cur(currency); scaled = amount(resolved, value); operationId = operationId(operationId); reason = reason(reason); }
        catch (RuntimeException e) { return failed(e); }
        final String key = operationId, note = reason;
        return typed(pl.db().txCritical(tx -> {
            boolean applied = Ledger.transferOnce(tx, Acct.player(player), Acct.SYSTEM, resolved, scaled,
                    "API_WITHDRAW", note, key);
            return new OperationReceipt(key, applied, resolved, scaled, AccountRef.player(player), null);
        }));
    }

    @Override public CompletableFuture<OperationReceipt> transferDetailed(UUID from, UUID to, String currency,
            BigDecimal value, String reason, String operationId) {
        if (from == null || to == null || from.equals(to)) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Distinct player UUIDs are required"));
        final String resolved;
        final BigDecimal scaled;
        try {
            resolved = cur(currency);
            if (!pl.currencies().get(resolved).transferable()) throw new ApiException(ApiErrorCode.INVALID_ARGUMENT, "This currency is not transferable");
            scaled = amount(resolved, value); operationId = operationId(operationId); reason = reason(reason);
        } catch (RuntimeException e) { return failed(e); }
        final String key = operationId, note = reason;
        return typed(pl.db().txCritical(tx -> {
            boolean applied = Ledger.transferOnce(tx, Acct.player(from), Acct.player(to), resolved, scaled,
                    "API_TRANSFER", note, key);
            return new OperationReceipt(key, applied, resolved, scaled, AccountRef.player(from), AccountRef.player(to));
        }));
    }

    @Override public CompletableFuture<OperationReceipt> reserve(UUID player, EscrowRef escrow, String currency,
            BigDecimal value, String reason, String operationId) {
        if (player == null || escrow == null) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Player and escrow are required"));
        return escrowMove(Acct.player(player), AccountRef.player(player), Acct.escrow(escrow.accountId()),
                AccountRef.escrow(escrow.accountId()), currency, value, reason, operationId, "API_ESCROW_RESERVE");
    }

    @Override public CompletableFuture<OperationReceipt> release(UUID player, EscrowRef escrow, String currency,
            BigDecimal value, String reason, String operationId) {
        if (player == null || escrow == null) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Player and escrow are required"));
        return escrowMove(Acct.escrow(escrow.accountId()), AccountRef.escrow(escrow.accountId()), Acct.player(player),
                AccountRef.player(player), currency, value, reason, operationId, "API_ESCROW_RELEASE");
    }

    @Override public CompletableFuture<OperationReceipt> settle(UUID recipient, EscrowRef escrow, String currency,
            BigDecimal value, String reason, String operationId) {
        if (recipient == null || escrow == null) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Recipient and escrow are required"));
        return escrowMove(Acct.escrow(escrow.accountId()), AccountRef.escrow(escrow.accountId()), Acct.player(recipient),
                AccountRef.player(recipient), currency, value, reason, operationId, "API_ESCROW_SETTLE");
    }

    private CompletableFuture<OperationReceipt> escrowMove(Acct from, AccountRef fromRef, Acct to, AccountRef toRef,
            String currency, BigDecimal value, String reason, String operationId, String type) {
        final String resolved;
        final BigDecimal scaled;
        try { resolved = cur(currency); scaled = amount(resolved, value); operationId = operationId(operationId); reason = reason(reason); }
        catch (RuntimeException e) { return failed(e); }
        final String key = operationId, note = reason;
        return typed(pl.db().txCritical(tx -> {
            boolean applied = Ledger.transferOnce(tx, from, to, resolved, scaled, type, note, key);
            return new OperationReceipt(key, applied, resolved, scaled, fromRef, toRef);
        }));
    }
    private com.minesource.economy.market.MarketService marketService() {
        if (pl.module("markets") instanceof com.minesource.economy.market.MarketModule module && module.service() != null)
            return module.service();
        if (pl.module("shop") instanceof com.minesource.economy.market.ShopModule module && module.service() != null)
            return module.service();
        throw new ApiException(ApiErrorCode.MODULE_DISABLED, "Markets and shop modules are disabled");
    }

    private com.minesource.economy.ah.AuctionService auctionService() {
        if (pl.module("auction") instanceof com.minesource.economy.ah.AuctionModule module && module.service() != null)
            return module.service();
        throw new ApiException(ApiErrorCode.MODULE_DISABLED, "Auction module is disabled");
    }

    private com.minesource.economy.bazaar.BazaarService bazaarService() {
        if (pl.module("bazaar") instanceof com.minesource.economy.bazaar.BazaarModule module && module.service() != null)
            return module.service();
        throw new ApiException(ApiErrorCode.MODULE_DISABLED, "Bazaar module is disabled");
    }

    private com.minesource.economy.company.CompanyService companyService() {
        if (pl.module("company") instanceof com.minesource.economy.company.CompanyModule module && module.service() != null)
            return module.service();
        throw new ApiException(ApiErrorCode.MODULE_DISABLED, "Company module is disabled");
    }

    private com.minesource.economy.bank.BankService bankService() {
        if (pl.module("bank") instanceof com.minesource.economy.bank.BankModule module && module.service() != null)
            return module.service();
        throw new ApiException(ApiErrorCode.MODULE_DISABLED, "Bank module is disabled");
    }

    private com.minesource.economy.treasury.TreasuryService treasuryService() {
        if (pl.module("treasury") instanceof com.minesource.economy.treasury.TreasuryModule module && module.service() != null)
            return module.service();
        throw new ApiException(ApiErrorCode.MODULE_DISABLED, "Treasury module is disabled");
    }

    @Override public CompletableFuture<List<MarketInfo>> listMarkets() {
        final com.minesource.economy.market.MarketService service;
        try { service = marketService(); } catch (RuntimeException e) { return failed(e); }
        return typed(service.markets().thenApply(rows -> rows.stream().map(m ->
                new MarketInfo(m.id(), m.name(), m.currency(), m.enabled(), m.isShop(), m.taxPct(), m.commissionPct())).toList()));
    }

    @Override public CompletableFuture<List<MarketProductInfo>> listMarketProducts(String marketId, String category) {
        if (marketId == null || marketId.isBlank()) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Market id is required"));
        final com.minesource.economy.market.MarketService service;
        try { service = marketService(); } catch (RuntimeException e) { return failed(e); }
        return typed(service.products(marketId.trim(), category == null || category.isBlank() ? null : category.trim(), false)
                .thenApply(rows -> rows.stream().map(p -> {
                    var market = new MarketProductInfo(p.id(), p.market(), p.category(), p.name(), p.material(),
                            null, p.buy(), p.sell(), p.stock(), p.active());
                    return market;
                }).toList()).thenCompose(rows -> {
                    // Product currency is owned by its market; resolve it from the same service snapshot.
                    return service.market(marketId.trim()).thenApply(m -> {
                        if (m == null) throw new ApiException(ApiErrorCode.ACCOUNT_NOT_FOUND, "Market does not exist");
                        return rows.stream().map(p -> new MarketProductInfo(p.id(), p.market(), p.category(), p.name(),
                                p.material(), m.currency(), p.buyPrice(), p.sellPrice(), p.stock(), p.active())).toList();
                    });
                }));
    }

    @Override public CompletableFuture<MarketPurchaseReceipt> buyMarketProduct(org.bukkit.entity.Player buyer,
            long productId, int quantity, String operationId) {
        if (buyer == null || !buyer.isOnline() || productId <= 0 || quantity <= 0) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Buyer, product and positive quantity are required"));
        final com.minesource.economy.market.MarketService service; final String key;
        try { service = marketService(); key = operationId(operationId, 96); }
        catch (RuntimeException e) { return failed(e); }
        return typed(service.buy(buyer, productId, quantity, key).thenApply(r ->
                new MarketPurchaseReceipt(r.unit(), r.total(), r.tax(), r.qty(), r.currency())));
    }

    @Override public CompletableFuture<List<AuctionInfo>> listAuctions(String category, String type, String sort, int limit) {
        if (limit < 1 || limit > 500) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Limit must be between 1 and 500"));
        if (category != null && !java.util.Arrays.asList(com.minesource.economy.ah.AuctionService.CATEGORIES).contains(category))
            return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Unknown auction category"));
        if (type != null && !java.util.Set.of("BIN", "AUCTION").contains(type.toUpperCase(java.util.Locale.ROOT)))
            return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Auction type must be BIN or AUCTION"));
        String safeSort = sort == null ? "ending" : sort.toLowerCase(java.util.Locale.ROOT);
        if (!java.util.Arrays.asList(com.minesource.economy.ah.AuctionService.SORTS).contains(safeSort))
            return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Unknown auction sort"));
        final com.minesource.economy.ah.AuctionService service;
        try { service = auctionService(); } catch (RuntimeException e) { return failed(e); }
        var filter = new com.minesource.economy.ah.AuctionService.Filter(category,
                type == null ? null : type.toUpperCase(java.util.Locale.ROOT), safeSort, null, null, null);
        return typed(service.list(filter).thenApply(rows -> rows.stream().limit(limit).map(a ->
                new AuctionInfo(a.id(), a.seller(), a.sellerName(), a.material(), a.itemName(), a.amount(),
                        a.category(), a.currency(), a.type(), a.shownPrice(), a.buyNow(), a.ends(), a.bidCount())).toList()));
    }

    @Override public CompletableFuture<AuctionBidReceipt> bidAuction(org.bukkit.entity.Player bidder, long auctionId,
            BigDecimal bid, String operationId) {
        if (bidder == null || !bidder.isOnline() || auctionId <= 0) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Bidder and auction id are required"));
        final com.minesource.economy.ah.AuctionService service; final String key;
        try { service = auctionService(); key = operationId(operationId, 80); } catch (RuntimeException e) { return failed(e); }
        return typed(service.bid(bidder, auctionId, bid, key).thenApply(r -> new AuctionBidReceipt(r.amount(), r.bought(), r.endsAt())));
    }

    @Override public CompletableFuture<AuctionBidReceipt> buyAuctionNow(org.bukkit.entity.Player buyer, long auctionId, String operationId) {
        if (buyer == null || !buyer.isOnline() || auctionId <= 0) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Buyer and auction id are required"));
        final com.minesource.economy.ah.AuctionService service; final String key;
        try { service = auctionService(); key = operationId(operationId, 80); } catch (RuntimeException e) { return failed(e); }
        return typed(service.buyNow(buyer, auctionId, key).thenApply(r -> new AuctionBidReceipt(r.amount(), r.bought(), r.endsAt())));
    }

    @Override public CompletableFuture<Void> cancelAuction(org.bukkit.entity.Player actor, long auctionId,
            String operationId) {
        if (actor == null || !actor.isOnline() || auctionId <= 0) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Actor and auction id are required"));
        final com.minesource.economy.ah.AuctionService service; final String key;
        try { service = auctionService(); key = operationId(operationId, 80); } catch (RuntimeException e) { return failed(e); }
        return typed(service.cancel(actor, auctionId, actor.hasPermission("sourceeconomy.ah.admin"), key));
    }

    @Override public CompletableFuture<List<BazaarProductInfo>> listBazaarProducts() {
        final com.minesource.economy.bazaar.BazaarService service;
        try { service = bazaarService(); } catch (RuntimeException e) { return failed(e); }
        return typed(service.products().thenApply(rows -> rows.stream().map(p ->
                new BazaarProductInfo(p.id(), p.name(), p.material(), p.category(), p.currency(), p.active())).toList()));
    }

    @Override public CompletableFuture<BazaarBookInfo> bazaarBook(String productId) {
        if (productId == null || productId.isBlank()) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Product id is required"));
        final com.minesource.economy.bazaar.BazaarService service;
        try { service = bazaarService(); } catch (RuntimeException e) { return failed(e); }
        return typed(service.bookOf(productId.trim()).thenApply(book -> new BazaarBookInfo(
                book.asks().stream().map(l -> new OrderLevel(l.price(), l.qty())).toList(),
                book.bids().stream().map(l -> new OrderLevel(l.price(), l.qty())).toList(), book.last())));
    }

    @Override public CompletableFuture<BazaarOrderReceipt> placeBazaarOrder(org.bukkit.entity.Player owner,
            String productId, String side, BigDecimal price, int quantity, String operationId) {
        if (owner == null || !owner.isOnline() || productId == null || productId.isBlank() || quantity <= 0)
            return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Owner, product and positive quantity are required"));
        String safeSide = side == null ? "" : side.toUpperCase(java.util.Locale.ROOT);
        if (!java.util.Set.of("BUY", "SELL").contains(safeSide))
            return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Side must be BUY or SELL"));
        final com.minesource.economy.bazaar.BazaarService service; final String key;
        try { service = bazaarService(); key = operationId(operationId, 80); } catch (RuntimeException e) { return failed(e); }
        try {
            return typed(service.place(owner, productId.trim(), safeSide, price, quantity, key).thenApply(r ->
                    new BazaarOrderReceipt(r.orderId(), r.filled(), r.remaining(), r.money())));
        } catch (RuntimeException failure) { return failed(failure); }
    }

    @Override public CompletableFuture<Void> cancelBazaarOrder(org.bukkit.entity.Player owner, long orderId,
            String operationId) {
        if (owner == null || !owner.isOnline() || orderId <= 0) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Owner and order id are required"));
        final com.minesource.economy.bazaar.BazaarService service; final String key;
        try { service = bazaarService(); key = operationId(operationId, 80); } catch (RuntimeException e) { return failed(e); }
        return typed(service.cancel(owner, orderId, owner.hasPermission("sourceeconomy.bazaar.admin"), key));
    }

    @Override public CompletableFuture<List<CompanyInfo>> listCompanies() {
        final com.minesource.economy.company.CompanyService service;
        try { service = companyService(); } catch (RuntimeException e) { return failed(e); }
        return typed(service.list().thenApply(rows -> rows.stream().map(c ->
                new CompanyInfo(c.id(), c.name(), c.ticker(), c.industry(), c.currency(),
                        c.listed(), c.totalShares(), c.price())).toList()));
    }

    @Override public CompletableFuture<List<CompanyProductInfo>> listCompanyProducts(String companyId) {
        if (companyId == null || companyId.isBlank()) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Company id is required"));
        final com.minesource.economy.company.CompanyService service;
        try { service = companyService(); } catch (RuntimeException e) { return failed(e); }
        return typed(service.products(companyId.trim(), false).thenApply(rows -> rows.stream().map(p ->
                new CompanyProductInfo(p.id(), p.company(), p.kind(), p.name(), p.price(), p.stock(), p.active())).toList()));
    }

    @Override public CompletableFuture<CompanyPurchaseReceipt> buyCompanyProduct(org.bukkit.entity.Player buyer,
            long productId, int quantity, String operationId) {
        if (buyer == null || !buyer.isOnline() || productId <= 0 || quantity <= 0) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Buyer, product and positive quantity are required"));
        final com.minesource.economy.company.CompanyService service; final String key;
        try { service = companyService(); key = operationId(operationId, 64); } catch (RuntimeException e) { return failed(e); }
        return typed(service.buy(buyer, productId, quantity, key).thenApply(r ->
                new CompanyPurchaseReceipt(r.total(), r.currency(), r.name())));
    }

    @Override public CompletableFuture<List<BankAccountInfo>> listBankAccounts(org.bukkit.entity.Player owner) {
        if (owner == null || !owner.isOnline()) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "An online owner is required"));
        final com.minesource.economy.bank.BankService service;
        try { service = bankService(); } catch (RuntimeException e) { return failed(e); }
        return typed(service.mine(owner.getUniqueId()).thenApply(rows -> rows.stream().map(a ->
                new BankAccountInfo(a.id(), a.name(), a.type(), a.owner(), a.currency(),
                        a.interest(), a.balance(), a.role())).toList()));
    }

    @Override public CompletableFuture<String> createBankAccount(org.bukkit.entity.Player owner, String name,
            String type, String currency, String operationId) {
        if (owner == null || !owner.isOnline() || name == null || name.isBlank())
            return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Owner and account name are required"));
        if (!owner.hasPermission("sourceeconomy.bank.create"))
            return failed(new ApiException(ApiErrorCode.PERMISSION_DENIED, "sourceeconomy.bank.create"));
        final com.minesource.economy.bank.BankService service; final String key, resolved;
        try { service = bankService(); key = operationId(operationId, 80); resolved = cur(currency); }
        catch (RuntimeException e) { return failed(e); }
        return typed(service.create(owner.getUniqueId(), owner.getName(), name, type, resolved, key));
    }

    @Override public CompletableFuture<Void> depositBankAccount(org.bukkit.entity.Player actor, String accountId,
            BigDecimal value, String operationId) {
        if (actor == null || !actor.isOnline() || accountId == null || accountId.isBlank()) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Online actor and account id are required"));
        final com.minesource.economy.bank.BankService service; final String key;
        try { service = bankService(); key = operationId(operationId, 80); }
        catch (RuntimeException e) { return failed(e); }
        return typed(service.deposit(actor.getUniqueId(), accountId, value, key));
    }

    @Override public CompletableFuture<Void> withdrawBankAccount(org.bukkit.entity.Player actor, String accountId,
            BigDecimal value, String operationId) {
        if (actor == null || !actor.isOnline() || accountId == null || accountId.isBlank()) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Online actor and account id are required"));
        final com.minesource.economy.bank.BankService service; final String key;
        try { service = bankService(); key = operationId(operationId, 80); }
        catch (RuntimeException e) { return failed(e); }
        return typed(service.withdraw(actor.getUniqueId(), accountId, value, key));
    }

    @Override public CompletableFuture<String> transferBankAccount(org.bukkit.entity.Player actor, String accountId,
            String target, BigDecimal value, String operationId) {
        if (actor == null || !actor.isOnline() || accountId == null || accountId.isBlank() || target == null || target.isBlank())
            return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Actor, account and target are required"));
        final com.minesource.economy.bank.BankService service; final String key;
        try { service = bankService(); key = operationId(operationId, 80); }
        catch (RuntimeException e) { return failed(e); }
        return typed(service.transfer(actor.getUniqueId(), accountId, target, value, key));
    }

    @Override public CompletableFuture<java.util.Map<String, BigDecimal>> treasuryBalances(org.bukkit.entity.Player viewer) {
        if (viewer == null || !viewer.isOnline() || !viewer.hasPermission("sourceeconomy.treasury.admin"))
            return failed(new ApiException(ApiErrorCode.PERMISSION_DENIED, "Treasury balance access requires sourceeconomy.treasury.admin"));
        final com.minesource.economy.treasury.TreasuryService service;
        try { service = treasuryService(); } catch (RuntimeException e) { return failed(e); }
        return typed(service.balances());
    }

    @Override public CompletableFuture<List<TreasuryBudgetInfo>> treasuryBudgets(org.bukkit.entity.Player viewer) {
        if (viewer == null || !viewer.isOnline() || !viewer.hasPermission("sourceeconomy.treasury.admin"))
            return failed(new ApiException(ApiErrorCode.PERMISSION_DENIED, "Treasury budget access requires sourceeconomy.treasury.admin"));
        final com.minesource.economy.treasury.TreasuryService service;
        try { service = treasuryService(); } catch (RuntimeException e) { return failed(e); }
        return typed(service.budgets().thenApply(rows -> rows.stream().map(b ->
                new TreasuryBudgetInfo(b.id(), b.name(), b.currency(), b.allocated(), b.spent())).toList()));
    }

    @Override public CompletableFuture<Void> depositTreasury(org.bukkit.entity.Player depositor,
            String currency, BigDecimal value, String operationId) {
        if (depositor == null || !depositor.isOnline()) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Depositor is required"));
        final com.minesource.economy.treasury.TreasuryService service; final String key, resolved;
        try { service = treasuryService(); key = operationId(operationId, 80); resolved = cur(currency); }
        catch (RuntimeException e) { return failed(e); }
        return typed(service.deposit(depositor, resolved, value, key));
    }

    @Override public CompletableFuture<BigDecimal> quoteTax(String kind, org.bukkit.entity.Player subject,
            String currency, BigDecimal gross) {
        if (kind == null || !java.util.Arrays.asList(com.minesource.economy.core.Taxes.KINDS).contains(kind.toUpperCase(java.util.Locale.ROOT))
                || gross == null || gross.signum() < 0 || (subject != null && !subject.isOnline())) {
            return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Tax kind, non-negative gross amount and online subject (or null) are required"));
        }
        final String resolved;
        final UUID taxSubject;
        try {
            resolved = cur(currency);
            taxSubject = subject == null ? null : com.minesource.economy.core.Taxes.subject(subject);
        } catch (RuntimeException e) { return failed(e); }
        String safeKind = kind.toUpperCase(java.util.Locale.ROOT);
        return typed(pl.db().read(tx -> com.minesource.economy.core.Taxes.compute(tx, safeKind, resolved, gross, taxSubject)));
    }

    @Override public CompletableFuture<List<PendingDelivery>> pendingDeliveries(org.bukkit.entity.Player viewer, int limit) {
        if (viewer == null || !viewer.isOnline() || limit < 1 || limit > 200) return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Online player and a limit between 1 and 200 are required"));
        UUID playerId = viewer.getUniqueId();
        return typed(pl.db().read(tx -> com.minesource.economy.core.Mailbox.list(tx, playerId, limit).stream()
                .map(row -> new PendingDelivery(row.id(), row.amount(), row.source(), row.ts())).toList()));
    }

    @Override public void claimDeliveries(org.bukkit.entity.Player player) {
        if (player == null || !player.isOnline()) throw new ApiException(ApiErrorCode.INVALID_ARGUMENT, "An online player is required");
        com.minesource.economy.core.Mailbox.deliver(player);
    }

}
