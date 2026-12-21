# Source Economy Bukkit API

Source Economy by Mine Source exposes one public service interface: `com.minesource.economy.api.SourceEconomyAPI`. It is registered through Bukkit's ServicesManager. Internal implementation classes are not part of the public contract.

## Obtain the service

```java
RegisteredServiceProvider<SourceEconomyAPI> registration =
    Bukkit.getServicesManager().getRegistration(SourceEconomyAPI.class);
if (registration == null) return;
SourceEconomyAPI economy = registration.getProvider();
```

## Read balances

```java
UUID playerId = player.getUniqueId();
String currency = economy.defaultCurrency();

BigDecimal cached = economy.getCachedBalance(playerId, currency);
economy.getBalance(playerId, currency).thenAccept(balance -> {
    Bukkit.getScheduler().runTask(plugin, () ->
        player.sendMessage(economy.format(currency, balance)));
});
```

- `defaultCurrency()`: configured default currency ID.
- `currencies()`: immutable collection of currency IDs.
- `format(currency, amount)`: formats an amount; throws for an unknown currency.
- `getCachedBalance(uuid, currency)`: last committed cached balance.
- `getBalance(uuid, currency)`: asynchronous database read.

## Money operations

```java
BigDecimal amount = new BigDecimal("12.50");

economy.has(playerId, "coins", amount);
economy.transfer(fromUuid, toUuid, "coins", amount, "my-plugin:purchase");
economy.deposit(playerId, "coins", amount, "my-plugin:quest-reward");
economy.withdraw(playerId, "coins", amount, "my-plugin:fee");
```

All writes return `CompletableFuture<Boolean>`. A true result means the transaction committed. Use positive `BigDecimal` values; never use `double` for money. Idempotent overloads accept an operation ID for safe retries.

## Threading and integrations

- Never call `get()` or `join()` on an API future from the main server thread.
- Schedule Bukkit/player/inventory work back onto the main thread from completion callbacks.
- Vault is an optional separate bridge. Direct API transfers do not apply Vault fees.
- PlaceholderAPI uses the single identifier `sourceeconomy`, for example `%sourceeconomy_balance%`.

## API stability

`SourceEconomyAPI` is the public integration contract. Packages below `com.minesource.economy.core` and the module packages are implementation details and may change between releases.
