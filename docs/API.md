# Bukkit API

Source Economy, developed by Mine Source, exposes `com.minesource.economy.api.SourceEconomyAPI` as its preferred public service interface through Bukkit's ServicesManager. The previous `com.economycore.api.EconomyAPI` remains available as a compatibility interface. Consumer plugins should declare Source-Economy as a dependency, or a soft dependency if they can run without the service.

## Obtain the service

    RegisteredServiceProvider<SourceEconomyAPI> registration =
        Bukkit.getServicesManager().getRegistration(SourceEconomyAPI.class);
    if (registration == null) return;
    SourceEconomyAPI economy = registration.getProvider();

## Read balances

    UUID playerId = player.getUniqueId();
    String currency = economy.defaultCurrency();

    BigDecimal cached = economy.getCachedBalance(playerId, currency);
    economy.getBalance(playerId, currency).thenAccept(balance -> {
        Bukkit.getScheduler().runTask(plugin, () ->
            player.sendMessage(economy.format(currency, balance)));
    });

- defaultCurrency(): configured default currency ID.
- currencies(): immutable collection of currency IDs.
- format(currency, amount): formats an amount; throws IllegalArgumentException for an unknown currency.
- getCachedBalance(uuid, currency): last committed cached balance for an online/known player; zero for offline/unknown players.
- getBalance(uuid, currency): asynchronous database read. Invalid currency completes exceptionally.

## Money operations

    BigDecimal amount = new BigDecimal("12.50");

    economy.has(playerId, "coins", amount).thenAccept(hasFunds -> {
        // Do not block the main server thread.
    });

    economy.transfer(fromUuid, toUuid, "coins", amount, "my-plugin:purchase")
        .thenAccept(success -> {
            // true means committed; false means rejected.
        });

    economy.deposit(playerId, "coins", amount, "my-plugin:reward");
    economy.withdraw(playerId, "coins", amount, "my-plugin:fee");

| Method | Contract |
|---|---|
| has(uuid, currency, amount) | Asynchronous funds check; negative amounts return false |
| deposit(uuid, currency, amount, reason) | Creates money from the system account; trusted integrations only |
| withdraw(uuid, currency, amount, reason) | Removes money to the system account; fails if funds are insufficient |
| transfer(from, to, currency, amount, reason) | Atomic player-to-player transfer without Vault fees or transfer fees |

Writes are asynchronous and return CompletableFuture<Boolean>. A true result is returned only after commit. Invalid currencies or rejected writes return false for write operations. Use positive BigDecimal values; never use double for money.

The reason is stored as the transaction note. Keep it short and namespaced, for example my-plugin:quest-reward.

## Threading

- Never call get() or join() on an API future from the main server thread.
- Schedule Bukkit/player/inventory work back onto the main thread from completion callbacks.
- Cached balance reads are for immediate UI display; use getBalance for a fresh committed read.
- A returned false means the write did not commit.

## Vault and PlaceholderAPI

Vault is a separate optional bridge. Vault consumers use the configured Vault currency and provider priority. Direct EconomyAPI.transfer does not apply Vault fees.

PlaceholderAPI's preferred identifier is `sourceeconomy`. The legacy `economycore` identifier is registered in parallel for existing server configurations; both expose the same placeholder suffixes. See the README and compatibility guide.

## API stability

`SourceEconomyAPI` is the preferred public API surface for Source Economy 1.0.x. The original `EconomyAPI` remains registered as a compatibility service for existing integrations. The `com.economycore` namespace is retained during the staged compatibility migration; consumers should not treat internal implementation packages as stable. Internal classes under com.economycore.core and module packages are implementation details and are not covered by API compatibility guarantees.
