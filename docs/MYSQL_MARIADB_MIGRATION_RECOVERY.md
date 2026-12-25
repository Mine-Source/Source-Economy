# MySQL/MariaDB DDL migration recovery contract

Status: design contract only. This document does not enable either provider and is not evidence of runtime validation.

## Non-negotiable startup rule

MySQL and MariaDB remain rejected by `Migrations.runMigrations` until the DDL catalog, journal, schema verifier, and runtime SQL audit are implemented for both engines. Never route these engines through the SQLite or PostgreSQL migration runner. Never run DDL merely because a migration version is absent from `meta`.

## Why a transaction is not a recovery boundary

MySQL-family DDL can cause implicit commits. A JDBC rollback cannot reliably undo a completed `CREATE`, `ALTER`, index, or trigger statement. Therefore a migration version must be represented as an ordered sequence of individually journaled statements, not as one transaction assumed to be atomic.

## Journal model

The implementation must create a dedicated journal table before any application DDL. Required logical fields:

- `migration_id`: stable version identifier, primary key.
- `statement_no`: zero-based ordinal, part of the primary key.
- `statement_key`: stable deterministic key derived from the catalog entry; never derived from mutable SQL whitespace alone.
- `statement_hash`: SHA-256 of the canonical statement payload.
- `state`: `PENDING`, `RUNNING`, or `APPLIED`.
- `started_at`, `completed_at`: UTC epoch milliseconds.
- `attempts`: monotonically increasing attempt count.
- `last_error_code`, `last_error_message`: bounded diagnostic fields.

The journal must use InnoDB. Journal DML is committed independently before and after each DDL statement. A journal row with a different hash from the shipped catalog is a hard stop; it must never be silently rewritten or skipped.

## Required execution protocol

1. Open one physical JDBC connection and establish strict SQL mode, UTC session time zone, required charset/collation, and engine-specific safety settings.
2. Acquire `MySqlMigrationLock` on that exact connection. Do not return the connection to a pool while the lock is held.
3. Verify server product/version and all preflight requirements. Reject unknown products and unsupported versions.
4. Create/verify the journal table using an idempotent bootstrap statement. Verify its engine and required unique key before proceeding.
5. Read the catalog version and journal rows. Reject unknown future versions, duplicate ordinals, missing prior ordinals, hash mismatches, and impossible state transitions.
6. For each statement in catalog order, durably write `RUNNING` and increment attempts; commit that journal update.
7. Execute exactly one DDL statement. Do not batch DDL statements.
8. Inspect the resulting catalog object and compare it with the expected definition before marking the journal row `APPLIED`.
9. Durably write `APPLIED` and completion time; commit the journal update.
10. Only after every statement and object verification for a migration succeeds, advance the schema version. The version update must be monotonic and must not skip a migration.
11. Release the session lock in a `finally` path. If release cannot be confirmed, discard/close the physical connection and fail startup.

## Crash recovery matrix

| Observed journal state | Catalog inspection | Required action |
|---|---|---|
| no row | object absent | create PENDING/RUNNING and execute |
| no row | object already exactly matches | stop: unjournaled DDL is ambiguous; require explicit recovery policy |
| RUNNING | object absent | retry only if the statement is proven idempotent, otherwise stop |
| RUNNING | object exactly matches | record APPLIED after full verification |
| RUNNING | object partially/differently matches | stop; never auto-drop or rewrite user data |
| APPLIED | object exactly matches | continue |
| APPLIED | object absent/different | stop as schema drift/corruption |
| any state | statement hash differs | stop and require operator intervention |

A retry must not be based only on an error string such as “already exists”. It must compare the full object definition, including columns, nullability, defaults, indexes, constraints, trigger events, trigger body, and referenced tables.

## DDL catalog requirements

The catalog must preserve the historical migration order and explicitly cover all current source definitions: 70 tables, 33 ALTER statements, 70 indexes, 93 triggers, and 10 CHECK-constraint groups. It must represent each object as structured metadata as well as executable engine-specific SQL. The catalog must distinguish initial installation from upgrades and include a stable statement key for every operation.

SQLite partial unique indexes currently use `IS NOT NULL` predicates. MySQL/MariaDB may use nullable UNIQUE keys only where that produces exactly the same multi-NULL behavior and the indexed expression/collation is equivalent. Do not replace partial uniqueness with a prefix index or a generated-column workaround unless the verifier proves exact equivalence for the complete domain.

## Trigger translation requirements

The current SQLite trigger inventory includes `BEFORE` validation triggers, `UPDATE OF` column lists, conditional predicates, subqueries, and abort behavior. MySQL/MariaDB translation must preserve:

- event and timing;
- exact table and updated-column scope;
- row-level semantics;
- NULL behavior and predicate truth tables;
- abort behavior through a deliberate SQLSTATE/condition;
- parent/child existence checks and FK action semantics.

MySQL/MariaDB do not support SQLite's `UPDATE OF column_list` trigger syntax. The translation must generate a safe conditional guard based on OLD/NEW values or a supported engine-specific mechanism, and must prove equivalence for NULL transitions. It must not simply create an UPDATE trigger that fires for every column and assume this is equivalent.

## Runtime SQL gate

DDL completion is insufficient. Before provider activation, audit every production SQL call site for:

- conflict-target differences in `ON DUPLICATE KEY UPDATE`;
- UPDATE-trigger side effects on duplicate-key no-op inserts;
- `INSERT IGNORE` coercion/suppression differences;
- generated-key retrieval and batch behavior;
- case/accent/trailing-space collation semantics;
- signed/unsigned and integer-width behavior;
- timestamp precision and timezone;
- locking reads, deadlocks, and transaction isolation;
- FK/CHECK enforcement and cascade/restrict behavior.

Any call site whose conflict can be triggered by a different UNIQUE key must use a different implementation, not the generic MySQL upsert helper.

## Provider activation checklist

Activation is forbidden until all are true:

- [ ] Separate, versioned MySQL and MariaDB DDL catalogs exist.
- [ ] All historical migration steps have deterministic journal keys and hashes.
- [ ] Journal recovery behavior is implemented for every DDL statement category.
- [ ] Session lock is integrated around the entire migration lifecycle on the same physical connection.
- [ ] Post-migration verifier checks exact schema objects and trigger definitions.
- [ ] Runtime SQL audit is closed with explicit per-call-site decisions.
- [ ] MySQL and MariaDB server-version/preflight checks fail closed.
- [ ] Independent real-server validation has been authorized and completed.
- [ ] Provider selection is enabled only after all preceding gates pass.

Until then SQLite remains the only enabled provider; PostgreSQL remains separately gated and must not be conflated with this work.
