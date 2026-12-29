# Changelog

All notable Source Economy changes are recorded here.

## [1.0.2] — 2026-12-29

### Performance
- Batch Bazaar product summaries: load asks, bids, and latest trades in bounded batches instead of issuing three queries per product.
- Add the `(product,id)` index for latest-trade lookups and verify the SQLite query plan uses it.

### Validation
- Re-run the full main validation workflow after both Bazaar changes: Paper, Purpur, and Spigot 1.21.11 on x86_64 and ARM64, plus MySQL 8.0.17 and MariaDB 10.8 integration.
- The local SQLite latest-trade microbenchmark is synthetic and is not an end-to-end server performance guarantee.
- SQL multi-node clustering and Redis failover remain disabled and uncertified.


## [1.0.1] — 2026-12-29

### Fixed
- Load SQLite through a dedicated child-first classloader for the original `org.sqlite` namespace, verify its code source is the Source Economy JAR, and retain that loader across plugin re-enable so JNI libraries are not loaded twice.
- Verify the original SQLite JDBC service metadata and native libraries remain packaged unchanged.
- Reject MySQL 8.0.16 and older; the remote provider consistently enforces the documented MySQL 8.0.17 minimum.

### Validation scope
- Paper, Purpur and Spigot 1.21.11 runtime smoke tests and x86_64/ARM64 CI matrix.
- MySQL 8.0.17 and MariaDB 10.8 integration tests.
- SQLite ledger/mailbox crash-recovery staging.
- SQL multi-node cluster and Redis failover remain disabled and uncertified.

## [1.0.0] — 2026-12-15

Production release baseline prepared for the v1.0.0 tag.

### Added
- Multi-currency economy with BigDecimal ledger, fees, taxes, treasury, and audit records.
- Shop, custom markets, auctions, bazaar order book, NPC traders, player trades, player shops, banks, stock exchange, companies, treasury, analytics, money sinks, personal vaults, and showcases.
- Bukkit SourceEconomyAPI, optional Vault bridge, and optional PlaceholderAPI expansion.
- SQLite WAL persistence, versioned migrations, automatic backups, and console restore.
- Durable mailbox item-operation journals and idempotent receipts for crash recovery.
- Paper, Spigot, and Purpur 1.21.11 compatibility and integration staging.
- Automated concurrent ledger stress and forced process-crash recovery tests.

### Compatibility
- Java 21.
- Paper, Spigot, and Purpur 1.21.11.
- Vault, PlaceholderAPI, and LuckPerms optional integrations.
- Folia and shared multi-server SQLite are not supported.
