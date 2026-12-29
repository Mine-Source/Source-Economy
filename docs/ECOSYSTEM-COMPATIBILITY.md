# Ecosystem compatibility

This table records the platform combinations targeted by automated CI. None is certified until the final workflow run for the candidate commit completes successfully.

## Minecraft servers

| Server | Minecraft | Java | Target architecture | Result |
|---|---:|---:|---|---|
| Paper | 1.21.11 | 21 | x86_64 | Pending final Phase 7 validation |
| Purpur | 1.21.11 | 21 | x86_64 | Pending final Phase 7 validation |
| Spigot | 1.21.11 | 21 | x86_64 | Pending final Phase 7 validation |
| Paper / Purpur / Spigot | 1.21.11 | 21 | ARM64 | Pending Phase 7 six-way CI matrix |
| Folia | — | — | — | Not supported |

Spigot API compilation is also run separately. Paper Adventure messaging is isolated behind runtime capability checks/reflection; Spigot uses the classic Bukkit message path.

## Optional integrations

| Integration | CI version/source | Configured probe coverage (pending) |
|---|---|---|
| Vault | 1.7.3 | Provider registration, account creation, committed deposit/withdraw, provider selection |
| PlaceholderAPI | 2.12.3 | sourceeconomy expansion resolves and re-registers after Source Economy restore |
| LuckPerms | Current stable Bukkit build from official download metadata | Plugin load and Bukkit ServicesManager API availability |

Vault is optional. By default Source Economy registers at NORMAL priority and coexists with other providers. vault.force-priority true deliberately removes competing Vault economy providers; enable it only when Source Economy should be authoritative.

LuckPerms is an optional soft dependency. Permissions use Bukkit's permission system and can be assigned by Bukkit-compatible permission managers.

## Other plugin ecosystems

- NPCs integrate through trader IDs/commands. Citizens is not a hard dependency.
- PlaceholderAPI and Vault are not required for core economy features.
- Command/alias collisions are detected from installed plugin declarations and reported at startup.
- Folia is not supported.

## Storage and topology

- SQLite is the default storage backend for a single server; final certification is pending the configured CI/staging evidence.
- MySQL/MariaDB are opt-in remote providers implemented in code (MySQL 8.0.17+, MariaDB 10.8+). Real-server installation, upgrade, recovery, TLS, concurrency and multi-node certification remain pending; do not advertise them as production-certified.
- SQL cluster coordination is implemented but remains disabled until the multi-node validation gate passes. Redis is an optional wake-up signal only; SQL remains authoritative.
- PostgreSQL remains disabled. Do not share one live SQLite database between multiple Minecraft servers.

## Configured CI coverage (execution pending)

When run, the build workflow will compile against Paper and Spigot APIs, then start Paper, Purpur, and Spigot 1.21.11. Paper staging is configured to load Vault, PlaceholderAPI, and LuckPerms and probe the Bukkit API, Vault transactions, PlaceholderAPI expansion, and recovery after plugin restore.

The staging suite is configured to perform 1,000 concurrent ledger transfers and force process termination before and after a durable item-operation commit to verify the documented refund/recovery behavior. This generic CI path exercises SQLite, not MySQL/MariaDB. The six-way server/architecture matrix (Paper, Purpur and Spigot on x86_64 and ARM64) must be green for a release. All six combinations remain pending until evidence from every matrix job is recorded.
