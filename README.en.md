# Source Economy

**By Mine Source** · Advanced Minecraft economy suite

[Español](README.md) | [English](README.en.md)

**Source Economy** is an advanced all-in-one economy suite by **Mine Source** for **Paper, Spigot, and Purpur 1.21.11** on Java 21. One JAR, no NMS, no web panel: administration is performed in-game through the /eco GUI.

Features include multi-currency balances, shop, custom markets, auction house, bazaar order book, NPC traders, player trades, player shops, banks, stock exchange, companies, treasury, taxes, analytics, money sinks, personal vaults, and showcases.

SQLite is the default local provider. MySQL/MariaDB are opt-in remote providers for a shared economy (MySQL 8.0.17+, MariaDB 10.8+); real-server validation is still pending, so they are not yet certified for production. Switching from SQLite does not copy existing data; migrate it separately. PostgreSQL remains disabled. Folia is not supported.

## Quick start

1. Stop the server.
2. Place one SourceEconomy JAR in the plugins folder.
3. Start the server and check the console for successful module enablement and database migration errors. SQLite creates a local file; for MySQL/MariaDB, configure `database.provider` and `database.remote.*` before first startup.
4. Open /eco as an administrator.
5. Review the default currency, fees, taxes, sinks, and module settings before opening the server to players.

Requirements: Java 21 and Paper, Spigot, or Purpur 1.21.11. The SQLite JDBC driver is shaded into the plugin JAR. Vault, PlaceholderAPI, and LuckPerms are optional.

See [Installation](docs/INSTALLATION.md) and [Upgrading](docs/UPGRADING.md).

## Economy model and integrity

- BigDecimal money amounts and versioned SQLite transactions.
- Player, bank, company, treasury, system, and escrow accounts.
- Fees, progressive taxes, audit records, and configurable treasury routing.
- SQLite WAL with FULL synchronous durability by default.
- Durable mailbox delivery journals, operation tokens, and idempotent receipts.
- On restart, uncommitted item reservations are refunded once; committed operations are not refunded again.
- The configured CI workflow is designed to perform 1,000 concurrent ledger transfers and forced process termination before and after an item-operation commit; final execution and certification are pending.

The inventory and database are not one physical transaction. Durable journals and receipts provide the recovery protocol across that boundary.

## Modules

| Module | Features |
|---|---|
| Economy | Multi-currency balances, pay, baltop, history, admin adjustments, taxes |
| Shop | Categories, prices, stock, discounts, bulk sell |
| Markets | Unlimited custom markets, currencies, schedules, rotation, stock, permissions |
| Auction | BIN listings, bids, anti-sniping, favorites, commissions |
| Bazaar | Price-time order book, partial fills, market/limit orders, escrow |
| Traders | Native villager trades or custom money/command menus; NPC identifier linking |
| Player trade | Two-sided item/money offers, dual acceptance, final confirmation |
| Player shops | Player-owned stock, prices, limits, commissions |
| Bank | Personal/shared accounts, deposits, withdrawals, transfers, interest |
| Stocks | IPOs, market/limit orders, price movement, portfolios, dividends |
| Companies | Player/default companies, members, payroll, products, accounting, shares |
| Treasury | Taxes, budgets, subsidies, rewards, player proposals and votes |
| Analytics | Money supply, circulation, inflation, rankings, alerts |
| Sinks | Anvil fees, shop/company maintenance, inactivity decay |
| Personal vault | Up to eight pages, page permissions/prices, blacklist |
| Showcase | Physical item/text displays for auction and shop products |

Bank interest is opt-in and disabled by default. When enabled, payouts are funded by the treasury, never minted from SYSTEM; per-interval rates and account payout caps are configurable. See [Configuration](docs/CONFIGURATION.md).

Money sinks are globally disabled by default. An administrator must explicitly set `sinks.enabled: true` before anvil fees, upkeep, or inactivity decay can charge players. See [Configuration](docs/CONFIGURATION.md).

Bazaar administrators can register a material or the full item held in hand; custom names, lore, enchantments, and serialized item data are preserved through order fills and refunds.

All 16 modules can be enabled or disabled through the modules section of config.yml.

