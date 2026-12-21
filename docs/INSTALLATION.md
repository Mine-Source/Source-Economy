# Installation

## Requirements

- Java 21.
- Paper, Spigot, or Purpur **1.21.11**.
- One Minecraft server process with a local SQLite database.
- Folia is not supported.

Vault, PlaceholderAPI, and LuckPerms are optional integrations.

## Fresh installation

1. Stop the server.
2. Download the official Source-Economy JAR from the GitHub Release.
3. Place exactly one Source-Economy JAR in the plugins folder.
4. Start the server and wait for all configured modules to enable.
5. Check the console for SQLite, migration, module, and command-collision errors.
6. Open **/eco** as an administrator and review modules, currencies, fees, taxes, and sinks.
7. Assign only the permissions needed by each staff role.

The plugin creates config.yml, messages.yml, data/economy.db, data/backups/, and data/mailbox-recovery/ under plugins/Source-Economy/.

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
