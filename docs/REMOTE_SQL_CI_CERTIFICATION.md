# Remote SQL certification in isolated CI

## Policy

Source Economy remote SQL certification is performed entirely in disposable environments created by the repository's CI workflow. No production database, external Minecraft server, production credential, or user-hosted server is required.

The Paper server used for runtime validation is downloaded during the workflow, run offline/isolated with temporary data, and destroyed when the job exits. MySQL and MariaDB use disposable containers and dedicated schema-scoped accounts. Cluster/Redis remains disabled and outside this certification scope.

## Existing verified baseline

The current PR #44 workflow already passes on its head SHA and covers:

- MySQL 8.0.17 and MariaDB 10.8 clean/repeatable migrations.
- Dedicated schema-scoped application users and absence of global grants.
- Strict SQL mode, InnoDB strict mode, foreign-key enforcement and CHECK rejection.
- Rollback visibility, duplicate operation IDs and concurrent duplicate-key races.
- Mailbox receipt/pending-item persistence and fresh JDBC sessions.
- Paper, Purpur and Spigot 1.21.11 smoke tests on x64 and ARM runners.
- Paper staging crash tests for item-operation recovery and 1,000 concurrent ledger transfers.

This baseline does not yet prove TLS certificate validation or recovery of the actual serialized Db writer after a remote database restart.

## Three-block execution gate

### Block 1 — Audit and preparation

- [x] Inspect existing SQL integration tests and workflow jobs.
- [x] Record exact baseline coverage and uncovered cases.
- [x] Keep all credentials disposable and outside repository secrets.
- [x] Define pass/fail gates for TLS and restart recovery.
- [x] Reuse PR #44 and its existing CI branch; do not change main or publish a release.

### Block 2 — TLS certificate verification

For each supported engine (MySQL and MariaDB), the CI job must generate a temporary CA and server certificate with a SAN for the test endpoint, start a disposable database requiring TLS, and run positive and negative checks:

- [ ] Trusted CA + matching hostname/IP succeeds with full identity verification.
- [ ] Untrusted CA is rejected.
- [ ] Trusted CA + mismatched hostname is rejected.
- [ ] TLS-disabled connection is rejected by the TLS-required server.
- [ ] The tests use the same JDBC drivers and strict TLS modes as the plugin.

The test certificates and truststores are generated inside the job and removed at job completion.

### Block 3 — Database restart and writer recovery

For both MySQL and MariaDB, CI must:

- [ ] Start an isolated Paper 1.21.11 server with Source Economy configured for the disposable remote database.
- [ ] Complete startup migrations and a baseline economic operation.
- [ ] Restart the database container while the Paper process remains running.
- [ ] Confirm the operation interrupted by a broken transport fails explicitly and is not replayed.
- [ ] Confirm a later operation succeeds after the writer reconnects and revalidates the schema.
- [ ] Verify ledger balances and operation IDs to prove no duplicate or silent loss.
- [ ] Repeat with a short database-unavailable interval to exercise bounded reconnect backoff.

The test must assert Source Economy's actual Db writer behavior; a standalone JDBC reconnect or a new connection opened by a test helper is not sufficient.

## Release gate

A block is complete only when its automated jobs pass on the exact PR head SHA and their logs are inspectable. A skipped or unexecuted check is not a pass. Fix failures and rerun the affected jobs before proceeding.

After these three blocks, continue with injected network faults and sustained-load testing. The final certification will still be an isolated CI certification, not a claim that the plugin has been exercised against a production installation.
