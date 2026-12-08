# Source-Economy

Plugin de economía avanzada para **Paper 1.21.11+** (Java 21). Un solo JAR, sin NMS, sin panel web: **todo se administra dentro del juego** con menús (`/eco`).

Incluye: economía multimoneda, tienda, mercados personalizados, casa de subastas, bazaar, comerciantes para NPCs, intercambio entre jugadores, tiendas de jugadores, banco, bolsa de valores, empresas, tesorería e impuestos, y analítica. Se integra con **Vault** (opcional).

---

## Índice
1. [Instalación](#instalación)
2. [Conceptos básicos](#conceptos-básicos)
3. [Módulos](#módulos)
   - [Novedades Source-Economy](#novedades-source-economy)
4. [Comandos](#comandos)
5. [Permisos](#permisos)
6. [Configuración](#configuración)
7. [Integración con Vault y API](#integración-con-vault-y-api)
8. [Integración con NPCs](#integración-con-npcs)
9. [Datos, backups y seguridad](#datos-backups-y-seguridad)
10. [Compilar y publicar](#compilar-y-publicar)

---

## Instalación
1. Pon `Source-Economy-<versión>.jar` en `plugins/`.
2. Reinicia el servidor. Se crean `config.yml`, `messages.yml` y la base de datos en `plugins/Source-Economy/data/economy.db`.
3. Entra y escribe `/eco`. Si tienes `economycore.admin` verás el centro administrativo con un botón por cada módulo.

Al actualizar el JAR, **tus datos y tu configuración se conservan**: las claves nuevas se añaden solas a `config.yml` y `messages.yml` sin pisar tus valores, y la base de datos se migra con backup previo.

Requisitos: Paper 1.21.11+, Java 21. El controlador SQLite JDBC se incluye dentro del JAR de Source-Economy; no necesitas instalarlo por separado. Vault y PlaceholderAPI son opcionales. SQLite usa WAL y `synchronous: FULL` por defecto para priorizar la durabilidad de los saldos.

---

## Conceptos básicos

**Monedas.** Puedes crear las que quieras (`/eco` → Monedas). Cada una tiene id, nombre, símbolo, decimales, saldo inicial y si se puede transferir entre jugadores. Hay una moneda por defecto (`economy.default-currency`).

**Cuentas.** El dinero pertenece a una cuenta: jugador, cuenta de banco, empresa, tesorería, sistema o depósito en garantía (escrow). Solo la cuenta del sistema puede quedar en negativo; el resto nunca baja de cero.

**Dinero seguro.** Se usa `BigDecimal` en todo. Cada operación es una transacción atómica de base de datos: o se aplica entera o no se aplica nada.

**Comisiones e impuestos.** Muchas operaciones (ventas, subastas, bazaar, bolsa, tiendas de jugadores, transferencias) cobran una comisión y/o un impuesto progresivo. Todo lo cobrado va a la **tesorería**.

**Buzón (`/mailbox`).** Cuando una operación debe entregar un objeto, lo registra en el buzón dentro de la misma transacción de base de datos que el movimiento de dinero. El jugador lo reclama cuando tiene espacio. La escritura en SQLite es transaccional; la entrega física al inventario de Bukkit ocurre después y no puede formar parte de la misma transacción atómica. Por eso, ante un cierre abrupto exactamente durante la entrega, revisa el inventario y el buzón antes de reintentar una recuperación.

**Menús.** Todos los menús tienen paginación, búsqueda (cuando aplica), botón de volver y cerrar, y confirmación en acciones destructivas. Los valores se editan escribiendo en el chat (se puede cancelar).

---

## Módulos

Cada módulo se puede activar o desactivar en `config.yml` → `modules`. Si falla un módulo opcional al iniciar, Source-Economy cancela sus tareas, libera sus listeners y deja sus comandos en estado desactivado sin apagar los demás módulos. Si falla el módulo económico principal o no se puede limpiar un módulo fallido, el plugin se desactiva para proteger la integridad de los saldos.

### Economía
- Saldos por moneda, `/balance`, `/pay`, `/baltop`.
- Comisión de transferencia (`economy.transfer-fee-percent`) y mínimo (`economy.min-transfer`).
- Historial de transacciones por jugador y global, y registro de auditoría de acciones administrativas.
- Administración de jugadores: dar, quitar, establecer saldos (`/eco give|take|set`).
- **Impuestos progresivos** por tramos y tipo (ventas, ingresos, transferencias, patrimonio), con **exenciones** por jugador.

### Tienda (`/shop`, `/sellall`)
- Categorías, compra y venta de objetos con precios, stock, descuentos y límites.
- `/sellall` vende todo lo vendible del inventario de una vez.
- La tienda es un mercado especial; se edita desde `/eco` → Tienda.

### Mercados personalizados (`/markets`)
- Crea todos los mercados que quieras. Cada uno tiene: productos, categorías, moneda propia, impuesto, comisión, permiso de acceso, **horario** (días y horas, con zona horaria `markets.timezone`) y **rotación** automática de productos (tamaño e intervalo).
- Precios de compra/venta, stock y límites por producto.

### Casa de subastas (`/ah`)
- **BIN** (compra inmediata) y **subastas** con pujas.
- `/ah sell <precio> [horas] [bin|auction]` vende el objeto de tu mano.
- Filtros por tipo y búsqueda, **favoritos**, comisión y tarifa de publicación.
- **Anti-sniping**: una puja en los últimos segundos alarga la subasta (hasta un máximo de extensiones).
- Límite de publicaciones configurable y por permiso (`economycore.ah.limit.N`).
- Lo ganado, lo vendido y los objetos no vendidos se reclaman desde el menú.

### Bazaar (`/bazaar`)
- Mercado de **órdenes de compra y de venta** con libro de órdenes por producto.
- Prioridad precio-tiempo, **ejecución parcial y automática**, órdenes de mercado y límite.
- El dinero de una orden de compra queda **reservado** (escrow) y se devuelve si cancelas.
- Comisión configurable y máximo de órdenes por jugador.

### Comerciantes (`/trader`)
- **Ventana nativa de aldeano** para los trueques de objeto por objeto (hasta dos objetos de costo). El cliente rellena los ingredientes al elegir un trato, y al sacar el resultado se ejecuta la transacción real con sus límites.
- **Menú propio** para los tratos con dinero o comandos de recompensa, que la ventana de aldeano no puede mostrar. Cada coste indica con ✔/✖ si lo cumples.
- Interfaz por comerciante: **Automático** (aldeano si todas las ofertas son de objetos, menú si no), **Ventana de aldeano** (solo objetos) o **Menú** (todo). Se cambia en el editor y se puede forzar con `/trader open <id> [jugador] <villager|menu>`.
- **Editor visual de ofertas** (`/eco` → Comerciantes → clic derecho → Ofertas): toma un objeto con el cursor y haz clic en la ranura de costo 1, costo 2 o resultado. Clic izq/der cambia la cantidad (shift: 16) y shift + clic der la quita.
- Opciones por oferta: costo y pago en dinero, moneda, usos por jugador, stock global, espera entre usos, permiso, comandos de recompensa (consola, `%player%`, varios separados por `||`) y activar/desactivar.
- Lista de ofertas: clic izq editar, clic der duplicar, shift izq / der subir / bajar.
- Se vinculan a **NPCs de otros plugins** mediante un identificador. No crea NPCs ni depende de Citizens. Ver [Integración con NPCs](#integración-con-npcs).

### Intercambio entre jugadores (`/trade <jugador>`)
- GUI bilateral: cada jugador ofrece objetos y dinero.
- Flujo: **ofertas → aceptan ambos → bloqueo de ofertas → confirmación final**. Cualquier cambio reinicia las aceptaciones.
- Retardo anti-error antes de confirmar, distancia máxima opcional, cancelación, cancelación automática por inactividad o desconexión, e historial (`/trade history`).
- Antes de ejecutar se vuelven a verificar las ofertas y los fondos; el movimiento de dinero y la creación de las entregas pendientes sí se confirman en una transacción SQLite. La retirada de objetos del inventario de Minecraft es una operación separada.

### Tiendas de jugadores (`/pshop`)
- Cada jugador crea sus tiendas (coste y límite configurables y por permiso `economycore.pshop.limit.N`).
- Productos con precio y stock, comisión para el servidor, y retirada de stock y ganancias.

### Banco (`/bank`)
- Cuentas **personales y compartidas** (con miembros), depósitos, retiros y transferencias.
- **Intereses** periódicos con tasas separadas para cuentas personales y compartidas, tope de saldo con interés y origen del dinero configurable (`bank.interest.source`).

### Bolsa de valores (`/stocks`)
- Las empresas cotizan con su ticker. Compra y venta con **órdenes** (de mercado y límite) y libro de órdenes.
- **IPO**: una empresa vende acciones nuevas a un precio fijado hasta agotarlas.
- El precio se mueve con la **oferta y la demanda** (desequilibrio del libro) con límites de variación por ciclo.
- **Portafolio** con coste medio, **índice** ponderado por capitalización, volumen e **historial** de precios con gráfico en el menú.
- **Dividendos** repartidos a los accionistas.

### Empresas (`/company`)
- **Empresas predeterminadas** (definidas en `config.yml`) que funcionan solas: producen, venden y pagan dividendos automáticos.
- **Empresas de jugadores**: `/company create <nombre> <ticker>`.
- Jerarquía **CEO / directivos / empleados**, con permisos finos por miembro (contratar, despedir, salarios, productos, finanzas, dividendos, contabilidad, ventas).
- **Salarios y nómina** automática periódica.
- **Productos y servicios** que los clientes compran; producción automática con tope.
- **Contabilidad**: libro de ingresos y gastos e informes.
- **Acciones y dividendos**: la empresa puede cotizar y repartir beneficios; impuesto de sociedades configurable.

### Tesorería e impuestos (`/treasury`)
- La tesorería acumula comisiones e impuestos de todos los módulos.
- **Presupuestos**, **subsidios** (pagos periódicos), **recompensas** por acciones (entrar, matar mobs, romper bloques) con enfriamiento.
- **Proyectos con votación**: los jugadores proponen y votan; si se aprueban y hay fondos, se financian.
- Impuesto al patrimonio periódico y auditoría de movimientos.

### Analítica (`/ecostats`)
- Masa monetaria, circulación, **inflación** y velocidad del dinero, con instantáneas periódicas.
- **Rankings** (saldo, patrimonio, comerciantes) y estadísticas.
- **Alertas** configurables (transferencias grandes, concentración de riqueza, crecimiento de la masa monetaria, tesorería baja). Los administradores con `economycore.alerts` las reciben y pueden marcarlas como atendidas.

---

## Comandos

| Comando | Alias | Descripción |
|---|---|---|
| `/eco` | economy, ecocore | Centro administrativo. Subcomandos: `give`, `take`, `set`, `reload`, `backup`, `open` |
| `/balance [jugador]` | bal, money | Ver saldos |
| `/pay <jugador> <cantidad> [moneda]` | | Pagar a otro jugador |
| `/baltop [moneda]` | balancetop | Ranking de riqueza |
| `/shop` | | Tienda del servidor |
| `/sellall` | | Vender todo lo vendible |
| `/markets [id]` | market, mercados | Lista de mercados |
| `/ah [sell <precio> [horas] [bin\|auction]]` | auction, auctionhouse | Casa de subastas |
| `/bazaar` | bz | Bazaar |
| `/trader open <id> [jugador]` | | Abrir un comerciante (para NPCs) |
| `/trade <jugador\|accept\|deny\|history>` | | Intercambio entre jugadores |
| `/pshop` | playershop, tiendas | Tiendas de jugadores |
| `/bank` | | Banco |
| `/stocks` | bolsa, stock | Bolsa de valores |
| `/company [create <nombre> <ticker>]` | empresa, empresas | Empresas |
| `/treasury` | tesoreria | Tesorería, impuestos y proyectos |
| `/ecostats` | analytics | Analítica |
| `/mailbox` | buzon | Reclamar objetos pendientes |

---

## Permisos

**Jugadores**

| Permiso | Para qué |
|---|---|
| `economycore.use` | Usar las funciones de jugador |
| `economycore.pay` | `/pay` |
| `economycore.trade` | Intercambios |
| `economycore.ah.sell` | Vender en la casa de subastas |
| `economycore.company.create` | Crear empresas |
| `economycore.pshop.create` | Crear tiendas de jugador |
| `economycore.bank.create` | Crear cuentas de banco |
| `economycore.ah.limit.N` | Límite de publicaciones en subastas (N = número) |
| `economycore.pshop.limit.N` | Límite de tiendas de jugador (N = número) |
| `economycore.market.*` | Acceso a todos los mercados, ignorando sus permisos |
| `economycore.tax.exempt` | Exento de impuestos |

**Administración**

| Permiso | Para qué |
|---|---|
| `economycore.admin` | Todo (incluye los de abajo) |
| `economycore.alerts` | Recibir alertas económicas |
| `economycore.shop.admin` | Administrar la tienda |
| `economycore.market.admin` | Administrar mercados |
| `economycore.ah.admin` | Administrar la casa de subastas |
| `economycore.bazaar.admin` | Administrar el bazaar |
| `economycore.trader.admin` | Administrar comerciantes |
| `economycore.bank.admin` | Administrar el banco |
| `economycore.stock.admin` | Administrar la bolsa |
| `economycore.company.admin` | Administrar empresas |
| `economycore.treasury.admin` | Administrar la tesorería |
| `economycore.analytics.admin` | Ver y gestionar analítica |

Cada mercado puede además exigir un permiso propio, definido al crearlo.

---

## Configuración

Todo está comentado en `config.yml`. Secciones principales:

- `modules`: activa o desactiva cada módulo (`economy`, `shop`, `markets`, `auction`, `bazaar`, `traders`, `trade`, `playershops`, `bank`, `stocks`, `company`, `treasury`, `analytics`).
- `database.backup`: backups automáticos (`enabled`, `interval-hours`, `keep`, `on-shutdown`).
- `economy`: moneda por defecto, lista de monedas iniciales, transferencia mínima y comisión.
- `auction-house`, `bazaar`, `trade`, `playershops`, `bank`, `stocks`: límites, comisiones, tiempos e intereses.
- `companies`: coste de creación, acciones iniciales, nómina, dividendos, impuesto de sociedades y la lista `defaults` de **empresas predeterminadas** con sus productos.
- `treasury` y `analytics`: propuestas, votos mínimos, impuesto al patrimonio y umbrales de alertas.
- `vault`: integración con Vault.

Los textos están en `messages.yml` (español) y se pueden editar. `/eco reload` recarga configuración y mensajes. Los cambios de módulos activos requieren reiniciar.

---

## Integración con Vault y API

**Vault (opcional).** Si Vault está instalado, Source-Economy se registra como proveedor de economía. Otros plugins (tiendas, rangos, `/sell`…) leerán y cobrarán de Source-Economy.

- `vault.enabled`: activa o desactiva el puente.
- `vault.currency`: moneda expuesta a Vault (vacío = la moneda por defecto).
- `vault.force-priority` (por defecto `false`; actívalo solo si quieres imponerte): desregistra a cualquier otro proveedor de economía en Vault, como Essentials, para que Source-Economy sea siempre el activo.
- Los **bancos de Vault** están soportados: `createBank`, `deleteBank`, `bankBalance`, `bankHas`, `bankDeposit`, `bankWithdraw`, `isBankOwner` e `isBankMember` trabajan sobre las cuentas compartidas de `/bank`, así que plugins de clanes o ciudades usan tu banco.

Esto solo afecta a lo que pasa por Vault. Si otro plugin trae comandos con el mismo nombre (`/pay`, `/balance`), desactívalos en ese plugin.

**API de Bukkit.** `EconomyAPI` se registra en el `ServicesManager` para que otros plugins consulten y muevan dinero sin pasar por Vault.

---

## PlaceholderAPI
Si PlaceholderAPI está instalado se registra la expansión `economycore` (se refresca en segundo plano cada `placeholders.refresh-seconds`):

| Placeholder | Resultado |
|---|---|
| `%economycore_balance%`, `_balance_formatted`, `_balance_compact` | Saldo en la moneda por defecto |
| `%economycore_balance_<moneda>%` (+ `_formatted` / `_compact`) | Saldo en otra moneda |
| `%economycore_rank%`, `%economycore_rank_<moneda>%` | Puesto en el ranking de riqueza |
| `%economycore_top_<n>_name%`, `_top_<n>_balance%` (+ `_formatted`) | Top de jugadores (también `top_<moneda>_<n>_...`) |
| `%economycore_stock_<TICKER>_price%`, `_prev`, `_change`, `_volume` | Datos de una acción |
| `%economycore_index%` | Índice de la bolsa |
| `%economycore_treasury%`, `%economycore_treasury_<moneda>%` | Saldo de la tesorería |
| `%economycore_symbol%` | Símbolo de la moneda por defecto |

## Sumideros de dinero
Módulo **Sumideros** (`/eco` → Sumideros, valores editables en el juego y por defecto en `config.yml` → `sinks`): tarifa de yunque por nivel, mantenimiento diario de tiendas de jugador y de empresas de jugador, y decaimiento por inactividad sobre saldos grandes. El dinero se destruye (`BURN`) o va a la tesorería (`TREASURY`). Permiso de exención del yunque: `economycore.sinks.bypass`.

## Notificaciones
Los jugadores reciben aviso (mensaje y sonido) cuando se llena una orden del bazaar o de la bolsa, los superan en una subasta, venden o ganan una subasta, cobran salario o dividendos. Si están desconectados, el aviso queda guardado y se entrega al entrar.

## Detección de manipulación
La analítica vigila la bolsa y lanza alertas (`economycore.alerts`) por *wash trading* entre dos cuentas y por precios movidos por una sola cuenta. Se ajusta en `analytics.manipulation`.

## Interfaz
Todos los menús siguen la distribución de Hypixel SkyBlock:

- **Menús principales** (Banco, Subastas, cuenta bancaria): 4 filas, opciones centradas en las filas 2 y 3 y un único botón *Volver* (flecha) o *Cerrar* (barrera) abajo en el centro.
- **Exploradores** (Subastas, Bazaar, listas): 6 filas, categorías en la columna izquierda (clic para filtrar, otro clic para quitar el filtro), rejilla de 24 huecos (o 28 en listas), marco del color de la categoría activa y barra inferior con página anterior/siguiente `(n/N)` (clic derecho salta 5 páginas), búsqueda (clic derecho la limpia), orden y filtros.
- **Cantidades** (depósito/retiro, compra/venta): opciones rápidas en una sola fila (todo, mitad, stack, personalizada).
- El botón *Volver* conserva la página, la búsqueda y la categoría en la que estabas.

Paleta moderna (colores hex) en todos los menús y mensajes, marcos, botones de navegación con estado, sonidos y tamaño de página configurable en `gui` (`modern-colors`, `sounds`, `page-size`).

## Integración con NPCs

Source-Economy no crea NPCs. Se enlaza con los de otros plugins de dos formas:

1. **Por comando.** En el NPC configura la acción de comando `trader open <id> %player%`.
2. **Por identificador.** En `/eco` → Comerciantes, vincula un NPC a un comerciante. El clic derecho sobre el NPC abre la tienda. Hay un **modo captura** que lee el identificador del NPC al que haces clic. Se admiten claves `uuid:`, `name:`, `tag:` y `citizens:` (leyendo el metadato de Citizens si existe, sin depender de él).

---

## Datos, backups y seguridad

- **Base de datos:** SQLite en `plugins/Source-Economy/data/economy.db`, con WAL, índices y migraciones versionadas.
- **Backups:** se hacen automáticamente al arrancar, cada `interval-hours`, y antes de cada migración. Se guardan en `data/backups` y se rotan según `keep`. También con `/eco backup`.
- **Asíncrono:** todas las operaciones de base de datos corren fuera del hilo principal, con un único escritor que serializa las transacciones; el servidor no se bloquea.
- **Concurrencia y consistencia:** transacciones SQLite, reservas de dinero en escrow, reverificación de ofertas y registro de entregas pendientes. Los cambios en inventarios de Bukkit no son atómicos con SQLite; los cierres abruptos durante una transferencia de objetos requieren revisión y pruebas de recuperación.
- **Sin NMS:** solo API pública de Bukkit/Paper, con una pequeña capa de compatibilidad entre versiones.

---

## Novedades Source-Economy

### Monedas sin ambigüedad
- `/eco give|take|set <jugador> <cantidad> [moneda]`: si hay **más de una moneda**, la moneda es obligatoria (el orden de los argumentos es libre). Todos los mensajes indican el nombre de la moneda.
- `/eco currency list|default <id>|delete <id> [destino] [tasa]`: `delete` muestra primero el impacto (saldos, tablas afectadas) y pide `confirm`.
- **Borrado seguro:** los saldos se convierten a otra moneda con la tasa indicada (0 = descartar) y las tablas de configuración se reapuntan. Solo se bloquea si hay subastas activas u órdenes abiertas en esa moneda. Los precios de productos/empresas **no** se reescalan.

### Mensajes ricos
`messages.yml` acepta `&` clásico, **MiniMessage** (`<click:run_command:'/ah'>`, `<hover:show_text:'...'>`, degradados) y JSON de Adventure. Los argumentos de jugadores se insertan como texto, nunca como etiquetas, así que nadie puede inyectar clics. Sin Adventure se usa el formato clásico.

### menus.yml
- Cada menú recibe un id automático (ej. `bank-account`) y se registra en `menus.yml` la primera vez que se abre.
- Por menú: `title`, `rows`, y por botón (`buttons.<slot>`): `slot`/`slots`, `material`, `name`, `lore`, `hide`, `actions`.
- Acciones tipo DeluxeMenus: `[player]`, `[console]`, `[message]`, `[open]`, `[menu]`, `[back]`, `[close]`, `[refresh]`, `[sound]`.
- Menús propios completos en `custom:` (ver `custom.ejemplo`). Un YAML roto nunca sobrescribe el archivo.
- `/eco menus list|reload` y `/eco menu <id>`.

### Bóveda (`/vault [jugador]`)
8 páginas de 45 espacios con objetos reales (NBT incluido). Pestañas arriba, páginas extra desbloqueables (confirmación con precio), lista negra configurable en `personal-vault`, una sola sesión por dueño y guardado al cambiar/cerrar/apagar.
Permisos: `economycore.vault.use`, `economycore.vault.admin`, `economycore.vault.page.N`.

### Vitrinas (`/showcase`)
Pantallas físicas (item + texto + zona clicable) que muestran subastas o productos de **cualquier tienda**, con elección manual o **rotación automática** que no repite objetos entre vitrinas. Clic abre el detalle. Permiso `economycore.showcase.admin`; límite en `showcases.max`.

### Compatibilidad
El nombre visible es Source-Economy, pero se conservan el paquete Java, los permisos `economycore.*`, el identificador de PlaceholderAPI y los comandos para no romper servidores existentes. Al primer arranque, `plugins/EconomyCore` se **copia** a `plugins/Source-Economy`.

---

## Compilar y publicar

```bash
mvn -B package
```

El JAR queda en `target/Source-Economy-<versión>.jar`.

El workflow de GitHub Actions (`.github/workflows/build.yml`) ejecuta pruebas unitarias, compila con Java 21, comprueba que el JAR incluya SQLite y los recursos necesarios, y realiza una prueba de arranque en un servidor Paper 1.21.11 temporal. En cada push a `main`/`master` sube el JAR como artefacto y publica un Release (`build-N`, o la etiqueta si subes un tag `v*`).

### Notas de la auditoría
- El JAR incluye `sqlite-jdbc` (Maven Shade con `ServicesResourceTransformer`); compila contra Paper 1.21.11 con Java 21.
- Vault: por defecto convive con otras economías (`force-priority: false`, prioridad normal) y solo confirma depósitos/retiros tras el commit en la base de datos.


Automated ecosystem-boundary tests verify that Source-Economy has no dependency on another Source plugin and remains the sole owner of its economy commands (`/pay`, `/mailbox`, `/balance`).


### Integración con los plugins Source

Source-Economy es el único dueño de saldos y pagos del ecosistema. SourceChat, SourceWarp y SourceGames pueden consumir su proveedor Vault sin depender de Source-Economy; si Vault o un proveedor no está disponible, cada consumidor degrada solo sus funciones económicas. No instales dos comandos /pay o /balance activos: desactiva los equivalentes de otras economías.


Los fallos de módulos opcionales se registran por módulo: el resto de la economía sigue disponible únicamente si sus recursos se pudieron limpiar correctamente. Un fallo del módulo de saldos o una limpieza incompleta apaga el plugin de forma segura.
