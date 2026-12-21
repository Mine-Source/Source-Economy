# Source Economy permissions

All permissions use the `sourceeconomy.*` namespace. No legacy permission aliases are provided.

Defaults: `true` is granted to all players by Bukkit unless overridden; `op` is granted to operators; `false` is not granted automatically.

## General

| Node | Default | Purpose |
|---|---|---|
| sourceeconomy.use | true | Use player features |
| sourceeconomy.admin | op | Full administration |
| sourceeconomy.alerts | op | Receive economy alerts |
| sourceeconomy.pay | true | Use /pay |
| sourceeconomy.trade | true | Use player trades |
| sourceeconomy.tax.exempt | false | Exempt from taxes |
| sourceeconomy.sinks.bypass | false | Bypass the anvil money sink |

## Module administration

The following nodes default to `op` and are children of `sourceeconomy.admin`.

| Node | Purpose |
|---|---|
| sourceeconomy.shop.admin | Administer the shop |
| sourceeconomy.market.admin | Administer markets |
| sourceeconomy.ah.admin | Administer auctions |
| sourceeconomy.bazaar.admin | Administer the bazaar |
| sourceeconomy.trader.admin | Administer NPC traders |
| sourceeconomy.bank.admin | Administer banks |
| sourceeconomy.stock.admin | Administer the stock exchange |
| sourceeconomy.company.admin | Administer companies |
| sourceeconomy.treasury.admin | Administer treasury and projects |
| sourceeconomy.analytics.admin | View/manage analytics |
| sourceeconomy.showcase.admin | Create, edit and remove showcases |
| sourceeconomy.vault.admin | Manage other players' vaults |

## Player features and limits

| Node | Default | Purpose |
|---|---|---|
| sourceeconomy.ah.sell | true | List an item in the auction house |
| sourceeconomy.company.create | true | Create a company |
| sourceeconomy.pshop.create | true | Create a player shop |
| sourceeconomy.bank.create | true | Create a bank account |
| sourceeconomy.ah.limit.N | Not granted by default | Maximum auction listings; replace N with the allowed count |
| sourceeconomy.pshop.limit.N | Not granted by default | Maximum player shops; replace N with the allowed count |
| sourceeconomy.market.* | op | Access every market regardless of its per-market permission |

## Personal vault

| Node | Default | Purpose |
|---|---|---|
| sourceeconomy.vault.use | true | Use personal vault |
| sourceeconomy.vault.admin | op | Open/edit other players' vaults |
| sourceeconomy.vault.page.2 through sourceeconomy.vault.page.8 | false | Unlock the corresponding extra page |
| sourceeconomy.vault.page.* | false | Grant pages 2–8 |

Each custom market may define an additional access permission in its configuration.
