# Remote SQL operational certification

## Scope and policy

Source Economy remote SQL certification runs entirely in disposable CI environments. No production database, external Minecraft server, production credential, or user-hosted server is required.

Paper 1.21.11 is downloaded and run with temporary data. MySQL 8.0.17 and MariaDB 10.8 run in disposable containers with dedicated schema-scoped application accounts. Test certificates, credentials, databases, server files, and containers are removed when jobs finish.

Cluster/Redis multi-node failover remains disabled and explicitly outside this certification scope. It is deferred to a later version and is not represented as certified.

## Completed certification coverage

### Block 1 — Audit and preparation

- [x] Audited the existing SQL integration suite, migration checks, workflows, and gaps.
- [x] Defined release gates and reused PR #44 rather than opening another PR.
- [x] Kept production credentials, main, and the published release untouched during certification.

### Block 2 — TLS certificate and identity verification

For both MySQL and MariaDB:

- [x] Trusted CA and matching endpoint identity succeed using the plugin's strict JDBC TLS settings.
- [x] Untrusted CA is rejected.
- [x] Trusted CA with a mismatched hostname is rejected.
- [x] TLS-disabled connection is rejected by the TLS-required database.
- [x] The tests use the same JDBC drivers and strict TLS modes as the plugin.

### Block 3 — Database restart and writer recovery

For both MySQL and MariaDB, using the actual serialized Source Economy writer inside Paper:

- [x] Startup migrations and a baseline economic operation complete.
- [x] The remote database is restarted while Paper remains alive.
- [x] A write interrupted by the outage fails explicitly and is not silently replayed.
- [x] A later write succeeds after the writer reconnects and revalidates the schema.
- [x] Ledger balance and operation receipt assertions prove that the interrupted write was not duplicated.
- [x] The short-unavailable interval exercises bounded reconnect backoff.

### Block 4 — Network faults and idempotency

For both MySQL and MariaDB, using a protocol-level fault proxy and the actual Paper writer:

- [x] Drop the COMMIT request before the database receives it; the interrupted call fails, and a retry applies exactly once.
- [x] Forward COMMIT but drop its acknowledgement; the client reports an uncertain failure.
- [x] Retry the same operation ID after ambiguous COMMIT; the committed receipt is detected and no second ledger transfer is applied.
- [x] Verify unique ledger rows, durable economic-operation receipts, and final balance.
- [x] No automatic write replay occurs after an uncertain commit.

### Block 5 — Load and stability

For both MySQL and MariaDB:

- [x] Run 5 batches of 1,000 concurrent transferDetailed operations through the real Paper writer.
- [x] Verify all 5,000 transfers are applied and their operation IDs are durable.
- [x] Verify total ledger value is conserved at 100.00 and the source account finishes at 50.00.
- [x] Record elapsed time and observed throughput in the Paper probe log.
- [x] The load run also exercises the scheduled integrity auditor. It exposed a MariaDB incompatibility with REGEXP_LIKE; MariaDB now uses its native binary REGEXP predicate while MySQL retains REGEXP_LIKE.

Existing Paper staging additionally covers 1,000 concurrent SQLite ledger transfers and crash recovery for committed and uncommitted mailbox item operations.

## Final CI gate

The final validated PR head must pass all relevant jobs on the exact same commit:

- MySQL 8.0.17 and MariaDB 10.8 migration/integration tests.
- TLS certificate and endpoint identity verification.
- Actual Paper writer restart recovery on both engines.
- Actual Paper writer network fault and idempotency recovery on both engines.
- Actual Paper writer 5,000-operation load on both engines.
- Paper, Purpur, and Spigot 1.21.11 compatibility on x64 and ARM runners.
- Paper staging crash recovery and concurrent ledger conservation.
- Downloaded build artifact checksum verification.

A skipped, queued, cancelled, or unexecuted check is not a pass. If a failure appears, fix it on the existing certification branch and rerun the affected workflows.

## Deferred / not certified

- Cluster/Redis multi-node operation, failover, and cross-node shared-transaction behavior.
- Production-scale long-duration soak testing on a real customer workload.
- Server-specific operational tuning for customer infrastructure.

The completed CI gate certifies the exercised isolated configurations and scenarios. It does not claim that the plugin has been deployed or soak-tested on a production network.
