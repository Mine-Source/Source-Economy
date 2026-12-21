# Source Economy — permission reference

> The preferred namespace is `sourceeconomy.*`. Static Source Economy permissions inherit their matching `economycore.*` nodes, so existing permission checks continue to work. The legacy nodes remain available for existing LuckPerms groups. Dynamic auction/player-shop limits (`economycore.ah.limit.N` and `economycore.pshop.limit.N`) remain on the legacy prefix until their runtime resolver is migrated.

Defaults below are taken from plugin.yml. A node marked true is granted to all players by Bukkit unless overridden; op is granted to operators; false is not granted automatically.

## General

| Node | Default | Purpose |
|---|---|---|
| economycore.use | true | General player features |
| economycore.admin | op | Full administration; inherits module admin nodes |
| economycore.alerts | op | Receive economy alerts |
| economycore.pay | true | Use /pay |
| economycore.trade | true | Use player trades |
| economycore.tax.exempt | false | Exempt from configured taxes |
| economycore.sinks.bypass | false | Bypass the anvil money sink |

## Module administration

All nodes below default to op and are children of economycore.admin.

| Node | Purpose |
|---|---|
| economycore.shop.admin | Administer the shop |
| economycore.market.admin | Administer markets |
| economycore.ah.admin | Administer auctions |
| economycore.bazaar.admin | Administer the bazaar |
| economycore.trader.admin | Administer NPC traders |
| economycore.bank.admin | Administer banks |
| economycore.stock.admin | Administer the stock exchange |
| economycore.company.admin | Administer companies |
| economycore.treasury.admin | Administer treasury/projects |
| economycore.analytics.admin | View/manage analytics |
| economycore.showcase.admin | Create, edit, remove showcases |
| economycore.vault.admin | Open/edit other players' vaults and unlock pages |

## Player features and limits

| Node | Default | Purpose |
|---|---|---|
| economycore.ah.sell | true | List an item in the auction house |
| economycore.company.create | true | Create a player company |
| economycore.pshop.create | true | Create a player shop |
| economycore.bank.create | true | Create a bank account |
| economycore.ah.limit.N | Not granted by default | Dynamic auction listing limit; replace N with the allowed count |
| economycore.pshop.limit.N | Not granted by default | Dynamic player-shop limit; replace N with the allowed count |
| economycore.market.* | op | Access every market regardless of its per-market permission |

## Personal vault

| Node | Default | Purpose |
|---|---|---|
| economycore.vault.use | true | Use personal vault |
| economycore.vault.admin | op | Open/edit another player's vault and unlock pages |
| economycore.vault.page.2 through economycore.vault.page.8 | false | Unlock the corresponding extra page |
| economycore.vault.page.* | false | Child wildcard granting pages 2–8 |

Each custom market may define an additional access permission in its own configuration.

## Suggested role separation

- Players: keep defaults and add only market/page/limit nodes that the server intends to grant.
- Moderators: grant only the module-specific admin nodes they need.
- Economy administrators: grant economycore.admin only to trusted staff.
- Alert operators: grant economycore.alerts without granting economy administration.
