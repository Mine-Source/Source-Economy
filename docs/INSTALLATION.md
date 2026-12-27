# Installation

## Requirements

- Java 21.
- Paper, Spigot, or Purpur **1.21.11**.
- SQLite is the default for one Minecraft server process. MySQL 8.0.17+ and MariaDB 10.8+ are opt-in remote providers; their real-server certification is still pending.
- Folia is not supported.

Vault, PlaceholderAPI, and LuckPerms are optional integrations.

## Fresh installation

1. Stop the server.
2. Download the official Source-Economy JAR from the GitHub Release.
3. Place exactly one Source-Economy JAR in the plugins folder.
4. Start the server and wait for all configured modules to enable.
5. Check the console for storage-provider, migration, module, and command-collision errors.
6. Open **/eco** as an administrator and review modules, currencies, fees, taxes, and sinks.
7. Assign only the permissions needed by each staff role.

The plugin creates config.yml, messages.yml, and data/mailbox-recovery/ under plugins/Source-Economy/. With SQLite it also creates data/economy.db and data/backups/. Remote MySQL/MariaDB deployments keep economy data in the configured SQL schema; local file snapshots are not available for remote providers.

## Remote SQL installation (opt-in)

1. Provision a dedicated MySQL 8.0.17+ or MariaDB 10.8+ schema and a dedicated account. Grant only the schema-scoped DDL/DML privileges required by the migration and runtime, plus sufficient metadata visibility to inspect every routine and scheduled event in that schema.
2. Configure `database.provider` as `mysql` or `mariadb`, set `database.remote.host`, `port`, `database`, `username`, `password`, and keep TLS verification enabled with a valid certificate matching the hostname.
3. Do not assume this copies an existing SQLite economy. Provider selection bootstraps the target schema; moving live balances, history, mailbox items, auctions, and module data requires a separately planned and verified export/import.
4. Start one server only for the initial schema migration. Review the migration journal and startup logs before allowing players in.
5. Do not enable `database.cluster.enabled` until the multi-node certification gate has passed. Each node must have a unique stable `database.cluster.server-id`; never share a SQLite file.

MySQL/MariaDB are implemented opt-in providers, not yet production-certified. Follow [Storage](STORAGE.md) and the [migration recovery runbook](MYSQL_MARIADB_MIGRATION_RECOVERY.md) and complete their real-server checklist before production use.

## Legacy Source Economy data

If the server has an older plugins/Source Economy directory, stop the server and preserve a full copy before the first Source-Economy startup. The plugin migrates/copies legacy data into its new data folder. Do not enable two Source Economy/Source-Economy JARs at once.

## First-start checks

- Confirm the expected server version and enabled modules.
- Confirm economy.db exists and automatic backups are enabled.
- Review the default currency, starting balance, taxes, fees, and money sinks.
- Review startup command/alias collision warnings. Use the namespaced Source-Economy command when another plugin owns the same alias.
- Leave vault.force-priority false unless Source-Economy is intentionally meant to replace another Vault provider.

## Operational rules

- Stop the server before replacing the JAR or copying database files.
- Do not use /reload, PlugMan, or hot-reload tools.
- Do not copy, move, or edit SQLite database/WAL files while the server is running.
- Do not share the SQLite database between multiple servers.
- Keep database.synchronous FULL and automatic backups enabled unless there is a deliberate reason to change them.

See [Upgrading](UPGRADING.md), [Configuration](CONFIGURATION.md), and [Compatibility](ECOSYSTEM-COMPATIBILITY.md).