## Commands

| Command | Purpose |
|---|---|
| /eco | Administration center and module editors |
| /balance [player] | View balances |
| /pay <player> <amount> [currency] | Transfer money |
| /baltop [currency] | Wealth ranking |
| /shop and /sellall | Server shop and bulk sell |
| /markets [id] | Browse custom markets |
| /ah [sell ...] | Auction house |
| /bazaar | Buy/sell order book |
| /trader open <id> [player] | Open an NPC trader |
| /trade <player> | Player-to-player trade |
| /pshop | Player shops |
| /bank | Bank accounts |
| /stocks | Stock exchange |
| /company | Companies |
| /treasury | Treasury and projects |
| /ecostats | Economy analytics |
| /mailbox | Claim pending items |
| /vault [player] | Personal vault |
| /showcase | Physical showcases |

SQLite restore is available as /eco restore <backup-file.db> from the console only and requires no players to be online. MySQL/MariaDB use native database backup and restore procedures.

## Vault, PlaceholderAPI, and LuckPerms

- PlaceholderAPI uses the single identifier `sourceeconomy` (for example, `%sourceeconomy_balance%`).
- All permissions use the `sourceeconomy.*` namespace, including dynamic `.limit.N` nodes.

- Vault is optional. Source Economy registers at NORMAL priority by default and coexists with other economy providers. Set vault.force-priority true only when Source Economy must replace them.
- PlaceholderAPI is optional and registers the sourceeconomy expansion.
- LuckPerms is an optional soft dependency. Permissions are exposed through Bukkit's permission system and can also be assigned by other Bukkit-compatible permission managers.
- Startup detects declared command/alias collisions and reports the namespaced Source Economy command to use.

See [Ecosystem compatibility](docs/ECOSYSTEM-COMPATIBILITY.md).

## Data, backups, and upgrades

Data is stored under plugins/SourceEconomy/. SQLite supports automatic local file snapshots on startup, periodically, on normal shutdown, and before migrations; use /eco backup to create one manually. The backup/restore commands are unavailable with remote MySQL/MariaDB: use the database server's native backup and restore procedures and include the complete schema plus migration journal. Do not edit SQLite or recovery journal files while the server is running.

Do not use /reload or PlugMan. Stop the server before replacing the JAR. Migrations are forward-oriented; restore the complete pre-upgrade data directory and matching old JAR to roll back.

See [Configuration](docs/CONFIGURATION.md), [Permissions](docs/PERMISSIONS.md), and [Upgrading](docs/UPGRADING.md).

## Public Bukkit API

The public service interface is `com.minesource.economy.api.SourceEconomyAPI` (API SemVer 1.1.0), registered through Bukkit's ServicesManager. It exposes multi-currency balances, account history, idempotent transfers, namespaced escrow, permission-checked bank operations, markets, auctions, Bazaar, companies, treasury, tax quotes, mailbox delivery metadata, and post-commit Bukkit events. API reads and writes return CompletableFuture; do not block the main server thread. Use BigDecimal for all amounts.

See [API documentation](docs/API.md).

## Compatibility status

| Platform | Version | Java | x86_64 CI |
|---|---:|---:|---|
| Paper | 1.21.11 | 21 | Pending final validation |
| Purpur | 1.21.11 | 21 | Pending final validation |
| Spigot | 1.21.11 | 21 | Pending final validation |
| Folia | — | — | Not supported |

All six server/architecture combinations (Paper, Purpur and Spigot on x86_64 and ARM64) remain pending until the final CI matrix passes.

## Build and release

Paper API build:

    mvn -B clean verify

Spigot API compatibility build:

    mvn -B -Pspigot-api clean verify

The GitHub Actions workflow is configured to test both API profiles, compare two builds byte-for-byte, start Paper/Purpur/Spigot 1.21.11, probe Vault/PlaceholderAPI/LuckPerms, run 1,000 concurrent transfers, and verify mailbox crash recovery before and after commit. These checks remain pending final execution.

Official releases are published only from a Git tag matching the Maven revision, for example revision 1.0.0 and tag v1.0.0. See [Release procedure](RELEASE.md) and [Changelog](CHANGELOG.md).
