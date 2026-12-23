# Source Economy Bukkit API

**Public contract:** com.minesource.economy.api.SourceEconomyAPI  
**API SemVer:** 1.1.0 (independent of the plugin/JAR version)  
**Registration:** Bukkit ServicesManager  
**Compatibility:** additive API surface; internal core and module implementation packages are not public contracts.

## Obtain the service

```java
import com.minesource.economy.api.SourceEconomyAPI;
import org.bukkit.Bukkit;
import org.bukkit.plugin.RegisteredServiceProvider;

RegisteredServiceProvider<SourceEconomyAPI> registration =
    Bukkit.getServicesManager().getRegistration(SourceEconomyAPI.class);
if (registration == null) return;

SourceEconomyAPI economy = registration.getProvider();
if (!"1.1.0".equals(economy.apiVersion())) return;
```

The service is registered after the configured modules finish startup. It is unregistered automatically when Source Economy disables.

## Threading and lifecycle

- Database operations return CompletableFuture and must not be awaited with get() or join() on the server thread.
- Methods accepting Bukkit Player objects are intended to be called on the server thread while that player is online. The returned database work is asynchronous.
- Do not retain Player references after the call. Retain UUIDs instead.
- Schedule Bukkit entity, inventory, and UI work back to the main thread from future callbacks.
- Read-only module methods fail with ApiException(MODULE_DISABLED) when the corresponding module is disabled.
- Use BigDecimal for all money values. Never convert money through double.

## Currencies and balances

```java
String currency = economy.defaultCurrency();
var currencies = economy.currencyInfo();

BigDecimal cached = economy.getCachedBalance(player.getUniqueId(), currency);
economy.getBalance(player.getUniqueId(), currency).thenAccept(balance -> {
    // asynchronous committed balance
});

economy.getAccountBalance(
    com.minesource.economy.api.AccountRef.company("minesource"), currency);
economy.getBankAccountBalance(player, "B1001");
economy.getTreasuryBalance(adminPlayer, currency);
```

- currencies() returns immutable currency IDs.
- currencyInfo() returns ID, display name, symbol, precision, starting balance, transferability and default flag.
- getCachedBalance is a last-committed cache value, not a database freshness guarantee.
- getAccountBalance supports public PLAYER and COMPANY account references. Bank, treasury and escrow balances use their dedicated methods so membership/permission and namespace checks are applied. SYSTEM accounts are deliberately not exposed.
- getTransactions(viewer, targetUuid, currency, limit) returns the target player's journal entries, newest first; limit is 1–500. A player may inspect their own history; inspecting another player's history requires sourceeconomy.analytics.admin.

## Idempotent money operations and typed failures

**Trust boundary:** the ServicesManager API is a privileged server-side integration surface. Only install trusted plugins; integrations with access to deposit/withdraw can explicitly create or destroy money. Never forward these methods to player-controlled commands, web requests, or untrusted scripts without your own authorization layer.

Legacy deposit, withdraw and transfer methods still return CompletableFuture<Boolean> for compatibility. New integrations should prefer the detailed methods:

```java
String operationId = "quest-reward:" + questRunId;

economy.depositDetailed(playerId, "coins", new BigDecimal("25.00"),
        "quest-complete", operationId)
    .whenComplete((receipt, failure) -> {
        if (failure != null) {
            var error = com.minesource.economy.api.ApiException.from(failure);
            // Handle error.code() without parsing a localized message.
            return;
        }
        // receipt.applied() is false when this exact operation was already committed.
    });
```

- Reuse an operation ID only when retrying the exact same request with identical arguments.
- A different payload under an existing key fails with OPERATION_ID_CONFLICT; it is never treated as a successful retry.
- Receipts, balance mutations and journal entries commit atomically.
- OperationReceipt.applied() is false when the request had already committed.
- Player-to-player API transfers respect the currency's transferable setting.
- Deposit/withdraw represent explicit SYSTEM source/sink operations. Use them only for legitimate plugin rewards or fees.

Stable error categories are exposed by ApiErrorCode: INVALID_ARGUMENT, UNKNOWN_CURRENCY, INSUFFICIENT_FUNDS, OPERATION_ID_CONFLICT, OPERATION_INCOMPLETE, ACCOUNT_NOT_FOUND, MODULE_DISABLED, DATABASE_UNAVAILABLE, NOT_FOUND, PERMISSION_DENIED, OUT_OF_STOCK, LIMIT_REACHED, MARKET_CLOSED, INVALID_STATE, BUSINESS_RULE_VIOLATION and INTERNAL_ERROR. ApiException.sourceCode() preserves the originating Source Economy message key when one exists.

## Escrow

Use a namespaced escrow bucket to reserve money without creating or destroying it:

