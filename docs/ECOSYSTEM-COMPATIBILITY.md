# Ecosystem compatibility

This table records combinations exercised by automated CI. It is limited to versions actually tested and is not a promise that every future Minecraft patch is compatible.

## Minecraft servers

| Server | Minecraft | Java | Architecture tested | Result |
|---|---:|---:|---|---|
| Paper | 1.21.11 | 21 | x86_64 | Pass: startup, modules, integration probe, backup/restore |
| Purpur | 1.21.11 | 21 | x86_64 | Pass: startup, modules, backup/restore |
| Spigot | 1.21.11 | 21 | x86_64 | Pass: runtime startup and backup/restore |
| Paper / Purpur / Spigot | 1.21.11 | 21 | ARM64 | Pending Phase 7 six-way CI matrix |
| Folia | — | — | — | Not supported |

Spigot API compilation is also run separately. Paper Adventure messaging is isolated behind runtime capability checks/reflection; Spigot uses the classic Bukkit message path.

## Optional integrations

| Integration | CI version/source | Verified behavior |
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

- SQLite is the default and currently certified storage backend.
- MySQL/MariaDB are opt-in remote providers implemented in code (MySQL 8.0.17+, MariaDB 10.8+); installation, upgrade, recovery and multi-node certification against real servers remain pending.
- PostgreSQL remains disabled. Do not share one live SQLite database between multiple Minecraft servers.

## CI coverage

The build workflow compiles against Paper and Spigot APIs, then starts Paper, Purpur, and Spigot 1.21.11. Paper staging also loads Vault, PlaceholderAPI, and LuckPerms and probes the Bukkit API, Vault transactions, PlaceholderAPI expansion, and recovery after plugin restore.

The staging suite performs 1,000 concurrent ledger transfers and forces process termination before and after a durable item-operation commit to verify exactly-once refund/recovery behavior.
