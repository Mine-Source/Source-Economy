# Source Economy

**By Mine Source** · Advanced Minecraft economy suite

[Español](README.md) | [English](README.en.md)

**Source Economy** es un plugin de economía avanzada desarrollado por **Mine Source** para **Paper, Spigot y Purpur 1.21.11** con Java 21. Un solo JAR, sin NMS y sin panel web: **todo se administra dentro del juego** con menús (`/eco`). SQLite es el proveedor predeterminado y local. MySQL/MariaDB (MySQL 8.0.17+, MariaDB 10.8+) están disponibles como proveedores remotos opt-in; sus pruebas de integración de migraciones pasaron en CI, pero la certificación operativa completa (TLS, privilegios mínimos, recuperación exhaustiva y carga sostenida) sigue pendiente. Cambiar de SQLite a SQL remoto no copia automáticamente los datos existentes; realiza una migración de datos separada.

Incluye: economía multimoneda, tienda, mercados personalizados, casa de subastas, bazaar, comerciantes para NPCs, intercambio entre jugadores, tiendas de jugadores, banco, bolsa de valores, empresas, tesorería e impuestos, y analítica. Se integra con **Vault** (opcional).

---

## Índice
1. [Instalación](#instalación)
2. [Conceptos básicos](#conceptos-básicos)
3. [Módulos](#módulos)
   - [Novedades de Source Economy](#novedades-source-economy)
4. [Comandos](#comandos)
5. [Permisos](#permisos)
6. [Configuración](#configuración)
7. [Integración con Vault y API](#integración-con-vault-y-api)
8. [Integración con NPCs](#integración-con-npcs)
9. [Datos, backups y seguridad](#datos-backups-y-seguridad)
10. [Compilar y publicar](#compilar-y-publicar)
11. [Documentación completa](#documentación-completa)

---

## Instalación
1. Pon `SourceEconomy-<versión>.jar` en `plugins/`.
2. Reinicia el servidor. Se crean `config.yml` y `messages.yml`; SQLite crea `plugins/SourceEconomy/data/economy.db`. Para MySQL/MariaDB configura `database.provider` y `database.remote` antes del primer arranque.
3. Entra y escribe `/eco`. Si tienes `sourceeconomy.admin` verás el centro administrativo con un botón por cada módulo.

Al actualizar el JAR, **tus datos y tu configuración se conservan**: las claves nuevas se añaden solas a `config.yml` y `messages.yml` sin pisar tus valores, y la base de datos se migra con backup previo.

Plataformas validadas en CI para v1.0.1: Paper, Spigot y Purpur 1.21.11, Java 21, x86_64 y ARM64. Folia no está soportado. El controlador SQLite JDBC se incluye dentro del JAR. Vault, PlaceholderAPI y LuckPerms son integraciones opcionales. SQLite usa WAL y `synchronous: FULL` por defecto. Consulta la [matriz de compatibilidad](docs/ECOSYSTEM-COMPATIBILITY.md).

---

## Conceptos básicos

**Monedas.** Puedes crear las que quieras (`/eco` → Monedas). Cada una tiene id, nombre, símbolo, decimales, saldo inicial y si se puede transferir entre jugadores. Hay una moneda por defecto (`economy.default-currency`).

**Cuentas.** El dinero pertenece a una cuenta: jugador, cuenta de banco, empresa, tesorería, sistema o depósito en garantía (escrow). Solo la cuenta del sistema puede quedar en negativo; el resto nunca baja de cero.

**Dinero seguro.** Se usa `BigDecimal` en todo. Cada operación es una transacción atómica de base de datos: o se aplica entera o no se aplica nada.

**Comisiones e impuestos.** Muchas operaciones (ventas, subastas, bazaar, bolsa, tiendas de jugadores, transferencias) cobran una comisión y/o un impuesto progresivo. Todo lo cobrado va a la **tesorería**.

**Buzón (`/mailbox`).** Las entregas pendientes se registran en SQLite junto con la operación económica. Las retiradas de objetos usan diarios durables, tokens de operación y recibos idempotentes. Tras un cierre abrupto, al volver a entrar el jugador el sistema reconcilia las operaciones no confirmadas y confirmadas: reembolsa una retirada no comprometida una sola vez y no duplica una retirada ya comprometida. El workflow de CI está configurado para validar esta ruta mediante terminación forzada del proceso y reinicio real del servidor; la ejecución de v1.0.1 pasó en staging automatizado.

**Menús.** Todos los menús tienen paginación, búsqueda (cuando aplica), botón de volver y cerrar, y confirmación en acciones destructivas. Los valores se editan escribiendo en el chat (se puede cancelar).

---

## Módulos

Cada módulo se puede activar o desactivar en `config.yml` → `modules`.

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
- Límite de publicaciones configurable y por permiso (`sourceeconomy.ah.limit.N`).
- Lo ganado, lo vendido y los objetos no vendidos se reclaman desde el menú.

### Bazaar (`/bazaar`)
- Mercado de **órdenes de compra y de venta** con libro de órdenes por producto.
- Prioridad precio-tiempo, **ejecución parcial y automática**, órdenes de mercado y límite.
- El dinero de una orden de compra queda **reservado** (escrow) y se devuelve si cancelas.
- Los administradores pueden registrar materiales o el objeto de su mano con su identidad completa (nombre, lore, encantamientos y datos personalizados); las entregas y devoluciones conservan esa variante.
- Comisión configurable y máximo de órdenes por jugador.

### Comerciantes (`/trader`)
- **Ventana nativa de aldeano** para los trueques de objeto por objeto (hasta dos objetos de costo). El cliente rellena los ingredientes al elegir un trato, y al sacar el resultado se ejecuta la transacción real con sus límites.
- **Menú propio** para los tratos con dinero o comandos de recompensa, que la ventana de aldeano no puede mostrar. Cada coste indica con ✔/✖ si lo cumples.
- Interfaz por comerciante: **Automático** (aldeano si todas las ofertas son de objetos, menú si no), **Ventana de aldeano** (solo objetos) o **Menú** (todo). Se cambia en el editor y se puede forzar con `/trader open <id> [jugador] <villager|menu>`.
- **Editor visual de ofertas** (`/eco` → Comerciantes → clic derecho → Ofertas): toma un objeto con el cursor y haz clic en la ranura de costo 1, costo 2 o resultado. Clic izq/der cambia la cantidad (shift: 16) y shift + clic der la quita.
- Opciones por oferta: costo y pago en dinero, moneda, usos por jugador, stock global, espera entre usos, permiso, comandos de recompensa (consola, `%player%`, `%operation%`, varios separados por `||`) y activar/desactivar. Los comandos se guardan en una cola durable y se reintentan; la entrega es *al menos una vez*, así que usa `%operation%` para deduplicar en el plugin destino cuando sea posible.
- Lista de ofertas: clic izq editar, clic der duplicar, shift izq / der subir / bajar.
- Se vinculan a **NPCs de otros plugins** mediante un identificador. No crea NPCs ni depende de Citizens. Ver [Integración con NPCs](#integración-con-npcs).

### Intercambio entre jugadores (`/trade <jugador>`)
- GUI bilateral: cada jugador ofrece objetos y dinero.
- Flujo: **ofertas → aceptan ambos → bloqueo de ofertas → confirmación final**. Cualquier cambio reinicia las aceptaciones.
- Retardo anti-error antes de confirmar, distancia máxima opcional, cancelación, cancelación automática por inactividad o desconexión, e historial (`/trade history`).
- Antes de ejecutar se vuelven a verificar las ofertas y los fondos. La retirada de objetos se protege con el diario durable de operaciones y el movimiento de dinero/creación de entregas se confirma en SQLite; la recuperación tras cierre abrupto se reconcilia mediante recibos idempotentes.

### Tiendas de jugadores (`/pshop`)
- Cada jugador crea sus tiendas (coste y límite configurables y por permiso `sourceeconomy.pshop.limit.N`).
- Productos con precio y stock, comisión para el servidor, y retirada de stock y ganancias.

### Banco (`/bank`)
- Cuentas **personales y compartidas** (con miembros), depósitos, retiros y transferencias.
- **Intereses** periódicos opcionales con tasas separadas para cuentas personales y compartidas, topes de saldo y pago por cuenta. Están desactivados por defecto; al activarlos, los pagos se financian desde la tesorería (`bank.interest.source: TREASURY`) y no crean dinero desde `SYSTEM`.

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
- **Alertas** configurables (transferencias grandes, concentración de riqueza, crecimiento de la masa monetaria, tesorería baja). Los administradores con `sourceeconomy.alerts` las reciben y pueden marcarlas como atendidas.

---

## Comandos

| Comando | Alias | Descripción |
|---|---|---|
| `/eco` | economy, sourceeconomy | Centro administrativo. Incluye `give`, `take`, `set`, `reload`, `backup`, `restore`, `open` y los editores de módulos. Restore solo desde consola y sin jugadores conectados. |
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

Todos los permisos utilizan exclusivamente el namespace `sourceeconomy.*`. Los límites dinámicos de subastas y tiendas también usan `sourceeconomy.ah.limit.N` y `sourceeconomy.pshop.limit.N`; no se registran permisos ni alias del identificador anterior.

**Jugadores**

| Permiso | Para qué |
|---|---|
| `sourceeconomy.use` | Usar las funciones de jugador |
| `sourceeconomy.pay` | `/pay` |
| `sourceeconomy.trade` | Intercambios |
| `sourceeconomy.ah.sell` | Vender en la casa de subastas |
| `sourceeconomy.company.create` | Crear empresas |
| `sourceeconomy.pshop.create` | Crear tiendas de jugador |
| `sourceeconomy.bank.create` | Crear cuentas de banco |
| `sourceeconomy.ah.limit.N` | Límite de publicaciones en subastas (N = número) |
| `sourceeconomy.pshop.limit.N` | Límite de tiendas de jugador (N = número) |
| `sourceeconomy.market.*` | Acceso a todos los mercados, ignorando sus permisos |
| `sourceeconomy.tax.exempt` | Exento de impuestos |

**Administración**

| Permiso | Para qué |
|---|---|
| `sourceeconomy.admin` | Todo (incluye los de abajo) |
| `sourceeconomy.alerts` | Recibir alertas económicas |
| `sourceeconomy.shop.admin` | Administrar la tienda |
| `sourceeconomy.market.admin` | Administrar mercados |
| `sourceeconomy.ah.admin` | Administrar la casa de subastas |
| `sourceeconomy.bazaar.admin` | Administrar el bazaar |
| `sourceeconomy.trader.admin` | Administrar comerciantes |
| `sourceeconomy.bank.admin` | Administrar el banco |
| `sourceeconomy.stock.admin` | Administrar la bolsa |
| `sourceeconomy.company.admin` | Administrar empresas |
| `sourceeconomy.treasury.admin` | Administrar la tesorería |
| `sourceeconomy.analytics.admin` | Ver y gestionar analítica |
| `sourceeconomy.showcase.admin` | Administrar vitrinas |
| `sourceeconomy.vault.use` / `sourceeconomy.vault.admin` | Usar bóveda / administrar bóvedas |
| `sourceeconomy.vault.page.N` | Desbloquear páginas extra |
| `sourceeconomy.sinks.bypass` | Exención del sumidero de yunque |
| `sourceeconomy.tax.exempt` | Exención fiscal |

Cada mercado puede además exigir un permiso propio, definido al crearlo.

---

## Configuración

Todo está comentado en `config.yml`. Secciones principales:

- `modules`: activa o desactiva los 16 módulos: `economy`, `shop`, `markets`, `auction`, `bazaar`, `traders`, `trade`, `playershops`, `bank`, `stocks`, `company`, `treasury`, `analytics`, `sinks`, `vault` y `showcase`.
- `database.provider`: `sqlite` (predeterminado), `mysql` o `mariadb`. Para remoto, configura `database.remote.host`, `port`, `database`, `username`, `password` y `tls`. Usa un usuario con permisos de creación/alteración de tablas, índices, claves foráneas y triggers. Los upgrades compartidos requieren detener los demás nodos.
- `database.backup`: snapshots locales automáticos (`enabled`, `interval-hours`, `keep`, `on-shutdown`); solo aplica a SQLite.
- `economy`: moneda por defecto, lista de monedas iniciales, transferencia mínima y comisión.
- `auction-house`, `bazaar`, `trade`, `playershops`, `bank`, `stocks`: límites, comisiones, tiempos e intereses.
- `companies`: coste de creación, acciones iniciales, nómina, dividendos, impuesto de sociedades y la lista `defaults` de **empresas predeterminadas** con sus productos.
- `treasury` y `analytics`: propuestas, votos mínimos, impuesto al patrimonio y umbrales de alertas.
- `vault`: integración con Vault.

Los textos están en `messages.yml` (español) y se pueden editar. `/eco reload` recarga configuración y mensajes. Los cambios de módulos activos requieren reiniciar.

---

## Integración con Vault y API

**Vault (opcional).** Si Vault está instalado, Source Economy se registra como proveedor de economía. Otros plugins (tiendas, rangos, `/sell`…) leerán y cobrarán de Source Economy.

- `vault.enabled`: activa o desactiva el puente.
- `vault.currency`: moneda expuesta a Vault (vacío = la moneda por defecto).
- `vault.force-priority` (por defecto `false`): si se activa, desregistra a los demás proveedores de economía de Vault. Por defecto convive con otras economías y avisa de proveedores competidores.
- Los **bancos de Vault** están soportados: `createBank`, `deleteBank`, `bankBalance`, `bankHas`, `bankDeposit`, `bankWithdraw`, `isBankOwner` e `isBankMember` trabajan sobre las cuentas compartidas de `/bank`, así que plugins de clanes o ciudades usan tu banco.

Esto solo afecta a lo que pasa por Vault. Si otro plugin trae comandos con el mismo nombre (`/pay`, `/balance`), desactívalos en ese plugin.

**API de Bukkit (SemVer 1.1.0).** `SourceEconomyAPI` (`com.minesource.economy.api.SourceEconomyAPI`) se registra en el `ServicesManager`. Expone monedas, cuentas, historial, operaciones idempotentes, escrow, bancos, mercados, subastas, bazaar, empresas, tesorería, impuestos, entregas y eventos posteriores al commit. Las operaciones sensibles conservan las reglas y permisos de cada módulo. Consulta la [documentación de API](docs/API.md) para contratos, ejemplos, errores tipados y threading.

---

## PlaceholderAPI
Si PlaceholderAPI está instalado se registran dos identificadores con los mismos placeholders: el nuevo `sourceeconomy` (por ejemplo, `%sourceeconomy_balance%`) y el heredado `sourceeconomy` para no romper scoreboards, hologramas ni menús existentes. Ambos se refrescan en segundo plano cada `placeholders.refresh-seconds`:

| Placeholder | Resultado |
|---|---|
| `%sourceeconomy_balance%`, `_balance_formatted`, `_balance_compact` | Saldo en la moneda por defecto |
| `%sourceeconomy_balance_<moneda>%` (+ `_formatted` / `_compact`) | Saldo en otra moneda |
| `%sourceeconomy_rank%`, `%sourceeconomy_rank_<moneda>%` | Puesto en el ranking de riqueza |
| `%sourceeconomy_top_<n>_name%`, `_top_<n>_balance%` (+ `_formatted`) | Top de jugadores (también `top_<moneda>_<n>_...`) |
| `%sourceeconomy_stock_<TICKER>_price%`, `_prev`, `_change`, `_volume` | Datos de una acción |
| `%sourceeconomy_index%` | Índice de la bolsa |
| `%sourceeconomy_treasury%`, `%sourceeconomy_treasury_<moneda>%` | Saldo de la tesorería |
| `%sourceeconomy_symbol%` | Símbolo de la moneda por defecto |

## Sumideros de dinero
Módulo **Sumideros** (`/eco` → Sumideros, valores editables en el juego y por defecto en `config.yml` → `sinks`): tarifa de yunque por nivel, mantenimiento diario de tiendas de jugador y de empresas de jugador, y decaimiento por inactividad sobre saldos grandes. El dinero se destruye (`BURN`) o va a la tesorería (`TREASURY`). Permiso de exención del yunque: `sourceeconomy.sinks.bypass`. Los sumideros monetarios se mantienen desactivados hasta que el administrador establezca `sinks.enabled: true`; así no se cobran tarifas, mantenimiento ni decaimiento por inactividad sin consentimiento explícito.

## Notificaciones
Los jugadores reciben aviso (mensaje y sonido) cuando se llena una orden del bazaar o de la bolsa, los superan en una subasta, venden o ganan una subasta, cobran salario o dividendos. Si están desconectados, el aviso queda guardado y se entrega al entrar.

## Detección de manipulación
La analítica vigila la bolsa y lanza alertas (`sourceeconomy.alerts`) por *wash trading* entre dos cuentas y por precios movidos por una sola cuenta. Se ajusta en `analytics.manipulation`.

## Interfaz
Todos los menús siguen la distribución de Hypixel SkyBlock:

- **Menús principales** (Banco, Subastas, cuenta bancaria): 4 filas, opciones centradas en las filas 2 y 3 y un único botón *Volver* (flecha) o *Cerrar* (barrera) abajo en el centro.
- **Exploradores** (Subastas, Bazaar, listas): 6 filas, categorías en la columna izquierda (clic para filtrar, otro clic para quitar el filtro), rejilla de 24 huecos (o 28 en listas), marco del color de la categoría activa y barra inferior con página anterior/siguiente `(n/N)` (clic derecho salta 5 páginas), búsqueda (clic derecho la limpia), orden y filtros.
- **Cantidades** (depósito/retiro, compra/venta): opciones rápidas en una sola fila (todo, mitad, stack, personalizada).
- El botón *Volver* conserva la página, la búsqueda y la categoría en la que estabas.

Paleta moderna (colores hex) en todos los menús y mensajes, marcos, botones de navegación con estado, sonidos y tamaño de página configurable en `gui` (`modern-colors`, `sounds`, `page-size`).

## Integración con NPCs

Source Economy no crea NPCs. Se enlaza con los de otros plugins de dos formas:

1. **Por comando.** En el NPC configura la acción de comando `trader open <id> %player%`.
2. **Por identificador.** En `/eco` → Comerciantes, vincula un NPC a un comerciante. El clic derecho sobre el NPC abre la tienda. Hay un **modo captura** que lee el identificador del NPC al que haces clic. Se admiten claves `uuid:`, `name:`, `tag:` y `citizens:` (leyendo el metadato de Citizens si existe, sin depender de él).

---

## Datos, backups y seguridad

- **Base de datos:** SQLite en `plugins/SourceEconomy/data/economy.db`, con WAL, índices y migraciones versionadas. MySQL/MariaDB usan InnoDB, collation binaria NO PAD y journal de recuperación; los providers remotos aún esperan la validación final en servidores reales.
- **Backups SQLite:** se hacen automáticamente al arrancar, cada `interval-hours`, al apagar limpiamente y antes de migraciones/restauraciones. Se guardan en `data/backups` y se rotan según `keep`. También con `/eco backup`; `/eco restore <archivo>` se ejecuta desde consola y requiere que no haya jugadores conectados. Para MySQL/MariaDB usa backups nativos del servidor; los snapshots locales no aplican.
- **Asíncrono:** todas las operaciones de base de datos corren fuera del hilo principal, con un único escritor que serializa las transacciones; el servidor no se bloquea.
- **Concurrencia y consistencia:** transacciones SQLite serializadas, reservas de dinero en escrow, reverificación de ofertas, diarios de operaciones de inventario y recibos idempotentes. El workflow está configurado para ejecutar 1.000 transferencias concurrentes y terminar el proceso de forma forzada antes y después del commit para comprobar que no haya pérdida ni duplicación de objetos.
- **Sin NMS:** API pública Bukkit/Spigot; las funciones Adventure exclusivas de Paper se aíslan detrás de detección de capacidades y reflexión.

---

## Novedades Source Economy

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
Permisos: `sourceeconomy.vault.use`, `sourceeconomy.vault.admin`, `sourceeconomy.vault.page.N`.

### Vitrinas (`/showcase`)
Pantallas físicas (item + texto + zona clicable) que muestran subastas o productos de **cualquier tienda**, con elección manual o **rotación automática** que no repite objetos entre vitrinas. Clic abre el detalle. Permiso `sourceeconomy.showcase.admin`; límite en `showcases.max`.

### Identidad del plugin

El nombre técnico, el paquete Java, la API pública, los permisos y los placeholders utilizan una única identidad: Source Economy. No se mantienen alias técnicos del nombre anterior.


---

## Preproducción

La línea v1.0.1 ya pasó su matriz de validación. La candidatura v1.0.2 añade optimizaciones del Bazaar y debe volver a pasar el workflow completo en el SHA final de main antes de publicarse. La evidencia disponible y los límites de certificación están en la [Guía de preproducción](docs/PRE-PRODUCTION.md) y la [matriz de compatibilidad](docs/ECOSYSTEM-COMPATIBILITY.md). La CI no simula cada interacción de cada menú ni certifica plugins externos distintos de los indicados.

## Compilar y publicar

```bash
mvn -B clean verify
```

El JAR queda en `target/SourceEconomy-<versión>.jar`.

El workflow de GitHub Actions ejecuta pruebas unitarias con perfiles Paper y Spigot, builds reproducibles, servidores Paper/Purpur/Spigot 1.21.11, integraciones Vault/PlaceholderAPI/LuckPerms y staging de concurrencia y crash recovery. En pull requests sube el JAR validado como artefacto. La publicación oficial se dispara al integrar en main un PR marcado con `[release]`: solo después de que el Build & Release del SHA exacto termine correctamente, el publicador verifica el JAR y su SHA-256 y crea `v<revision>` desde ese commit. La candidatura actual es v1.0.2; clustering SQL/Redis sigue sin certificación.

## Documentación completa

- [Instalación](docs/INSTALLATION.md)
- [Actualización, migración y restauración](docs/UPGRADING.md)
- [Referencia de configuración](docs/CONFIGURATION.md)
- [Permisos completos](docs/PERMISSIONS.md)
- [API Bukkit](docs/API.md)
- [Compatibilidad e integraciones](docs/ECOSYSTEM-COMPATIBILITY.md)
- [Changelog](CHANGELOG.md)
- [Procedimiento de release](RELEASE.md)
