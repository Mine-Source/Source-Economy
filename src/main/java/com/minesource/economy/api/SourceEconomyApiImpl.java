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

    private static String operationId(String id) {
        if (id == null || id.isBlank() || id.length() > 128) {
            throw new ApiException(ApiErrorCode.INVALID_ARGUMENT, "operationId must contain 1..128 characters");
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
                case "BANK" -> {
                    if (Sql.count(tx, "SELECT COUNT(*) FROM bank_accounts WHERE id=?", account.id()) == 0)
                        throw new ApiException(ApiErrorCode.ACCOUNT_NOT_FOUND, "Bank account does not exist");
                }
                case "COMPANY" -> {
                    if (Sql.count(tx, "SELECT COUNT(*) FROM companies WHERE id=?", account.id()) == 0)
                        throw new ApiException(ApiErrorCode.ACCOUNT_NOT_FOUND, "Company account does not exist");
                }
                case "TREASURY" -> {
                    if (!account.id().equals("main")) throw new ApiException(ApiErrorCode.ACCOUNT_NOT_FOUND, "Treasury account does not exist");
                }
                case "PLAYER", "ESCROW" -> { }
                default -> throw new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Unsupported account type");
            }
            return Ledger.bal(tx, target, resolved);
        }));
    }

    @Override public CompletableFuture<List<TransactionRecord>> getTransactions(UUID player, String currency, int limit) {
        if (player == null || limit < 1 || limit > 500) {
            return failed(new ApiException(ApiErrorCode.INVALID_ARGUMENT, "Player UUID and a limit between 1 and 500 are required"));
        }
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
}
