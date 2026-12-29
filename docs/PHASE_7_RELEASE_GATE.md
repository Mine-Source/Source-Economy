# Phase 7 — Production release gate

Status: **candidate 1.0.1 is undergoing final validation; stable publication remains blocked until the exact candidate SHA passes the release workflow and is merged into main.**

Target branch: `work/phase1-p0`  
Default branch: `main` (must remain untouched during this work)  
Release source of truth: Maven `<revision>` in `pom.xml`  
Required tag: `v<revision>`

## Implemented release protections

- The release job runs only for a `push` event whose ref begins with `refs/tags/v`. Branch pushes and manual workflow runs cannot publish.
- The build validates that the pushed tag exactly matches `v<revision>`.
- The release job requires the tagged commit to be an ancestor of `origin/main`; tags from unmerged feature branches are rejected.
- Publishing depends on successful completion of both the build job and the six-way platform matrix.
- The release job downloads the artifact produced by the validated build and verifies its SHA-256 checksum before publishing.
- The release command uses `--verify-tag`, checks the tag against the Maven revision again, and leaves an existing release unchanged.
- The JAR boundary script requires plugin resources, SQLite JDBC core classes loaded from the plugin JAR, bundled native libraries and its JDBC service registration; it rejects shaded Bukkit/server APIs, optional integration APIs, test classes and staging classes.
- The platform matrix covers Paper, Purpur and Spigot 1.21.11 on x86_64 and ARM64. Its jobs remain a release blocker until every combination reports success.

## Static review corrections in this continuation

- Tightened the MySQL version gate to reject 8.0.16; both startup capability checks now enforce the documented 8.0.17 minimum.
- Removed the unused PostgreSQL JDBC driver from the distributable dependency set while PostgreSQL remains disabled.
- Strengthened the distributable JAR guard to require SQLite core classes and native libraries.
- Corrected compatibility and README wording so configured CI checks are not presented as already executed or certified.

## Documentation aligned

- `docs/PRE-PRODUCTION.md` distinguishes the generic SQLite CI path from mandatory real-server MySQL/MariaDB certification.
- `docs/ECOSYSTEM-COMPATIBILITY.md` records the opt-in and not-yet-certified status of remote SQL and cluster mode.
- `docs/INSTALLATION.md` documents dedicated schema/account setup, TLS verification, one-node initial migration and the fact that provider selection does not import existing SQLite data.
- `docs/UPGRADING.md` distinguishes SQLite file backups/restores from native MySQL/MariaDB backup/restore and requires all nodes to stop for a shared-schema upgrade.
- `RELEASE.md` requires a reviewed commit already merged into `main` before tagging.

## Final validation gate — not executed in this implementation phase

The following must be run against the exact candidate commit/tag before any production release:

1. Paper and Spigot API Maven profiles, tests, shaded-JAR contents and reproducibility.
2. Paper, Purpur and Spigot 1.21.11 on x86_64 and ARM64 (all six matrix jobs).
3. Vault, PlaceholderAPI and LuckPerms integration and restore/re-registration probes.
4. Concurrent ledger conservation, insufficient-funds rejection, mailbox crash/recovery, SQLite backup and restore.
5. MySQL 8.0.17+ and MariaDB 10.8+ clean install, upgrades, DDL/DML journal recovery, triggers, CHECK/FK/index/collation/generated-key behavior, concurrency, TLS and least-privilege metadata access.
6. If cluster mode is intended for release: at least two SQL-backed nodes, duplicate identity, heartbeat loss, leases, fencing, outbox recovery, node restart and Redis interruption.
7. Verify the final downloaded JAR and SHA-256 from the GitHub Release, plus rollback procedure and release notes.

No build, test, simulation, CI run, database connection or Minecraft server test was performed while preparing this phase, by explicit project instruction. Do not describe this candidate as certified until all applicable final gates pass.

## Release candidate audit

- The former SQLite-isolation PR #33 targets the obsolete `com.economycore` package tree and is not safe to merge as-is. Its underlying classloader-isolation fix has been reimplemented against the current `com.minesource.economy` code and is covered by the JAR-content and runtime code-source checks.
- PR #34 depends on a shared Source-Core workflow/action, which violates the standalone-plugin policy in `docs/PLUGIN-INDEPENDENCE.md`; it is not part of this release.
- Adventure 5.x updates are not accepted for the Minecraft 1.21.11 target until runtime compatibility with the server-provided Adventure 4.x API is demonstrated. The Paper API update to the 26.3 line is outside this release's supported Minecraft target.
- Maven Surefire 3.7.0 is included as a test-only tooling update and must pass the candidate's full validation workflow.
- SQL multi-node clustering and Redis failover remain disabled and uncertified; they are explicitly excluded from the production support claim.
