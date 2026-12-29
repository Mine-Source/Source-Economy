# MySQL/MariaDB DDL migration recovery

Status: **implemented in the opt-in providers; real-server certification is pending**. SQLite remains the default. PostgreSQL is a separate, disabled provider.

## Startup safety

MySQL/MariaDB use the dedicated `runMySqlMigrations` path; they never enter the SQLite or PostgreSQL migration runner. Before application DDL, the backend validates server product/version, selected database, InnoDB requirements, page size, row format, strict mode, and FK/CHECK enforcement. MySQL 8.0.17+ and MariaDB 10.8+ are required. The startup capability gate rejects MySQL 8.0.16 and earlier, including versions whose JDBC metadata cannot confirm the patch release. MySQL 8.0.17 is necessary because the translated CHECK expressions use explicit `CAST(... AS DOUBLE)`, which MySQL added in 8.0.17.

Changing `database.provider` does not copy or migrate existing SQLite records. The remote bootstrap creates the remote schema only; perform a separately planned and verified data export/import before switching a live economy.

One physical JDBC connection owns the full migration lifecycle. `MySqlMigrationLock` acquires `GET_LOCK` on that connection, and the same connection is used for metadata, journal transitions, DDL, inspection, and schema-version advancement. If the connection is lost, the server releases its session lock.

## Journal model

The InnoDB journal stores:

- `migration_id` and zero-based `statement_no` as the composite primary key;
- stable `statement_key` and SHA-256 `statement_hash`;
- `PENDING`, `RUNNING`, or `APPLIED` state;
- `started_at`, `completed_at`, `attempts`;
- bounded `last_error_code` and `last_error_message`.

The runner verifies the complete journal shape, InnoDB/DYNAMIC storage, binary NO PAD text collation, primary/unique indexes, nullable-field contract, statement ordinals, source keys and hashes. It rejects unknown/future versions, hash changes, gaps, impossible states, and incomplete history for already-confirmed schema versions.

Each version executes in catalog order. The journal commits `RUNNING` before a statement and `APPLIED` only after its postcondition is verified. DDL is not assumed transactional. `schema_version` advances one version at a time using a compare-and-set operation after every statement in that version is confirmed.

## Execution and recovery protocol

1. Connect and run read-only server capability checks.
2. Acquire the session migration lock on the writer connection.
3. Build and validate every version's plan before application DDL.
4. Validate the target schema and reject unknown objects or unsafe bootstrap state.
5. Create/verify `meta` and the InnoDB journal.
6. Validate historical journal rows and their fingerprints; before an upgrade, inspect every previously applied DDL object (tables, columns, indexes, triggers and constraints) and stop on schema drift.
7. For each new statement, persist `PENDING` then `RUNNING`, execute only its explicit translated SQL, inspect the exact resulting object, and persist `APPLIED`.
8. Advance `schema_version` monotonically after a complete version.
9. Release the lock; discard the physical connection if release or transaction state cannot be trusted.

### Recovery decisions

| Journal state | Catalog inspection | Action |
|---|---|---|
| no row | object absent | create journal row and execute |
| no row | object exactly matches a catalog `IF NOT EXISTS` definition | accept only after the exact inspector and bootstrap/plan guards pass; record `APPLIED` |
| `RUNNING` | object absent | re-execute only when the statement has an explicit safe recovery policy |
| `RUNNING` | object exactly matches | record `APPLIED` after exact verification |
| `RUNNING` | object partially/differently matches | stop; never drop or rewrite user data |
| `APPLIED` | object exactly matches | continue |
| `APPLIED` | object absent/different | stop as schema drift/corruption |
| any state | statement key/hash differs | stop and require operator intervention |

The current inspectors cover translated tables, added columns, indexes, triggers and dropped triggers. A same-name object with a divergent definition is a hard conflict. DML is whitelisted and retried only when its transformation is explicitly idempotent.

## DML recovery

The translator accepts only the finite data migrations in `Migrations.STEPS`. It rewrites the SQLite numeric cast, scalar `MAX`, `printf` zero fingerprint, and concatenation where required. Legacy inventory and bank-interest receipt backfills use deterministic IDs and `NOT EXISTS` guards. Unknown DML is rejected before migration execution.

## Schema translation and verification

The current source catalog contains 70 tables, 33 ALTER statements, 70 indexes, 93 trigger definitions and 10 CHECK-constraint groups. The MySQL/MariaDB translator covers the catalog's supported subset and fails closed for unsupported DDL. It verifies:

- exact table/column order, types, defaults, nullability and identity metadata;
- InnoDB, `ROW_FORMAT=DYNAMIC`, binary NO PAD collation;
- primary/unique constraints and index uniqueness, type, full columns, order and direction;
- foreign-key targets and ON DELETE/ON UPDATE actions;
- CHECK names and translated expressions;
- trigger names, target tables, timing, events and normalized bodies.

`TEXT` is mapped to bounded `VARCHAR(254)` only for key/index/FK columns and to `LONGTEXT` elsewhere. `meta.key` retains its 191-character contract. `SET DEFAULT`, table-level CHECK syntax, unsupported expressions and unknown DDL are rejected.

## Trigger translation

SQLite `UPDATE OF column_list` cannot be represented exactly because MySQL/MariaDB triggers cannot inspect the original `SET` column list. The port uses a `BEFORE UPDATE` trigger and evaluates the original invariant predicate on every update. Before creating each such trigger, the runner queries existing rows with the translated predicate and aborts if any row already violates it. Transition predicates that use `OLD` remain transition checks. This is deliberately conservative and must be validated against real MySQL and MariaDB servers before certification.