```java
var escrow = new com.minesource.economy.api.EscrowRef("myplugin", "auction-842");

economy.reserve(playerId, escrow, "coins", new BigDecimal("100.00"),
        "auction deposit", "auction-842:reserve");

// On cancellation:
economy.release(playerId, escrow, "coins", new BigDecimal("100.00"),
        "auction refund", "auction-842:refund");

// On successful sale:
economy.settle(sellerId, escrow, "coins", new BigDecimal("100.00"),
        "auction settlement", "auction-842:settle");
```

Every reserve/release/settle call has its own stable operation ID. The escrow namespace is part of the persisted account ID; keep it stable across restarts and releases. The escrow API moves only the specified amount and never implicitly releases a remainder.

## Bank accounts

listBankAccounts(ownerPlayer) returns only the online caller's accounts. Bank balance reads require the online member. Create, deposit, withdraw and transfer operations use the online Player identity and are checked by the bank module's existing membership/role rules and durable operation IDs:

- createBankAccount(ownerPlayer, name, PERSONAL or SHARED, currency, operationId)
- depositBankAccount(actorPlayer, accountId, amount, operationId)
- withdrawBankAccount(actorPlayer, accountId, amount, operationId)
- transferBankAccount(actorPlayer, accountId, targetAccountOrPlayerName, amount, operationId)

## Markets, auctions, Bazaar and companies

The API exposes immutable DTOs rather than internal service/model classes:

- **Markets:** listMarkets(), listMarketProducts(marketId, category), buyMarketProduct(player, productId, quantity, operationId).
- **Auctions:** listAuctions(category, type, sort, limit), bidAuction(player, auctionId, amount, operationId), buyAuctionNow(...), cancelAuction(...).
- **Bazaar:** listBazaarProducts(), bazaarBook(productId), placeBazaarOrder(player, productId, BUY or SELL, priceOrNull, quantity, operationId), cancelBazaarOrder(...). A null price requests a market order. SELL orders use the module's durable inventory-removal journal.
- **Companies:** listCompanies(), listCompanyProducts(companyId), buyCompanyProduct(player, productId, quantity, operationId).

Purchases, bids, order placement/cancellation and company purchases delegate to the same module services used by the in-game menus. The module remains responsible for its own permissions, limits, inventory custody, taxes, fees, stock and escrow rules; an API call is not an administrator bypass.

## Treasury, taxes and deliveries

- treasuryBalances(viewer), treasuryBudgets(viewer) and getTreasuryBalance(viewer, currency) expose read-only treasury data only to online players with sourceeconomy.treasury.admin.
- depositTreasury(player, currency, amount, operationId) uses the treasury module's player deposit flow.
- quoteTax(kind, subjectPlayer, currency, gross) calculates a read-only estimate for SALES, INCOME, TRANSFER or WEALTH. Pass the online Player to apply sourceeconomy.tax.exempt automatically, or null for a no-subject/exempt quote. A quote does not reserve a rate or guarantee the final amount; the actual transaction recalculates tax atomically.
- pendingDeliveries(viewer, limit) exposes only the online caller's mailbox row metadata (ID, amount, source, creation time), not serialized item payloads. claimDeliveries(player) invokes the normal durable mailbox delivery flow for that online player. Players can also claim items through the in-game mailbox.

## Domain events

Listen for com.minesource.economy.events.EconomyTransactionEvent and com.minesource.economy.events.EconomicOperationEvent. The first reports committed journal rows; the second reports the durable operation ID and kind when its receipt transitions to COMMITTED. Both are synchronous, observational post-commit events and cannot cancel or roll back money.

Example transaction listener (the operation event exposes operationId(), kind() and completedAt()):

```java
@EventHandler
public void onEconomyTransaction(EconomyTransactionEvent event) {
    if ("API_TRANSFER".equals(event.type())) {
        // Journal row is already committed.
        String operationId = event.operationId();
    }
}
```

The event is fired synchronously on the main thread after the ledger transaction commits. It is observational and cannot cancel or roll back money. It includes timestamp, transaction type, source/destination account, currency, amount, fee, tax, note and operation ID. One event is emitted per committed ledger journal row. Do not use it as a pre-transaction veto hook. EconomicOperationEvent deliberately does not expose the persisted result payload.

## Vault and PlaceholderAPI

Vault is a separate compatibility adapter and uses the configured Vault currency. It does not expose the full multi-currency, escrow or transaction-history API. PlaceholderAPI uses the sourceeconomy identifier.

## API stability

- Check apiVersion() and compare the major component before depending on newer methods.
- Additive methods and DTOs are introduced under SemVer minor versions; incompatible removals or behavior changes require a major version.
- Do not access com.minesource.economy.core.*, module internals, SQLite tables, or private service implementations. They are not stable integration points.
