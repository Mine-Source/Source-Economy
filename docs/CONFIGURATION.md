# Configuration reference

The source of truth is src/main/resources/config.yml. New keys are merged into existing configurations during upgrades; existing operator values are preserved. Module enable/disable changes require a server restart. In-game editors may override module values stored in the database.

## Modules

All 16 modules default to enabled:

| Key | Default |
|---|---:|
| modules.economy | true |
| modules.shop | true |
| modules.markets | true |
| modules.auction | true |
| modules.bazaar | true |
| modules.traders | true |
| modules.trade | true |
| modules.playershops | true |
| modules.bank | true |
| modules.stocks | true |
| modules.company | true |
| modules.treasury | true |
| modules.analytics | true |
| modules.sinks | true |
| modules.vault | true |
| modules.showcase | true |

## Database and backups

| Key | Default | Meaning |
|---|---:|---|
| database.read-threads | 2 | Dedicated read workers; bounded separately from economic writes |
| database.read-queue-capacity | 256 | Maximum queued read tasks before backpressure |
| database.write-queue-capacity | 2048 | Maximum queued write tasks before backpressure |
| database.synchronous | FULL | SQLite durability; FULL prioritizes committed-data durability |
| database.backup.enabled | true | Automatic backups |
| database.backup.interval-hours | 6 | Periodic backup interval |
| database.backup.keep | 20 | Retained backup count |
| database.backup.on-shutdown | true | Backup during normal shutdown |

Backups are also created at startup and before migrations/restores. Local file backups apply only to SQLite; MySQL/MariaDB require native database backups. Never share a SQLite database file between servers.

### Provider, cluster, and Redis

| Key | Default | Meaning |
|---|---:|---|
| database.provider | sqlite | `sqlite`, `mysql` or `mariadb`. SQLite is the default; remote providers are opt-in and await real-server certification. PostgreSQL remains disabled. Configure `database.remote.*` before first startup. Changing providers does not copy existing SQLite data; migrate it separately. |
| database.remote.host | 127.0.0.1 | MySQL/MariaDB hostname or IP; use a hostname matching the TLS certificate when TLS is enabled. |
| database.remote.port | 3306 | MySQL/MariaDB TCP port. |
| database.remote.database | source_economy | Dedicated database/schema for Source Economy. |
| database.remote.username | source_economy | SQL account with schema migration and runtime privileges. |
| database.remote.password | empty | Password for the remote SQL account. |
| database.remote.tls | true | Require certificate and hostname verification. Disable only on trusted private networks. |
| database.cluster.enabled | false | Must remain false with SQLite; cluster mode requires a shared transactional SQL backend. |
| database.cluster.server-id | empty | Unique, stable ID per Minecraft server; claimed at startup and duplicate active IDs cause the conflicting process to disable itself. |
| database.cluster.heartbeat-seconds | 15 | Node heartbeat interval, clamped to 5–30 seconds. |
| database.cluster.outbox-retention-days | 7 | Retention for fully delivered events (1–90 days); pending and dead-letter deliveries are never purged. |
| database.redis.enabled | false | Optional Pub/Sub wake-up signal, started only when `database.cluster.enabled` is true. SQL outbox remains authoritative; Redis does not store balances or provide a distributed cache. |
| database.redis.host / port | 127.0.0.1 / 6379 | Redis endpoint. |
| database.redis.username / password | empty | Optional Redis ACL credentials. |
| database.redis.database | 0 | Redis logical database (0–15). |
| database.redis.tls | false | Enables TLS with certificate and hostname verification. |
| database.redis.channel | sourceeconomy:cluster | Pub/Sub channel. |

Do not enable database.cluster with SQLite or point multiple Minecraft servers at the same SQLite file. Redis alone does not make the economy multi-server. MySQL/MariaDB providers are implemented as opt-in but are not production-certified until the real-server checklist is complete; PostgreSQL remains disabled.

## Economy and currencies

| Key | Default |
|---|---:|
| economy.default-currency | coins |
| economy.notify-admin-changes | true |
| economy.min-transfer | 0.01 |
| economy.transfer-fee-percent | 0 |
| economy.currencies[0].id | coins |
| economy.currencies[0].name | Monedas |
| economy.currencies[0].symbol | $ |
| economy.currencies[0].decimals | 2 |
| economy.currencies[0].start-balance | 100 |
| economy.currencies[0].transferable | true |

Each currency defines its own ID, display name, symbol, decimal precision, starting balance, and transfer permission. Use decimal strings for amounts.

## Markets and player trading

| Key | Default |
|---|---:|
| markets.timezone | UTC |
| auction-house.commission-percent | 5 |
| auction-house.listing-fee-percent | 1 |
| auction-house.max-listings | 10 |
| auction-house.min-price | 1 |
| auction-house.max-price | 1000000000 |
| auction-house.max-duration-hours | 168 |
| auction-house.min-bid-increment-percent | 5 |
| auction-house.anti-snipe.window-seconds | 120 |
| auction-house.anti-snipe.extend-seconds | 120 |
| auction-house.anti-snipe.max-extensions | 10 |
| bazaar.commission-percent | 1.25 |
| bazaar.max-orders | 28 |
| trade.confirm-delay-seconds | 3 |
| trade.max-distance | 0 (unlimited) |
| trade.session-timeout-seconds | 300 |
| playershops.max-shops | 3 |
| playershops.creation-cost | 0 |
| playershops.max-items | 45 |
| playershops.commission-percent | 2 |