## Runtime SQL safeguards

The runtime audit covers the SQL dialect helpers and the service callsites reviewed for conflict operations, case folding, casts, concatenation, row locks, generated keys and SQLite-only syntax. MySQL/MariaDB do not use `INSERT IGNORE`. `execIgnore` performs a plain INSERT, catches only duplicate-key error 1062, extracts the violated index name, verifies that the index columns exactly match the declared conflict target, and confirms the target row with a current locking read. A duplicate on another unique index is rethrown; this avoids firing UPDATE triggers for DO NOTHING semantics. Upserts that must update use a guarded `ON DUPLICATE KEY UPDATE`, so a collision on a different unique key fails rather than updating a different row. All current upsert callsites target declared non-null primary keys. `bank_interest_runs` also has a unique `operation_id` index; its `execIgnore` path suppresses a duplicate only when the declared primary-key row exists and rethrows a collision on `operation_id` alone.

Local file backups and restore commands are available only for SQLite. Remote SQL deployments must use native MySQL/MariaDB backup and restore procedures.

## Certification still required

- [ ] Run clean-install and upgrade scenarios on MySQL 8.0.17+.
- [ ] Run clean-install and upgrade scenarios on MariaDB 10.8+.
- [ ] Interrupt DDL and DML at each journal transition and verify recovery.
- [ ] Verify trigger, CHECK, FK, collation and key behavior on both engines.
- [ ] Exercise economic operations concurrently, including conflict races and generated keys.
- [ ] Verify TLS certificate-chain and hostname validation against the actual production database endpoint.
- [x] CI validates a dedicated schema-scoped application account with no global database grants; the production DBA must still verify effective metadata visibility and exact grants on the target server.
- Deferred to a future release: cluster/Redis multi-node coordination, heartbeat, fencing and failover certification. Keep cluster disabled unless that feature is separately certified.

Automated MySQL/MariaDB integration checks run in GitHub Actions against disposable real server containers using schema-scoped application accounts. The remaining TLS/certificate, injected-outage, sustained-load and live-server checks above are still required before describing remote SQL as fully operationally certified.


### Runtime SQL compatibility hardening

The runtime audit now quotes the reserved meta key identifier through the active dialect in cluster, stock, sink, and placeholder paths. MySQL-family upsert assignments quote identifiers as well. MySQL/MariaDB GLOB translations and integrity-audit character/decimal checks use case-sensitive REGEXP_LIKE(..., 'c') rather than regex operations on binary strings. The 142-file scan was static only; real MySQL and MariaDB server validation remains the final certification step.

## Privilegios y visibilidad de metadatos

El usuario JDBC debe operar sobre un schema dedicado a Source Economy y disponer de los permisos de creación/alteración de tablas, índices, claves, constraints y triggers que requieren las migraciones, además de los permisos DML normales del plugin. También debe poder enumerar todas las rutinas almacenadas y eventos del schema mediante `information_schema.routines` y `information_schema.events`.

La visibilidad de esas vistas depende de los privilegios efectivos de MySQL/MariaDB. Una consulta sin filas no prueba la inexistencia de objetos que la cuenta no puede ver. Antes de producción, el DBA debe verificar los grants efectivos y confirmar que la cuenta puede inspeccionar todos los objetos del schema dedicado. No concedas privilegios globales amplios solo para satisfacer este requisito: limita el acceso al schema de Source Economy y valida las diferencias de privilegios en la versión del motor desplegada.

En MySQL con binary logging activo, la creación de funciones almacenadas puede exigir `SUPER` si `log_bin_trust_function_creators` está desactivado. No concedas `SUPER` al usuario del plugin: el DBA debe evaluar y, si corresponde, habilitar `log_bin_trust_function_creators=ON` a nivel de servidor. El workflow de CI configura esta variable solo en su contenedor desechable y ejecuta las migraciones con el usuario de aplicación limitado al schema.



### Runtime writer reconnection

When a writer transaction encounters a broken JDBC transport, or its rollback/commit state cannot be trusted, the physical writer connection is discarded. The operation that was interrupted is completed exceptionally and is never replayed automatically: a failed COMMIT may already have reached the server. Later queued operations may establish a fresh writer connection after re-running provider initialization, capability checks and schema verification. Reconnection uses bounded exponential backoff (1–30 seconds) while the database is unavailable. This restores service for new operations without guessing the outcome of the interrupted one; callers must use operation IDs/idempotency when deciding whether to retry a business action.

This recovery path does not replace database-side durability, backups, or the remaining injected-outage and TLS certification checks.

## Automated remote-SQL checks

The release-gate workflow now provisions a dedicated application account for each disposable MySQL/MariaDB service. The integration test does not connect as root and verifies that the account has schema-scoped privileges rather than global grants. The same run verifies strict SQL mode, InnoDB strict mode, foreign-key enforcement, fresh and repeatable migrations, invalid CHECK rejection, rollback visibility, duplicate operation-id rejection, a concurrent duplicate-key race, mailbox receipt/pending-item persistence, and a fresh connection after closing the original session.

This is a meaningful operational baseline, not a complete production certification. The CI service containers currently use TLS-disabled loopback connections; they do not certify certificate-chain or hostname validation. They also do not yet inject network loss at every migration journal boundary, restart the database during live economic traffic, or provide a sustained production-load benchmark. Keep those items as explicit pre-production checks before choosing MySQL/MariaDB as the live backend.
