# Upgrade and migration guide

## Before every upgrade

1. Announce maintenance and stop the server cleanly.
2. Record the current JAR version and keep that JAR until the new version is accepted.
3. For SQLite, copy the complete plugins/SourceEconomy directory to a dated location outside the live plugin folder. For MySQL/MariaDB, take and verify a native engine backup of the dedicated schema.
4. Do not edit economy.db, WAL files, recovery journals, or remote SQL migration-journal rows manually.

## Install the new version

1. Remove the old Source Economy JAR; leave only one version in plugins/.
2. Copy the new JAR into plugins/.
3. Start the server and wait for migrations and modules to finish.
4. Inspect startup logs for migration failures, storage errors, module failures, and compatibility warnings.
5. Confirm the selected storage backend, configuration, and recovery/backup evidence are present.
6. Verify representative balances, shared bank balances, open auctions/orders, and mailbox contents.

Configuration and message updates merge new keys into existing YAML files without intentionally replacing operator-edited values. SQLite migrations create a local backup before schema changes. MySQL/MariaDB migrations use the durable SQL journal; take a native database backup before upgrading. When using a shared SQL schema, stop every Minecraft node and run the schema upgrade from one node only. Do not assume a provider change copies existing economy data.

## Restore

The `/eco restore` command is available only with SQLite local file backups. Run it from the server console; restore is rejected while players are online. The plugin creates a pre-restore backup and attempts rollback if restoration fails.

For MySQL/MariaDB, use the database engine's native restore procedure while all Source Economy nodes are stopped. Do not use the SQLite restore command for a remote provider.

After any restore, start one node first and verify balances, pending items, auctions, order books, schema version, and migration-journal state before allowing other nodes or players back in.

## Downgrades

Do not place an older JAR over a database migrated by a newer version. Migrations are forward-oriented. To roll back, stop the server and restore the complete pre-upgrade plugin data directory together with the matching old JAR.

## Recovery journals

Durable inventory operations use journals under data/mailbox-recovery/. Do not delete, rename, or manually edit these files. On restart/player join, the plugin reconciles uncommitted and committed operations using durable receipts. Preserve the entire plugin data folder during recovery.