Each custom market can define its own currency, access permission, schedule, products, stock, tax, and commission through the in-game editor.

## Bank

| Key | Default |
|---|---:|
| bank.max-accounts | 5 |
| bank.max-members | 20 |
| bank.creation-fee | 0 |
| bank.interest.enabled | false |
| bank.interest.personal-percent | 0.02 |
| bank.interest.shared-percent | 0.01 |
| bank.interest.max-balance | 1000000 |
| bank.interest.max-payout-per-account | 1000 |
| bank.interest.source | TREASURY |
| bank.interest.interval-minutes | 1440 |

Interest is disabled by default. When enabled, payouts are funded only by the treasury, bounded by the configured account balance and payout caps, and processed on a persisted interval. The default percentages are per interval, not annual rates.

## Companies

| Key | Default |
|---|---:|
| companies.creation-cost | 5000 |
| companies.initial-shares | 1000 |
| companies.initial-share-price | 10 |
| companies.max-per-player | 3 |
| companies.max-members | 50 |
| companies.corporate-tax-percent | 5 |
| companies.payroll-interval-minutes | 60 |
| companies.dividend-interval-hours | 24 |

The companies.defaults list seeds three sample companies: MINC (Minera Central), AGRO (AgroCorp), and FORJ (Forja Real). Each entry defines its ID, name, ticker, industry, description, shares, initial price, capital, automatic dividend percentage, icon, and product production/stock settings. Edit or remove these sample entries before opening a live economy if they do not fit the server.

## Stocks and treasury

| Key | Default |
|---|---:|
| stocks.commission-percent | 0.5 |
| stocks.max-orders | 20 |
| stocks.sensitivity | 0.02 |
| stocks.max-step | 0.05 |
| stocks.max-price-multiplier | 100 |
| stocks.tick-seconds | 30 |
| stocks.snapshot-minutes | 10 |
| treasury.allow-player-proposals | true |
| treasury.max-open-proposals | 2 |
| treasury.min-votes | 1 |
| treasury.wealth-tax-interval-hours | 24 |

## Analytics

| Key | Default |
|---|---:|
| analytics.snapshot-minutes | 10 |
| analytics.manipulation.enabled | true |
| analytics.manipulation.interval-minutes | 5 |
| analytics.manipulation.window-minutes | 60 |
| analytics.manipulation.wash-min-trades | 6 |
| analytics.manipulation.min-trades | 5 |
| analytics.manipulation.price-move-percent | 15 |
| analytics.manipulation.dominance-percent | 60 |
| analytics.alerts.large-transfer | 1000000 |
| analytics.alerts.concentration-percent | 50 |
| analytics.alerts.supply-growth-percent | 10 |
| analytics.alerts.treasury-low | 0 |

## Vault, personal vault, and showcases

| Key | Default |
|---|---:|
| vault.enabled | true |
| vault.force-priority | false |
| vault.currency | empty (default currency) |
| personal-vault.max-pages | 8 |
| personal-vault.free-pages | 1 |
| personal-vault.currency | empty (default currency) |
| personal-vault.page-prices[2] | 5000 |
| personal-vault.page-prices[3] | 15000 |
| personal-vault.page-prices[4] | 40000 |
| personal-vault.page-prices[5] | 100000 |
| personal-vault.page-prices[6] | 250000 |
| personal-vault.page-prices[7] | 600000 |
| personal-vault.page-prices[8] | 1500000 |
| personal-vault.deny-shulker-boxes | false |
| showcases.max | 50 |

The personal-vault blacklist defaults to BARRIER, command blocks, structure blocks, structure void, jigsaw, debug stick, light, and bedrock.

## Notifications, sinks, and placeholders

| Key | Default |
|---|---:|
| notifications.enabled | true |
| notifications.sound | true |
| sinks.interval-minutes | 60 |
| sinks.anvil.per-level | 5 |
| sinks.shop.per-day | 25 |
| sinks.company.per-day | 100 |
| sinks.inactivity.days | 30 |
| sinks.inactivity.percent-per-day | 1 |
| sinks.inactivity.exempt-below | 1000 |
| sinks.destination | BURN |
| placeholders.enabled | true |
| placeholders.refresh-seconds | 30 |

All money sinks are disabled unless `sinks.enabled: true` is explicitly set. This gate covers anvil fees, shop/company upkeep, and inactivity decay. BURN destroys removed money; TREASURY routes it to the treasury account. The anvil bypass permission is sourceeconomy.sinks.bypass. Changing the global gate requires a restart.

## GUI

| Key | Default | Meaning |
|---|---:|---|
| gui.modern-colors | true | Modern hex palette; false uses classic colors |
| gui.sounds | true | Menu sounds |
| gui.clickable-messages | true | Clickable controls in notifications |
| gui.page-size | 45 | List size, 9–45 and a multiple of 9 |

## Vault provider priority

By default Source-Economy registers at NORMAL priority and coexists with other Vault providers. Setting vault.force-priority to true deliberately unregisters competing providers; only do this when Source-Economy must be the authoritative economy for all Vault consumers.
