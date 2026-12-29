# Ecosystem compatibility

This table records the platform combinations validated by the Source Economy v1.0.1 release workflow on commit `8ece4b099cddf5ccea307fae203ad81e6e668c60`. This is automated staging evidence, not a guarantee for every server configuration or third-party plugin.

## Minecraft servers

| Server | Minecraft | Java | Target architecture | Result |
|---|---:|---:|---|---|
| Paper | 1.21.11 | 21 | x86_64 | Passed v1.0.1 CI staging |
| Purpur | 1.21.11 | 21 | x86_64 | Passed v1.0.1 CI staging |
| Spigot | 1.21.11 | 21 | x86_64 | Passed v1.0.1 CI staging, including conflicting SQLite driver probe |
| Paper / Purpur / Spigot | 1.21.11 | 21 | ARM64 | Passed v1.0.1 six-way CI matrix |
| Folia | — | — | — | Not supported |

Spigot API compilation is also run separately. Paper Adventure messaging is isolated behind runtime capability checks/reflection; Spigot uses the classic Bukkit message path.

## Optional integrations

| Integration | CI version/source | v1.0.1 evidence |
|---|---|---|
| Vault | 1.7.3 | Passed Paper integration probe and restore/re-registration |
| PlaceholderAPI | 2.12.3 | Passed Paper expansion and restore/re-registration probe |
| LuckPerms | Current stable Bukkit build from official download metadata | Passed Paper plugin/service availability and restore probe |

Vault is optional. By default Source Economy registers at NORMAL priority and coexists with other providers. vault.force-priority true deliberately removes competing Vault economy providers; enable it only when Source Economy should be authoritative.

LuckPerms is an optional soft dependency. Permissions use Bukkit's permission system and can be assigned by Bukkit-compatible permission managers.

## Other plugin ecosystems

- NPCs integrate through trader IDs/commands. Citizens is not a hard dependency.
- PlaceholderAPI and Vault are not required for core economy features.
- Command/alias collisions are detected from installed plugin declarations and reported at startup.
- Folia is not supported.

## Storage and topology

- SQLite is the supported/default storage backend for a single server; v1.0.1 CI staging passed backup/restore and crash-recovery checks.
- MySQL/MariaDB are opt-in remote providers implemented in code (MySQL 8.0.17+, MariaDB 10.8+). The v1.0.1 workflow passed migration/integration tests against these engine versions. Full operational certification (TLS, least-privilege, exhaustive upgrade/recovery and sustained production load) remains pending; do not advertise them as fully production-certified.
- SQL cluster coordination is implemented but remains disabled until the multi-node validation gate passes. Redis is an optional wake-up signal only; SQL remains authoritative.
- PostgreSQL remains disabled. Do not share one live SQLite database between multiple Minecraft servers.

## Executed CI coverage for v1.0.1

The v1.0.1 build compiled against Paper and Spigot APIs, started Paper, Purpur, and Spigot 1.21.11, and ran the Paper probes for Vault, PlaceholderAPI, LuckPerms, Bukkit API, transactions, and recovery after plugin restore.

The v1.0.1 staging suite passed 1,000 concurrent ledger transfers and forced process termination before and after a durable item-operation commit, verifying refund/recovery behavior. This staging path exercises SQLite; it does not certify remote SQL clustering. The six-way Paper/Purpur/Spigot × x86_64/ARM64 matrix passed.
