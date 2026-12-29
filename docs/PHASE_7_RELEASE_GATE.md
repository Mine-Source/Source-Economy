# Phase 7 — Production release gate

Status: **v1.0.1 was published successfully from main commit `8ece4b099cddf5ccea307fae203ad81e6e668c60` after the complete applicable CI matrix passed.** The release does not certify SQL multi-node clustering, Redis failover, or full remote-SQL production operations.

Target branch: `work/phase1-p0`  
Default branch: `main` (integration occurs only through the audited release-candidate PR)  
Release source of truth: Maven `<revision>` in `pom.xml`  
Required tag: `v<revision>`

## Implemented release protections

- The tag-triggered Build & Release job publishes only from a `refs/tags/v*` push and verifies the tag is an ancestor of `main`.
- The separate `publish-release.yml` workflow publishes only after a successful Build & Release workflow on `main` whose squash-merge commit message explicitly contains `[release]`; it downloads the artifact from that exact run and verifies its checksum before creating the tag/release.
- The build validates that the pushed tag exactly matches `v<revision>`.
- The release job requires the tagged commit to be an ancestor of `origin/main`; tags from unmerged feature branches are rejected.
- Publishing depends on successful completion of both the build job and the six-way platform matrix.
- The release job downloads the artifact produced by the validated build and verifies its SHA-256 checksum before publishing.
- The release command uses `--verify-tag`, checks the tag against the Maven revision again, and leaves an existing release unchanged.
- The JAR boundary script requires the original SQLite JDBC classes, bundled native libraries and JDBC service registration; the Paper/Spigot staging probes verify the driver is loaded from this plugin JAR through a dedicated child-first classloader even when another plugin exposes a conflicting `org.sqlite.JDBC`. It also rejects shaded Bukkit/server APIs, optional integration APIs, test classes and staging classes.
- The platform matrix covers Paper, Purpur and Spigot 1.21.11 on x86_64 and ARM64. Its jobs remain a release blocker until every combination reports success.

## Static review corrections in this continuation

- Tightened the MySQL version gate to reject 8.0.16; both startup capability checks now enforce the documented 8.0.17 minimum.
- Removed the unused PostgreSQL JDBC driver from the distributable dependency set while PostgreSQL remains disabled.
- Isolated SQLite's original JNI-bound package with a dedicated child-first classloader; verified its code source and retained the loader across plugin re-enable to avoid duplicate native-library loading.
- Corrected compatibility and README wording so configured CI checks are not presented as already executed or certified.

## Documentation aligned

- `docs/PRE-PRODUCTION.md` distinguishes the generic SQLite CI path from mandatory real-server MySQL/MariaDB certification.
- `docs/ECOSYSTEM-COMPATIBILITY.md` records the opt-in and not-yet-certified status of remote SQL and cluster mode.
- `docs/INSTALLATION.md` documents dedicated schema/account setup, TLS verification, one-node initial migration and the fact that provider selection does not import existing SQLite data.
- `docs/UPGRADING.md` distinguishes SQLite file backups/restores from native MySQL/MariaDB backup/restore and requires all nodes to stop for a shared-schema upgrade.
- `RELEASE.md` documents the release-marked PR merge path and the manual tag fallback; both require the exact validated commit and artifact.

## Final validation gate

The following applicable gates passed for v1.0.1 on the exact release commit. Remote SQL operational certification and multi-node cluster certification remain separate gates:

1. Paper and Spigot API Maven profiles, tests, shaded-JAR contents and reproducibility.
2. Paper, Purpur and Spigot 1.21.11 on x86_64 and ARM64 (all six matrix jobs).
3. Vault, PlaceholderAPI and LuckPerms integration and restore/re-registration probes.
4. Concurrent ledger conservation, insufficient-funds rejection, mailbox crash/recovery, SQLite backup and restore.
5. MySQL 8.0.17+ and MariaDB 10.8+ clean install, upgrades, DDL/DML journal recovery, triggers, CHECK/FK/index/collation/generated-key behavior, concurrency, TLS and least-privilege metadata access.
6. If cluster mode is intended for release: at least two SQL-backed nodes, duplicate identity, heartbeat loss, leases, fencing, outbox recovery, node restart and Redis interruption.
7. Verify the final downloaded JAR and SHA-256 from the GitHub Release, plus rollback procedure and release notes.

The SQL multi-node cluster/Redis tests remain excluded and uncertified. Do not claim support for those modes. The v1.0.1 release is published; any future enablement of these capabilities requires a separate validated release.

## Release candidate audit

- The former SQLite-isolation PR #33 targets the obsolete `com.economycore` package tree and is not safe to merge as-is. Its isolation goal has been reimplemented against the current `com.minesource.economy` code with a dedicated child-first loader for `org.sqlite`, preserving native JNI names and retaining the loader across plugin re-enable. A deliberate conflicting `org.sqlite.JDBC` fixture verifies the isolation.
- PR #34 depends on a shared Source-Core workflow/action, which violates the standalone-plugin policy in `docs/PLUGIN-INDEPENDENCE.md`; it is not part of this release.
- Adventure 5.x updates are not accepted for the Minecraft 1.21.11 target until runtime compatibility with the server-provided Adventure 4.x API is demonstrated. The Paper API update to the 26.3 line is outside this release's supported Minecraft target.
- Maven Surefire 3.7.0 is included as a test-only tooling update and must pass the candidate's full validation workflow.
- SQL multi-node clustering and Redis failover remain uncertified and are explicitly excluded from the production support claim.
