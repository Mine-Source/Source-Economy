# Upgrade and migration guide

## Before every upgrade

1. Announce maintenance and stop the server cleanly.
2. Copy the complete plugins/Source-Economy directory to a dated location outside the live plugin folder.
3. If upgrading from the legacy plugin name, also preserve plugins/EconomyCore/.
4. Record the current JAR version and keep that JAR until the new version is accepted.
5. Do not edit economy.db, WAL files, or recovery journals while the server is running.

## Install the new version

1. Remove the old Source-Economy JAR; leave only one version in plugins/.
2. Copy the new JAR into plugins/.
3. Start the server and wait for migrations and modules to finish.
4. Inspect startup logs for migration failures, SQLite errors, module failures, and compatibility warnings.
5. Confirm the database, configuration, and backup directories are present.
6. Verify representative balances, shared bank balances, open auctions/orders, and mailbox contents.

Configuration and message updates merge new keys into existing YAML files without intentionally replacing operator-edited values. Database migrations are versioned and create a backup before schema changes.

## Restore

Run /eco restore <backup-file.db> from the server console. Restore is rejected while players are online. The plugin creates a pre-restore backup and attempts rollback if restoration fails.

After restore, wait for the plugin to re-enable and verify balances, pending items, auctions, and order books before allowing players back in.

## Downgrades

Do not place an older JAR over a database migrated by a newer version. Migrations are forward-oriented. To roll back, stop the server and restore the complete pre-upgrade plugin data directory together with the matching old JAR.

## Recovery journals

Durable inventory operations use journals under data/mailbox-recovery/. Do not delete, rename, or manually edit these files. On restart/player join, the plugin reconciles uncommitted and committed operations using durable receipts. Preserve the entire plugin data folder during recovery.
