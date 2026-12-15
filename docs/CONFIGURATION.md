# Configuration reference

The authoritative defaults are in src/main/resources/config.yml. New keys are merged into existing configuration during upgrades; existing operator values are preserved. Restart the server after changing module enable/disable settings.

## Modules

The modules section toggles economy, shop, markets, auction, bazaar, traders, trade, playershops, bank, stocks, company, treasury, analytics, sinks, vault, and showcase.

## Database and backups

| Key | Default | Meaning |
|---|---|---|
| database.synchronous | FULL | SQLite durability setting; FULL prioritizes committed-data durability |
| database.backup.enabled | true | Enable automatic backups |
| database.backup.interval-hours | 6 | Periodic backup interval |
| database.backup.keep | 20 | Number of backups retained |
| database.backup.on-shutdown | true | Backup during normal shutdown |

The SQLite database is local to one server. Do not share it between server processes.

## Economy and currencies

- economy.default-currency: default currency ID (coins).
- economy.notify-admin-changes: notify players when an administrator changes their balance.
- economy.min-transfer: minimum player transfer (0.01).
- economy.transfer-fee-percent: player transfer fee.
- economy.currencies[]: currency definitions with id, name, symbol, decimals, start-balance, and transferable.

Use decimal strings for monetary values. Do not represent money as floating-point values.

## Markets and player trading

| Section | Main keys |
|---|---|
| markets | timezone for schedules/rotations |
| auction-house | commission, listing fee, listing count, min/max price, duration, bid increment, anti-snipe window/extensions |
| bazaar | commission and maximum open orders |
| trade | confirmation delay, maximum distance, session timeout |
| playershops | maximum shops, creation cost, item count, commission |

Each custom market can define its own currency, access permission, schedule, products, stock, tax, and commission through the in-game editor.

## Bank and company

- bank.max-accounts, creation-fee, and bank.interest.* configure account limits, fees, interest rates, maximum interest-bearing balance, funding source, and interval.
- companies.creation-cost, initial-shares, initial-share-price, max-per-player, max-members, corporate-tax-percent, payroll-interval-minutes, and dividend-interval-hours configure player companies.
- companies.defaults[] defines preconfigured companies, tickers, products, stock, prices, automatic dividends, and production intervals/caps.

## Stocks and treasury

- stocks.commission-percent, max-orders, sensitivity, max-step, max-price-multiplier, tick-seconds, and snapshot-minutes configure the stock order book and price movement.
- treasury.allow-player-proposals, max-open-proposals, min-votes, and wealth-tax-interval-hours configure projects and wealth tax.

## Analytics

- analytics.snapshot-minutes controls snapshots.
- analytics.manipulation.* configures wash-trading/price-manipulation detection intervals, windows, trade counts, price movement, and account dominance.
- analytics.alerts.* configures large-transfer, concentration, supply-growth, and low-treasury thresholds.

## Vault and showcases

- vault.enabled: enable the Vault economy bridge.
- vault.force-priority: default false. When true, Source-Economy removes other Vault economy providers.
- vault.currency: currency exposed through Vault; empty uses the default currency.
- personal-vault.max-pages, free-pages, currency, page-prices, deny-shulker-boxes, and blacklist configure personal vault storage.
- showcases.max: maximum physical showcases.

## Sinks, notifications, and placeholders

- sinks.interval-minutes: periodic sink evaluation.
- sinks.anvil.per-level: anvil fee per level.
- sinks.shop.per-day and sinks.company.per-day: daily maintenance for player shops/companies.
- sinks.inactivity.days, percent-per-day, exempt-below: inactivity decay thresholds.
- sinks.destination: BURN destroys removed money; TREASURY routes it to treasury.
- notifications.enabled and notifications.sound: player notifications.
- placeholders.enabled and placeholders.refresh-seconds: PlaceholderAPI expansion and refresh interval.

## GUI

- gui.modern-colors: modern hex palette vs classic colors.
- gui.sounds: menu sounds.
- gui.clickable-messages: clickable message controls.
- gui.page-size: list page size, from 9 to 45 in multiples of 9.
