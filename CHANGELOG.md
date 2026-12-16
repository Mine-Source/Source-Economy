# Changelog

All notable Source-Economy changes are recorded here.

## [1.0.1] — 2026-12-16

### Fixed
- Relocate SQLite JDBC into the plugin namespace so the server's bundled SQLite driver cannot override the plugin's pinned driver.
- Verify the relocated JDBC class and service registration in the distributable JAR.


## [1.0.0] — 2026-12-15

Production release baseline prepared for the v1.0.0 tag.

### Added
- Multi-currency economy with BigDecimal ledger, fees, taxes, treasury, and audit records.
- Shop, custom markets, auctions, bazaar order book, NPC traders, player trades, player shops, banks, stock exchange, companies, treasury, analytics, money sinks, personal vaults, and showcases.
- Bukkit EconomyAPI, optional Vault bridge, and optional PlaceholderAPI expansion.
- SQLite WAL persistence, versioned migrations, automatic backups, and console restore.
- Durable mailbox item-operation journals and idempotent receipts for crash recovery.
- Paper, Spigot, and Purpur 1.21.11 compatibility and integration staging.
- Automated concurrent ledger stress and forced process-crash recovery tests.

### Compatibility
- Java 21.
- Paper, Spigot, and Purpur 1.21.11.
- Vault, PlaceholderAPI, and LuckPerms optional integrations.
- Folia and shared multi-server SQLite are not supported.
