# Auditoría de portabilidad SQL remota

Estado: **auditoría estática; no habilita MySQL, MariaDB ni PostgreSQL**.

Rama auditada: `work/phase1-p0`  
Fuente de esquema: `src/main/java/com/minesource/economy/core/Migrations.java`  
Versión observada: `Migrations.currentVersion() = STEPS.length`  
Tamaño del archivo: variable según los cambios de la rama; inventario de esquema observado: 34 bloques versionados.

## Seguimiento de la subfase 6.4 — MySQL y MariaDB

Estado: **en curso; proveedores bloqueados y sin habilitar**.

La inspección del código de la rama confirma que existen proveedores JDBC y comprobaciones de preflight para MySQL/MariaDB, pero eso no equivale a disponer de migraciones ejecutables. La ruta compartida Migrations.runMigrations rechaza ambos dialectos antes de modificar el esquema porque todavía no existe un port DDL completo ni un journal recuperable para DDL con commit implícito. Db.open y StorageBackends.create también mantienen los proveedores remotos fuera de la configuración activa.

### Ya existe en código

- Proveedores JDBC separados y validación de endpoint para MySQL y MariaDB.
- Detección de producto/versión mínima, transacciones, savepoints, aislamiento, row locks y generated keys.
- Comprobaciones de InnoDB, modo SQL estricto, enforcement de claves foráneas y CHECK cuando el motor lo expone.
- Preflight de tablas, columnas, tipos, defaults, identities, índices, collation, claves foráneas y acciones referenciales.
- Dialecto SQL con helpers para concatenación, casts, upsert y locks.

### Bloqueos reales para cerrar 6.4

1. **DDL por motor:** no hay generador versionado de tablas, identities, constraints, índices y triggers para MySQL/MariaDB. No se debe reutilizar directamente el DDL SQLite ni el traductor PostgreSQL.
2. **Reglas de integridad:** las 93 reglas SQLite basadas en triggers todavía necesitan equivalentes nativos SIGNAL SQLSTATE y validación de semántica INSERT/UPDATE/DELETE para ambos motores.
3. **Journal DDL reanudable:** MySQL/MariaDB pueden confirmar DDL implícitamente. Falta registrar cada paso, sus precondiciones, estado parcial y recuperación idempotente después de una caída.
4. **Índices y unicidad:** los 11 índices parciales requieren una representación equivalente que conserve exactamente sus predicados; no basta con que el índice exista por nombre.
5. **Paridad de runtime:** completar la auditoría semántica de consultas, upserts, generated keys, collation, timestamps y locks en los 139 archivos Java de producción.
6. **Concurrencia de migraciones:** implementar un lock distribuido de migración y bloquear upgrades mientras existan nodos activos, con comportamiento equivalente en ambos motores.

### Regla de cierre

La subfase 6.4 no se considerará terminada por tener drivers, dialectos o verificadores de esquema. Sólo se cerrará cuando ambos motores dispongan de migraciones completas, journal recuperable, reglas de integridad equivalentes y runtime SQL compatible. Hasta entonces, MySQL y MariaDB seguirán rechazados antes de cualquier modificación de la base de datos.

## Inventario comprobado

| Elemento | Cantidad |
|---|---:|
| Bloques de migración | 34 |
| Definiciones de triggers | 93 |
| Usos de `RAISE(ABORT)` | 93 |
| Columnas identity con `AUTOINCREMENT` | 30 |
| Índices parciales | 11 |
| Predicados `GLOB` | 3 |
| Colaciones `NOCASE` | 1 |
| Llamadas `printf(...)` | 1 |
| `INSERT OR REPLACE` en migraciones | 0 |
| Claves foráneas declaradas | 14 |

Las cantidades son un inventario del archivo observado, no una prueba de portabilidad ni una garantía de que todas las consultas Java estén auditadas.

## Clasificación de las 93 reglas de integridad

Las reglas se agrupan por intención para que el port no convierta triggers en validaciones más débiles:

1. **Relaciones padre/hijo y restricciones de borrado:** subastas y pujas/favoritos; productos y órdenes de bazar/bolsa; tiendas de jugador e ítems/gestores; mercados, categorías, productos y límites; comerciantes, bindings, ofertas y usos; bancos y miembros; empresas, miembros, productos, ledger, holdings, historial, dividendos y nómina; recompensas/cooldowns; tesorería, presupuestos, subsidios y votos.
2. **Invariantes contables:** balances no negativos fuera de SYSTEM, oferta total de acciones, cantidades y precios válidos en órdenes, importes positivos de transacciones, pujas y trades, y coherencia de movimientos de inventario empresarial.
3. **Idempotencia y recibos durables:** validación, transición de estado e inmutabilidad de `economic_operations`; transacciones vinculadas únicamente a operaciones pendientes; journal financiero append-only; recibos de mailbox append-only; y relación entre delivery key, recibo y pending item.
4. **Colas externas:** validación de recibos de interés y de entregas de comandos empresariales, incluyendo estado, secuencia, intentos, timestamps y comando.

No es aceptable eliminar estas reglas para conseguir que el DDL arranque. En cada motor deberán convertirse en constraints, triggers nativos o validaciones SQL transaccionales que mantengan las mismas condiciones bajo concurrencia.

## Diferencias que requieren diseño por motor

- **Identities:** reemplazar `INTEGER PRIMARY KEY AUTOINCREMENT` por identity/auto-increment nativo y adaptar todas las lecturas de generated keys. No asumir que `BIGINT` y `INTEGER` son intercambiables en claves foráneas.
- **Triggers:** SQLite permite `RAISE(ABORT,...)` dentro de triggers. PostgreSQL necesita funciones PL/pgSQL y `RAISE EXCEPTION`; MySQL/MariaDB requieren triggers con `SIGNAL SQLSTATE`. Las validaciones deben contemplar INSERT y UPDATE por separado y preservar las transiciones permitidas.
- **Índices parciales:** los 11 índices con predicado deben conservar exactamente el subconjunto indexado. No reemplazarlos por índices únicos completos cuando existen múltiples NULL válidos.
- **Comparación textual:** `COLLATE NOCASE` no tiene equivalencia universal. Definir explícitamente normalización/collation compatible con los identificadores existentes y revisar unicidad antes de migrar.
- **Patrones:** los 3 usos de `GLOB` expresan validación de caracteres; traducirlos a expresiones regulares o predicados por motor sin cambiar alfabeto, sensibilidad a mayúsculas ni tratamiento de NULL.
- **Backfill legacy:** la migración con `printf('%064d',0)`, concatenación y `MAX(a,b)` debe reescribirse con expresiones portables y preservar exactamente el identificador determinista, la huella de 64 caracteres y la fecha de finalización.
- **DDL no transaccional:** MySQL/MariaDB pueden confirmar implícitamente DDL. Cada paso remoto deberá tener journal de migración, precondiciones, detección de estado parcial y estrategia de reanudación. No se puede reutilizar sin cambios el bucle SQLite que envuelve cada bloque en una transacción.

## Auditoría estática adicional de servicios

Se revisaron en la rama indicada los servicios de subastas, analítica, bancos, bazar, empresas, mercados, tiendas de jugador, vitrinas, bolsa, comerciantes, tesorería, economía, y stores de monedas, integridad, mailbox, jugadores, ledger, operaciones, outbox, nodos, locks y SQL.

La primera muestra no detectó usos directos de `INSERT OR REPLACE`, `INSERT OR IGNORE`, `ON CONFLICT`, `PRAGMA`, `GLOB`, `COLLATE NOCASE`, `AUTOINCREMENT`, `REPLACE INTO`, `IFNULL` ni `printf` en las rutas de servicio examinadas. Una pasada posterior completa sí encontró un `ON CONFLICT` directo en `SinkSettings`; ya fue reemplazado por `Sql.execUpsert`. Las excepciones SQLite que permanecen son:
- `Currencies`: referencia a `sqlite_master` en la rama de introspección SQLite; el código también dispone de ruta basada en `DatabaseMetaData`.
- `IntegrityAuditor`: `GLOB` en predicados específicos del dialecto SQLite.

La expresión `MAX(CAST(SUBSTR(id,2) AS INTEGER))` encontrada en `BankService` es una agregación de una sola expresión, no la función escalar SQLite `MAX(a,b)`. Las búsquedas heurísticas de texto no sustituyen una revisión semántica completa de todas las sentencias SQL, parámetros, locks y transacciones.

La auditoría posterior detectó y corrigió tres excepciones de portabilidad que no deben volver a introducirse:
- `SinkSettings` tenía un `ON CONFLICT` directo; ahora usa `Sql.execUpsert` con target explícito.
- `IntegrityAuditor` usaba `CONCAT` directamente; ahora usa `SqlDialect.concat`, que genera `CONCAT(...)` en MySQL/MariaDB y `||` en SQLite/PostgreSQL.
- Los identificadores de auditoría se convertían con `CAST(... AS TEXT)` y la secuencia de cuentas con `CAST(... AS INTEGER)`; ahora usan `SqlDialect.castText/castInteger` para emitir `CHAR`/`SIGNED` en MySQL/MariaDB y los tipos correspondientes en SQLite/PostgreSQL.
- `JoinListener`, `ClusterEvents`, `ClusterJobGuard`, `Ledger`, `OperationStore`, `CompanyService` y `TraderService` ya no consultan la configuración Bukkit desde callbacks de transacciones; consumen snapshots seguros de la identidad/configuración de cluster. Los límites y tasas usados por `OrderBook`, `StockService`, `PShopService`, `TreasuryService`, `SinksModule` y `ShowcaseService` se capturan antes de entrar al escritor SQL. `MarketService` conserva una `ZoneId` validada en su construcción. Los cambios de identidad/heartbeat del cluster requieren reinicio.

Estas correcciones son de código y auditoría estática; no habilitan MySQL/MariaDB ni sustituyen el port completo de DDL, triggers y journal de migración.

## Orden de trabajo requerido antes de habilitar proveedores

1. Construir una representación de esquema versionada por dialecto, sin reescritura regex del SQL SQLite.
2. Portar tablas, constraints, claves foráneas, identities e índices, preservando tipos y claves.
3. Portar las 93 reglas de integridad y verificar equivalencia de INSERT/UPDATE/DELETE.
4. Diseñar migraciones remotas reanudables, especialmente para DDL con commit implícito.
5. Auditar cada sentencia SQL de los 139 archivos Java de producción, incluidos locks, generated keys, paginación, orden decimal, timestamps y upserts.
6. Revisar todos los índices únicos de cada tabla usada por `ON DUPLICATE KEY UPDATE`; MySQL/MariaDB no permiten limitar el conflicto a un target concreto.
7. Sólo entonces registrar el backend en `StorageBackends` y habilitar el modo cluster.

### Verificación de integridad del esquema remoto

El preflight remoto compara las claves foráneas con el inventario de migraciones. En PostgreSQL también verifica las acciones `ON DELETE`/`ON UPDATE`, rechaza constraints diferibles, índices no válidos/no listos/no vivos, Row-Level Security y triggers adicionales o ausentes; compara el evento, el cuerpo y los atributos de cada función de integridad (PL/pgSQL, invoker, VOLATILE, sin argumentos ni configuración de sesión), preservando los literales. Las restricciones `CHECK` requeridas se verifican por nombre, estado validado, columnas referenciadas y expresión normalizada contra el DDL traducido; también se rechazan `CHECK` adicionales en tablas del plugin. La comparación de índices conserva la dirección `DESC`, expresiones `NOCASE` y el contenido de identificadores/literales entre comillas. MySQL/MariaDB también deben mantener `foreign_key_checks` activo; además se verifica InnoDB, compatibilidad de tipos/collations en las columnas referenciadas y ausencia de índices únicos por prefijo o sobre TEXT.

## Estado operativo

La selección de proveedor sigue bloqueada a SQLite y el modo cluster sigue deshabilitado. Los drivers JDBC y las clases de conexión remota son infraestructura preliminar; no representan soporte remoto funcional. No se han ejecutado builds, tests, simulaciones ni CI.

### Resolución específica de índices parciales para MySQL/MariaDB

Los 11 índices parciales del esquema sólo indexan claves donde `operation_id`, `delivery_key` o `claim_token` no es NULL. En estas definiciones, la condición puede conservarse en MySQL/MariaDB mediante un índice UNIQUE ordinario sobre las mismas columnas: ambos motores permiten múltiples entradas NULL en un índice UNIQUE y siguen rechazando duplicados no-NULL. Esto evita introducir columnas generadas o triggers adicionales para esos 11 casos. Esta equivalencia sólo es válida para estos predicados y columnas nullable concretos; no debe generalizarse a otros índices parciales.

Índices inventariados:
- `idx_pending_delivery_key` — `pending_items(delivery_key)`
- `idx_pending_claim_token` — `pending_items(claim_token)`
- `idx_tx_operation_id` — `transactions(operation_id)`
- `idx_trade_log_operation` — `trade_log(operation_id)`
- `idx_auction_operation` — `auctions(operation_id)`
- `idx_auction_bid_operation` — `auction_bids(operation_id)`
- `idx_dividend_operation` — `dividends(operation_id)`
- `idx_stock_trade_operation` — `stock_trades(operation_id)`
- `idx_payroll_log_operation` — `payroll_log(operation_id)`
- `idx_company_inventory_operation` — `company_inventory_ledger(product_id,kind,operation_id)`
- `idx_bank_interest_operation` — `bank_interest_runs(operation_id)`

Para PostgreSQL se conserva el predicado parcial original. Para MySQL/MariaDB se debe emitir el índice UNIQUE completo y confirmar que las columnas marcadas admiten NULL en el DDL final. La migración debe fallar de forma explícita si una futura modificación cambia esa nulabilidad.

### Reescrituras de expresiones identificadas

- `GLOB '*[^A-Z0-9_]*'` y `GLOB '*[^0-9a-f]*'`: predicados regex equivalentes, con comprobación explícita de NULL y sensibilidad de caracteres.
- `printf('%064d',0)`: literal determinista de 64 ceros; no requiere función de formato.
- `MAX(ts,1)` y `MAX(created,1)`: PostgreSQL usa `CASE` + `GREATEST` para preservar el `NULL` de SQLite; MySQL/MariaDB pueden usar `GREATEST`, que también devuelve `NULL` si algún argumento es `NULL`. No confundir estas llamadas escalares de dos argumentos con la agregación SQL `MAX(expression)`.
- `||` para construir los tombstones legacy: PostgreSQL/SQLite lo conservan; el helper `SqlDialect.concat` emite `CONCAT` en MySQL/MariaDB para evitar depender de `PIPES_AS_CONCAT`.
- `COLLATE NOCASE` del índice no único `idx_players_name`: se auditó el acceso a `players` en los 142 archivos Java de producción. La única búsqueda por nombre usa `SqlDialect.lower()` con plegado ASCII explícito; los demás joins/updates usan UUID. Ninguna consulta depende del orden o de la comparación de la collation del índice. Por ello MySQL/MariaDB crea el mismo índice no único sobre `players.name` con collation binaria NO PAD; no se aplica esta excepción a otros índices NOCASE ni a índices UNIQUE.

Estas traducciones son decisiones de implementación documentadas; aún no están implementadas ni ejecutadas contra servidores reales.

## Call sites de upsert/insert-ignore revisados

Se inspeccionaron los call sites de `Sql.execIgnore`, `Sql.execUpsert` y `Sql.execUpsertIncrement` en los servicios de bancos, mercados, tiendas de jugador, bolsa, comerciantes y tesorería, además de `Ledger`.

| Tabla | Conflicto declarado | Clave única relevante observada | Riesgo MySQL/MariaDB |
|---|---|---|---|
| `balance_locks` | `owner_type,owner_id,currency` | PK compuesta | El no-op por duplicado conserva el comportamiento |
| `balances` | `owner_type,owner_id,currency` | PK compuesta | Upsert de `amount` sobre la misma clave |
| `bank_members` | `account,uuid` | PK compuesta | Otras claves únicas deben mantenerse revisadas si se agregan |
| `bank_interest_runs` | `account,period_key` | PK compuesta; además `operation_id` único nullable | Duplicado de `operation_id` en otro periodo provoca fallo controlado y rollback, no un pago silencioso |
| `market_limits` | `product_id,player` | PK compuesta | Upsert reemplaza ventana y contador |
| `pshop_managers` | `shop_id,uuid` | PK compuesta | Upsert actualiza nombre |
| `stock_history` | `company,ts` | PK compuesta | Upsert actualiza precio/volumen |
| `stock_index` | `ts` | PK | Upsert actualiza valor/volumen |
| `trader_bindings` | `npc_key` | PK | Upsert cambia trader asociado |
| `trader_uses` | `offer_id,player` | PK compuesta | Incremento de usos y actualización de last_use |
| `trader_command_deliveries` | `operation_id,ordinal` | UNIQUE compuesta | Insert-ignore no-op sólo para la entrega ya existente |
| `reward_cooldowns` | `reward_id,player` | PK compuesta | Insert-ignore seguido de SELECT FOR UPDATE |
| `treasury_votes` | `project_id,voter` | PK compuesta | Upsert reemplaza voto y timestamp |

La tabla `bank_interest_runs` es el caso especial: tiene una segunda unicidad por recibo de operación. La lógica exige que el insert-ignore afecte exactamente una fila; cualquier colisión alternativa provoca excepción y revierte la transacción. Esto es importante porque MySQL/MariaDB no aceptan un target de conflicto específico en `ON DUPLICATE KEY UPDATE`.

Esta tabla refleja los call sites recuperados y sus claves declaradas en el esquema actual; no autoriza aún el registro de providers remotos. Antes de activar los motores, hay que cerrar el inventario completo de constraints únicos y probar la semántica de cada colisión en los tres motores.

### Call sites adicionales de recibos y coordinación

Se revisaron también `AnalyticsService`, `MailboxStore`, `OperationStore` y `OutboxStore`:

- `analytics(ts,currency)`: upsert contra PK compuesta `(ts,currency)`.
- `item_operations(operation_id)`: upsert contra PK `operation_id`; la ruta comprueba previamente el recibo existente y valida que coincidan propietario, huella, cantidad, baseline y estado antes de consolidar.
- `mailbox_quarantine(pending_item_id)`: insert-ignore contra UNIQUE `pending_item_id`; conserva una sola cuarentena por pending item.
- `economic_operations(operation_id)`: insert-ignore contra PK `operation_id`; después de una colisión se lee el recibo duradero y se valida fingerprint/kind para detectar reutilización de clave.
- `cluster_outbox(event_id)`: insert-ignore contra PK `event_id`; tras una colisión se compara el evento persistido para detectar colisión de identidad/payload.
- `cluster_consumer_receipts(event_id,consumer_id)`: insert-ignore contra PK compuesta.
- `cluster_outbox_deliveries(event_id,consumer_id)`: fanout insert-ignore contra PK compuesta.

No se identificó en estos call sites una segunda clave UNIQUE capaz de producir una colisión alternativa a la clave declarada, según las definiciones de tabla revisadas. Se debe volver a comprobar esta condición si el esquema añade constraints únicos.

## Inventario estructural del esquema

Conteo textual de las sentencias de `Migrations.java` observadas en esta rama (sirve para dimensionar el port; no sustituye un parser SQL):

- 68 declaraciones `CREATE TABLE IF NOT EXISTS` y 2 `CREATE TABLE` sin esa cláusula.
- 70 declaraciones `CREATE [UNIQUE] INDEX`.
- 33 patrones `ALTER TABLE ... ADD COLUMN`.
- 14 referencias `REFERENCES` declaradas.
- 10 restricciones `CHECK(...)`.
- 7 sentencias de backfill/actualización.
- 3 sentencias `INSERT` explícitas de migración.
- 1 eliminación/recreación de trigger.

El plan de migración no debe limitarse a traducir DDL. Las versiones históricas se ejecutan secuencialmente desde la versión guardada, por lo que un nuevo backend debe poder crear una base vacía y también actualizar bases existentes desde cada versión soportada. Para MySQL/MariaDB, donde los ALTER/CREATE pueden confirmar implícitamente, cada paso necesita estado durable por sentencia y reconciliación por introspección antes de reintentar. Un simple registro de versión por bloque no es suficiente si el proceso cae a mitad de un bloque no transaccional. Además, el DDL actual usa columnas `TEXT` como claves primarias/únicas y referencias; MySQL/MariaDB no admiten esos índices completos sobre `TEXT`, por lo que el port debe asignar `VARCHAR` acotados a todos los identificadores indexados y coordinar longitud, charset, collation y tipos FK sin truncar datos. Los índices únicos parciales pueden aprovechar la semántica de múltiples `NULL`, pero deben conservarse las condiciones exactas.

## Segunda pasada de auditoría Java (lectura estática)

Se amplió la búsqueda desde el primer conjunto de servicios a 80 archivos Java de producción seleccionados del núcleo, servicios y módulos (incluidos servicios de bancos, subastas, bazaar, compañías, mercados, tiendas, showcase, bolsa, comerciantes y tesorería). Se buscaron expresamente patrones SQLite-only y funciones de fecha/ID.

Hallazgos concretos:
- `Currencies.currencyColumns` mantiene `sqlite_master` y `pragma_table_info` exclusivamente en la rama `SQLITE`; para los motores JDBC remotos usa `DatabaseMetaData.getTables/getColumns`. El identificador dinámico de tabla/columna se valida con whitelist alfanumérica antes de interpolarlo.
- `IntegrityAuditor` mantiene tres usos de `GLOB` dentro de ramas específicas SQLite; las comprobaciones equivalentes para motores remotos deben conservarse como validaciones de aplicación o expresiones regex nativas, no retirarse.
- `SQLiteStorageBackend` concentra los `PRAGMA`, esperado para WAL, foreign keys, integrity checks y checkpoint.
- `Sql.insert` menciona `last_insert_rowid()` únicamente en su comentario explicativo; la implementación utiliza JDBC `Statement.RETURN_GENERATED_KEYS`.
- No se encontraron en los archivos de producción seleccionados usos de `INSERT OR REPLACE`, `INSERT OR IGNORE`, `ON CONFLICT` directo fuera de los helpers, `REPLACE INTO`, `IFNULL`, `datetime()` ni `julianday()` fuera de las expresiones explícitas del dialecto.

Alcance y limitación: esta pasada fue una búsqueda estática por patrones y lectura focalizada, no un análisis completo de cada consulta parametrizada ni una validación de ejecución. Los archivos GUI/API no incluidos en la selección y los SQL construidos dinámicamente todavía requieren revisión. No se considera cerrada la auditoría global.

## Inventario semántico de los 93 triggers

La extracción de los literales Java concatenados confirma que hay 93 triggers, todos `BEFORE` y todos con un único `SELECT RAISE(ABORT,...)` en el cuerpo. No hay triggers `AFTER`, ni cuerpos con escrituras auxiliares. Esto permite portar las mismas reglas con una implementación por motor sin alterar el momento en que se valida la operación.

Distribución por evento:
- 43 `BEFORE INSERT`.
- 4 `BEFORE UPDATE` sobre cualquier columna.
- 33 `BEFORE UPDATE OF ...` sobre columnas concretas.
- 13 `BEFORE DELETE`.

86 triggers tienen condición `WHEN`; 7 son bloqueos incondicionales. Las 42 expresiones de condición distintas se repiten entre los eventos INSERT/UPDATE correspondientes y se agrupan en:
- Relaciones padre/hijo: `NOT EXISTS` para evitar huérfanos y `EXISTS` para impedir borrar padres todavía referenciados.
- Reglas de integridad de balances, holdings, suministro de acciones y órdenes.
- Validación de recibos inmutables y transiciones permitidas de estados.
- Validación de entregas de inventario y comandos.

Estrategia de port preservando semántica:
- MySQL/MariaDB: un trigger por evento y tabla, `IF (<condición>) THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT=...; END IF`.
- PostgreSQL: una función PL/pgSQL por regla y un trigger que la invoque; la condición pasa a un `IF` dentro de la función porque los predicados SQLite con subconsultas no pueden copiarse ciegamente a la cláusula `WHEN` de PostgreSQL.
- `UPDATE OF` debe conservar exactamente la lista de columnas disparadoras.
- La conversión de `GLOB` y `IS NOT` requiere traducciones explícitas por motor. Los predicados `EXISTS/NOT EXISTS`, `COALESCE`, `TRIM`, `LENGTH` y `CAST` requieren revisar tipos y semántica nula por motor.
- Los triggers sólo deben marcarse aplicados después de consultar el catálogo y verificar nombre, tabla, evento y definición esperada. No basta con omitirlos ante un error de sintaxis.

El inventario hace el port abordable, pero no equivale a implementarlo. Los 93 triggers siguen siendo un bloqueo de habilitación remota hasta que existan las definiciones y migraciones reanudables de cada dialecto.

## Auditoría ampliada de los 138 archivos Java de producción

Se completó la pasada de patrones sobre los 138 archivos Java bajo `src/main/java` (82 del núcleo/servicios/módulos y 56 de API, GUI, menús y componentes). Esta pasada encontró un SQL SQLite-only fuera de los servicios que se habían priorizado inicialmente:

- `eco/EconomyMenus.java`: `INSERT OR IGNORE INTO tax_exemptions` en la creación de exenciones fiscales.

Corrección aplicada en el código:
- Sustituido por `Sql.execIgnore(..., "INSERT INTO tax_exemptions(...)", "subject,kind", ...)`, usando el helper dialect-aware y el índice único compuesto real de `tax_exemptions`.

Tras la corrección, el patrón `INSERT OR IGNORE` debe desaparecer de los call sites de producción. La búsqueda cubrió también `INSERT OR REPLACE`, `ON CONFLICT` directo, `PRAGMA`, `sqlite_master`, `GLOB`, `COLLATE NOCASE`, `AUTOINCREMENT`, `REPLACE INTO`, `IFNULL`, `printf`, `last_insert_rowid`, `datetime()` y `julianday()`. Los resultados restantes conocidos están limitados a ramas/implementaciones SQLite o expresiones explícitas del dialecto, según se detalla arriba.

Esta auditoría es estática y por patrones; no demuestra que cada SQL dinámico o cada diferencia de tipos, collation, locking y DDL sea equivalente. Los 138 archivos están cubiertos por esta pasada de búsqueda, pero la revisión semántica de todos los SQL generados y de todas las transacciones continúa siendo una condición para habilitar los motores remotos.

## Segunda pasada de fuentes de reloj en servicios

Se inspeccionaron los 13 archivos `*Service.java` para llamadas a `System.currentTimeMillis()`, `Instant.now()`, `LocalDateTime.now()` y `new Date()`.

Hallazgos:
- `MarketService.isOpen(...)` conserva el reloj local para presentación; la validación transaccional de compras/ventas convierte `Sql.now(tx)` a `markets.timezone`, evitando que dos nodos con relojes locales distintos acepten horarios diferentes.
- `TreasuryService` toma `System.currentTimeMillis()` para una caché local de cooldowns de recompensas cuando el modo cluster está desactivado. En modo cluster omite esa caché y lee/compara `last` contra `Sql.now(tx)` bajo la fila bloqueada en SQL. El reloj autoritativo compartido permanece en la base de datos.
- No aparecieron otras llamadas a esos relojes en los 13 servicios revisados.

La búsqueda se limita a esos métodos/servicios; las tareas de coordinación y heartbeat ya revisadas deben seguir usando el reloj SQL, y cualquier nuevo lease persistente debe hacerlo también.

## Restricción adicional del esquema MySQL/MariaDB: columnas TEXT indexadas

La inspección de las declaraciones de tablas muestra múltiples claves primarias, únicas y foráneas declaradas sobre columnas `TEXT` (por ejemplo, `players.uuid`, `currencies.id`, `balances(owner_type,owner_id,currency)`, `markets.id`, `companies.id`, `economic_operations.operation_id`, `cluster_outbox.event_id` y otras). PostgreSQL acepta `TEXT` en estas claves; MySQL/MariaDB no permiten usar una columna `TEXT` como clave completa sin prefijo y las claves foráneas exigen tipos/collations compatibles.

Por tanto, un port MySQL/MariaDB necesita un mapa de tipos explícito por columna, no un reemplazo global de `TEXT`:
- IDs, UUIDs, códigos, estados, tipos, claves de operación y nombres indexados deben convertirse a `VARCHAR(n)` con longitudes fundamentadas en validaciones de entrada y límites de dominio.
- Las columnas de una clave foránea deben usar exactamente tipos y collations compatibles con la columna referenciada.
- Los campos de payload, JSON serializado, descripciones, comandos y datos de ítems que no forman claves pueden seguir como `TEXT`/tipo largo.
- Las claves compuestas deben revisarse frente al límite de longitud de índice del motor/charset elegido; no se deben truncar ni usar índices de prefijo como sustituto de unicidad.
- Cualquier conversión de una base SQLite existente debe comprobar primero datos fuera de los nuevos límites y abortar sin truncar ni normalizar silenciosamente.

Esto afecta tanto a DDL inicial como a migraciones de columnas `ALTER TABLE` añadidas en versiones posteriores. Es otro motivo por el que no se debe activar MySQL/MariaDB mediante una traducción automática de `Migrations.java`.

## Requisitos de versión y capacidades del motor

El soporte remoto no debe aceptar cualquier servidor que responda al handshake JDBC. Antes de migrar o habilitar operaciones económicas, el backend debe validar capacidades reales:
- MySQL debe ser una versión que aplique realmente las restricciones `CHECK`; no basta con que el parser acepte la sintaxis.
- MySQL/MariaDB deben comprobar por conexión el enforcement efectivo de `CHECK` y foreign keys; PostgreSQL debe comprobar por conexión que los triggers no estén omitidos mediante `session_replication_role`. Todos deben confirmar savepoints, aislamiento `READ_COMMITTED`, locks de fila y claves generadas.
- MySQL/MariaDB deben confirmar InnoDB para todas las tablas económicas, sin motores no transaccionales.
- La codificación y collation de las columnas de claves/índices deben ser compatibles entre tablas padre e hija y preservar igualdad byte-exacta, incluidos acentos y espacios finales; en MySQL/MariaDB se exige collation binaria `NO PAD`.
- Debe verificarse el límite de tamaño de índices de InnoDB para la combinación de charset, row format y page size configurada.
- La comprobación de capacidades debe fallar cerrada antes de aplicar la primera migración si alguna regla de integridad pudiera ser ignorada o degradada.

No basta con `DatabaseMetaData.supportsTransactions()`: esa señal no confirma motor InnoDB por tabla, enforcement de CHECK, compatibilidad de collations ni equivalencia de triggers.

## Guardas de capacidades en el proveedor JDBC remoto

`RemoteJdbcStorageBackend.configure` aplica y vuelve a verificar `READ_COMMITTED` en cada conexión física, incluidas las conexiones lectoras por hilo; no depende sólo de que `initialize()` haya configurado la conexión escritora inicial.

Se reforzó `RemoteJdbcStorageBackend.initialize` para que la conexión remota falle cerrada antes de cualquier migración si el servidor no coincide con el dialecto declarado o no ofrece las capacidades JDBC mínimas:
- El nombre del producto debe corresponder al provider seleccionado.
- Se exigen MySQL 8.0+, MariaDB 10.2+ y PostgreSQL 12+.
- Para MySQL 8.0.x se exige patch 16 o posterior; para MariaDB 10.2.x se exige patch 1 o posterior, porque las versiones anteriores no aplican de forma fiable los `CHECK` que protegen el esquema.
- Si el driver no permite confirmar el patch en esas ramas de versión, la conexión se rechaza.
- Se exige que JDBC confirme soporte de integridad SQL, transacciones, savepoints, `READ_COMMITTED`, `SELECT FOR UPDATE`, generated keys y `ALTER TABLE ADD COLUMN`; el aislamiento se aplica y vuelve a comprobarse.

Estas guardas no equivalen a comprobar el motor de almacenamiento de cada tabla InnoDB ni sustituyen la verificación de triggers, collations e índices del esquema final. Tampoco habilitan providers: `StorageBackends` y `Db.open()` siguen bloqueando todos los motores remotos. `Migrations.run` sólo tiene una ruta inicial PostgreSQL; MySQL/MariaDB siguen rechazados y el port PostgreSQL aún no está habilitado por faltar la auditoría completa de consultas runtime y el proceso de backup/actualización.

## Fallos de rollback en transacciones runtime

Se endurecieron las rutas de transacción de escritura y lectura en `Db`: si una transacción falla antes de iniciar `COMMIT`, se intenta `rollback`; si el propio `COMMIT` falla, su resultado se trata como ambiguo y la conexión se descarta sin reusarla; si ese rollback falla, o si no se puede restaurar el estado de sesión después de un rollback correcto, la conexión escritora se descarta y `Db` deja de exponerla. Nunca se cambia a `autoCommit=true` después de un rollback incierto, porque algunos drivers JDBC podrían confirmar implícitamente los cambios pendientes. Las conexiones lectoras también se expulsan después de cualquier transacción fallida, en lugar de reutilizar una sesión cuyo estado no es confiable.

## Ciclo de vida de conexión durante fallos de arranque

Se corrigió el ciclo de vida de conexiones: si falla la configuración de una conexión remota o lectora (incluidos fallos unchecked), se cierra esa conexión; si falla el arranque del backend o una migración, `Db.open()` cierra la conexión recién abierta y el campo compartido vuelve a `null`. Si el cierre también falla, esa excepción queda adjunta como suppressed al fallo original. Esto evita dejar una conexión viva cuando el proveedor remoto rechaza capacidades o cuando una migración debe abortar de forma segura.

## Verificación posterior del esquema remoto

Se añadió `StorageBackend.verifySchema(Connection)`, invocado por `Db.open()` después de las migraciones. SQLite conserva su ruta de integridad propia; los proveedores remotos incluyen verificaciones fail-closed para el esquema que se haya creado:
- MySQL/MariaDB y PostgreSQL: deben existir todas las tablas, columnas e índices explícitos derivados del catálogo; los 12 índices UNIQUE deben conservar su unicidad y tabla propietaria. La verificación también compara el orden exacto de las columnas de cada índice contra el DDL de migraciones; un índice con el mismo nombre y unicidad pero con columnas reordenadas o sustituidas se rechaza. En PostgreSQL también compara el predicado de los índices parciales mediante `pg_get_expr`, y rechaza que un índice completo sustituya a uno parcial o viceversa. Para el índice `NOCASE`, compara además la expresión `LOWER(... COLLATE "C")` que produce el traductor, en lugar de tratarla erróneamente como una columna física ordinaria.
- MySQL/MariaDB: todas las tablas base del catálogo deben usar InnoDB.
- MySQL/MariaDB: se exigen collations binarias `NO PAD` para preservar igualdad byte-exacta, sensibilidad a mayúsculas/acentos y tratamiento de espacios finales de SQLite.
- PostgreSQL: exige UTF8 y locale de base de datos bytewise C/POSIX (incluidas variantes C.UTF-8); cada columna textual del plugin debe heredar esa collation o usar una collation C/POSIX determinista.
- MySQL/MariaDB: ninguna columna `TEXT`/variación `TEXT` puede formar parte de una clave única, ya que los índices de prefijo no preservan la misma unicidad.
- MySQL/MariaDB: las columnas de cada FK deben coincidir en tipo completo y collation con sus columnas referenciadas.
- PostgreSQL: se verifican tipos, nulabilidad, defaults y generación identity de todas las columnas (`TEXT`→`text`, `INTEGER`→`bigint`, `REAL`→`double precision`), y se rechazan columnas adicionales en tablas del plugin. Se comparan exactamente claves primarias, restricciones UNIQUE, claves foráneas y sus acciones; se rechazan constraints extra, índices UNIQUE no inventariados y CHECK adicionales. Cada CHECK requerido se compara por nombre, columnas y expresión normalizada con el DDL traducido. También se exige que las tablas sean permanentes/logged y que las collations textuales mantengan semántica bytewise. La verificación compara además la tabla, función, timing, evento, lista exacta de columnas `UPDATE OF` y alcance `FOR EACH ROW` de cada trigger contra la definición fuente de las migraciones. También inspecciona `pg_get_functiondef` y compara el cuerpo PL/pgSQL normalizado con el cuerpo que genera el traductor desde la regla SQLite original, para detectar funciones reemplazadas por implementaciones vacías o alteradas. El catálogo esperado se construye recorriendo las migraciones en orden y aplicando `DROP TRIGGER`/recreaciones, de modo que se verifica la última definición activa y no una versión histórica ya sustituida.

Estas comprobaciones detectan degradaciones después de crear el esquema; no generan las migraciones ni sustituyen la verificación de las 93 reglas de triggers. Siguen siendo una defensa adicional y no una habilitación de los proveedores remotos.

La comprobación MySQL/MariaDB de índices únicos también rechaza cualquier índice único con `SUB_PART` (índice por prefijo), no sólo columnas TEXT. Un índice de prefijo sobre `VARCHAR` no puede sustituir la unicidad de la clave completa y podría permitir colisiones lógicas o rechazar valores válidos de forma distinta.

Las verificaciones posteriores también exigen que JDBC tenga una base de datos seleccionada en MySQL/MariaDB (`DATABASE()`) o un schema activo en PostgreSQL (`current_schema()`). Un catálogo nulo no puede producir una verificación vacía que se interprete como válida.

Nota de implementación del preflight: `check_constraint_checks` es una variable de sesión de MariaDB y se consulta en cada conexión física MariaDB (incluidas las lectoras); debe estar activa. Si el servidor/driver no expone la variable o no permite confirmar su valor, la conexión se rechaza. MySQL no expone esa variable: allí el enforcement de `CHECK` se garantiza exigiendo MySQL 8.0.16 o posterior. Ambos motores exigen además `STRICT_TRANS_TABLES` o `STRICT_ALL_TABLES` en el `sql_mode` de cada sesión para impedir coerciones y truncamientos silenciosos de valores persistidos.

La verificación de collation MySQL/MariaDB también exige ahora una collation binaria con atributo `NO PAD` para cada columna textual: rechazar únicamente collations `_ci` no basta, porque collations case-sensitive pueden seguir ignorando acentos o espacios finales. El preflight falla cerrado si el catálogo no permite confirmar ambas propiedades. PostgreSQL comprueba en cada conexión que `session_replication_role=origin`, ya que el modo `replica` puede omitir triggers aunque éstos estén habilitados en el catálogo.

## Port PostgreSQL inicial del catálogo de migraciones

Se añadió `PostgreSqlMigrationDialect` y se conectó a `Migrations.run` para el dialecto PostgreSQL. El traductor:
- Convierte `INTEGER PRIMARY KEY AUTOINCREMENT` a `BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY`, el resto de `INTEGER` a `BIGINT` (SQLite INTEGER es de 64 bits) y `REAL` a `DOUBLE PRECISION`.
- Conserva índices parciales PostgreSQL y convierte el índice `NOCASE` a un índice funcional sobre `LOWER(name COLLATE "C")`, preservando el plegado ASCII de SQLite y evitando que el locale amplíe la equivalencia Unicode.
- Traduce `GLOB` a regex anclada y case-sensitive con modo dot-all y collation `C` (para preservar coincidencia de saltos de línea y rangos ASCII independientes del locale, como SQLite), `IS NOT` a `IS DISTINCT FROM`, `MAX(a,b)` a `CASE` + `GREATEST`, preservando explícitamente `NULL` si cualquiera de los argumentos es `NULL` (PostgreSQL `GREATEST` por sí solo no conserva esa semántica de SQLite) y el `printf('%064d',0)` del backfill a su literal exacto.
- Convierte cada trigger SQLite validado (93/93 coinciden con la gramática actual) en una función PL/pgSQL y un trigger `BEFORE ... FOR EACH ROW`; la condición se ejecuta dentro de la función para permitir subconsultas, y `RAISE(ABORT)` se convierte en una excepción SQLSTATE `23514`. Emula `CREATE TRIGGER IF NOT EXISTS` sin reemplazar una función existente; los `CREATE TRIGGER` duplicados sin esa cláusula o nombres existentes en otra tabla fallan explícitamente.
- Convierte `DROP TRIGGER` a la forma PostgreSQL que requiere nombre de tabla. Las tablas de triggers se obtienen del catálogo de migraciones, y nombres ambiguos hacen abortar el port.
- Rechaza construcciones SQLite-only conocidas si sobreviven a la traducción.

Cada bloque de migración también revierte ante fallos SQL o unchecked (`RuntimeException`/`Error`). Si el rollback JDBC falla, no se vuelve a activar `autoCommit`, porque hacerlo podría confirmar accidentalmente una transacción cuyo estado no se pudo recuperar; el fallo original conserva el error de rollback como excepción suppressed y el arranque cierra la conexión. Si falla la propia llamada a `COMMIT`, el resultado se trata como ambiguo: no se intenta reutilizar la sesión ni restaurar `autoCommit`, y el arranque debe descartar la conexión física antes de continuar.

La ruta de migración PostgreSQL sólo admite un schema destino vacío para la instalación inicial: además de tablas, la guarda rechaza vistas, vistas materializadas, secuencias y tablas foráneas preexistentes (excepto la tabla `meta` que gestiona el plugin). Un advisory lock de sesión PostgreSQL serializa la instalación entre nodos y permanece adquirido a través de los commits por versión; la adquisición usa `pg_try_advisory_lock` y falla rápido si otra instancia está migrando, y una conexión perdida libera el lock automáticamente. DDL y avance de versión se ejecutan por bloque versionado dentro de transacciones PostgreSQL; una caída revierte el bloque completo. `meta.schema_install_state=IN_PROGRESS` permite reanudar una instalación inicial si el proceso cae entre bloques; sólo se marca `COMPLETE` después de aplicar todas las versiones, y una base que ya declara la versión final pero carece de ese marcador se rechaza. Las actualizaciones de un schema PostgreSQL ya completado quedan bloqueadas hasta que el operador realice y verifique una copia nativa: no se simula un backup local ni se continúa a ciegas. No se importa automáticamente una base SQLite existente a PostgreSQL.

**Estado:** el DDL PostgreSQL ya tiene una primera ruta de traducción integrada, pero esto no habilita el provider. Sigue pendiente la auditoría/port de cada consulta runtime sobre PostgreSQL, la revisión de semántica de tipos y constraints y la validación completa. MySQL/MariaDB todavía requieren su DDL y su journal/recovery para DDL no transaccional.


## Fase 6.1 — cierre de auditoría estática PostgreSQL

Estado: **cerrada en alcance de auditoría del esquema y preflight; PostgreSQL continúa deshabilitado**.

El preflight de PostgreSQL deriva su contrato de las migraciones y verifica tablas permanentes/logged, columnas exactas, tipos, nulabilidad, defaults, identidades BY DEFAULT, claves primarias y UNIQUE, orden/dirección de claves de índices, unicidad, expresiones NOCASE, predicados parciales, claves foráneas y acciones, CHECK por nombre/columnas/expresión, constraints validadas/no diferibles, índices válidos/listos/vivos, ausencia de RLS, encoding UTF8 y collations bytewise. También compara el inventario exacto de triggers y sus funciones, eventos, columnas UPDATE OF y literales.

La auditoría de compatibilidad SQL runtime de todos los servicios y la validación contra un servidor PostgreSQL real quedan fuera de este cierre y permanecen como bloqueos de habilitación. No se ejecutaron tests, builds, simulaciones ni conexiones de prueba, de acuerdo con la instrucción de posponer esas verificaciones.

Este cierre **no certifica soporte PostgreSQL ni autoriza activar el proveedor**. SQLite sigue siendo el único backend habilitado.


## Fase 6.2 — auditoría estática de consultas PostgreSQL

Estado: **cerrada en alcance de revisión estática; no equivale a validación en servidor real**.

Se revisaron los 139 archivos Java de producción buscando construcciones SQL específicas de SQLite y diferencias comunes de sintaxis. No se encontró SQL SQLite sin adaptar en las consultas de los servicios; las apariciones restantes están confinadas a ramas explícitas de SQLite o al traductor de migraciones. También se revisaron los usos de inserciones con claves generadas, INSERT IGNORE/upsert con objetivos de conflicto, y los SELECT FOR UPDATE: sus objetivos corresponden a claves únicas/primarias declaradas y los bloqueos se aplican a búsquedas de fila concreta.

Correcciones aplicadas:
- Se añadieron los aliases explícitos que PostgreSQL exige en las tablas derivadas de dividendos y dividendos automáticos de empresas.
- Se corrigió la consulta de matching del OrderBook para construir el orden decimal con el dialecto activo, manteniendo POSITION/SUBSTRING en PostgreSQL.
- Se cotejaron los destinos de INSERT IGNORE/upsert contra las claves primarias o restricciones UNIQUE declaradas: cuentas bancarias, cooldowns, órdenes de trader, outbox, recibos de consumidor, locks, límites de mercado, historial bursátil y hallazgos de integridad.
- El binder JDBC envía Double y Float como parámetros numéricos, necesario para la columna de ordenación pnum (DOUBLE PRECISION en PostgreSQL).
- La conversión de enteros conserva el ancho de 64 bits de SQLite.
- El reloj PostgreSQL trunca explícitamente a milisegundos, evitando el redondeo de CAST.
- Se documentó que las excepciones de triggers PostgreSQL abortan la transacción completa; las operaciones actuales dejan escapar el SQLException para que Db revierta la transacción, sin continuar dentro de una transacción abortada.
- El traductor rechaza más construcciones SQLite no portadas en futuras migraciones.

Quedan fuera de este cierre: validación de consultas contra un servidor PostgreSQL real y pruebas de concurrencia/durabilidad. PostgreSQL continúa deshabilitado hasta cerrar esos bloqueos y la validación final.


## Fase 6.3 — coordinación multiserver y fencing

Estado: **cerrada en alcance de auditoría estática y endurecimiento del código; multiserver continúa sin certificación operativa**.

Cambios aplicados:
- Cada transacción de escritura en modo clúster bloquea la fila de identidad de su propio nodo (cluster_nodes ... FOR UPDATE) y exige instancia actual, estado ONLINE y heartbeat reciente. Una instancia antigua no puede seguir escribiendo después de que otra reclame su identidad.
- El arranque ahora reclama la identidad del nodo después del bootstrap/migraciones del esquema y antes de cargar/sembrar divisas, recuperar el journal o ejecutar seeds de módulos. Los writes de arranque solo se permiten mientras el heartbeat esté sano y la transacción mantenga bloqueada la fila de identidad; antes del claim se rechazan todos los writes normales. Se vuelve a verificar el ownership después de la inicialización síncrona de módulos antes de habilitar dispatch.
- El bootstrap del registro de divisas y los seeds compartidos de empresas, Bazaar y la tienda Market se serializan con un bloqueo de fila sobre meta.schema_version; evita que dos nodos vean simultáneamente tablas vacías y compitan por insertar los mismos defaults.
- La recuperación de cachés y el dispatcher outbox se difieren hasta que todos los módulos registran listeners. Esto evita que un evento sea confirmado antes de que exista su consumidor local.
- Un heartbeat ya encolado revalida el estado stopped dentro de la transacción; no puede volver a marcar ONLINE un nodo después de que el apagado haya solicitado OFFLINE. Si falla la identidad, se invalida inmediatamente la caché de balances.
- Solo el heartbeat y el apagado limpio usan el canal interno txClusterControl; las operaciones normales, outbox y mantenimiento pasan por la validación de identidad.
- Los trabajos distribuidos verifican la identidad fresca antes y después de adquirir el lock, usan fencing tokens y mantienen la transacción SQL como límite de sus efectos.
- Los leases del outbox usan el UUID de proceso, no el server-id, como propietario. Claim, renovación, retry y ACK verifican la identidad actual bajo bloqueo de fila; retry y ACK rechazan leases vencidos. `Db` aplica además `lockCurrentInstance` al inicio de cada transacción normal, antes de ejecutar el callback, y mantiene bloqueada la fila `cluster_nodes` hasta commit/rollback; `txClusterControl` queda reservado al heartbeat y al apagado para evitar bloquear la recuperación de identidad. `ClusterJobGuard` adquiere lease y fencing dentro de esa misma transacción.
- El dispatcher renueva el lease antes de entregar el evento, comprueba la disponibilidad del clúster antes de ejecutarlo y espera a que se reconstruyan las cachés.
- La preparación de jugadores, limpieza de presencia y recompensas de entrada se difieren hasta que la recuperación de cachés termina.
- La recuperación por reconexión reconstruye cachés de divisas, empresas, productos/plantillas Bazaar, recompensas de tesorería, bindings de trader y showcases. Los cambios de empresas, Bazaar y recompensas publican invalidaciones transaccionales; StockModule también reconstruye la caché de empresas si CompanyModule está deshabilitado.
- El heartbeat periódico de presencia solo renueva filas cuyo server_id todavía pertenece a ese nodo; un servidor antiguo no puede sobrescribir la presencia creada por un join más reciente en otro nodo.
- El heartbeat registra la versión exacta del plugin. Los nodos activos con versiones distintas se rechazan; los primeros claims se serializan mediante meta.cluster:plugin-version.
- La limpieza de mantenimiento elimina presencia de jugadores cuyo nodo está OFFLINE, no ha reclamado una instancia o dejó de renovar el heartbeat; al reclamar un server-id abandonado se borran también las presencias de su proceso anterior. La tarea periódica solo renueva filas que todavía pertenecen al server-id local y no escribe mientras la recuperación está pausada.
- Una actualización de esquema PostgreSQL se rechaza mientras exista cualquier nodo marcado ONLINE/DRAINING. Todos los nodos deben apagarse limpiamente antes de aplicar migraciones.
- Se reforzaron bloqueos de fila en operaciones que compiten entre instancias: subastas y liquidaciones, matching/cancelación de órdenes, productos Bazaar y Market, inventario de tiendas de jugadores, ofertas de trader, cuentas bancarias, presupuestos/proyectos/subsidios de tesorería y empresas/bolsa.
- Los bloqueos de transferencias entre cuentas bancarias siguen orden estable por ID; las tiendas de jugadores bloquean primero la tienda y después el artículo para mantener un orden padre-hijo consistente.

Importante para operaciones: si un proceso se cae sin apagado limpio, su fila puede permanecer ONLINE. Antes de una actualización, confirma que el proceso está detenido y marca esa fila OFFLINE mediante el procedimiento operativo aprobado; no se hace takeover automático durante una migración.
No se debe hacer rolling upgrade desde builds legacy sin fencing: apaga todos los nodos antiguos antes de iniciar la nueva versión. Un nodo activo sin instance-id o con metadata incompatible bloquea el claim de forma deliberada.

El cierre estático cubre el ownership por UUID, bloqueo de identidad durante las escrituras, claims versionados, fencing monotónico, leases por consumidor, límites de reintento/dead-letter, recuperación de cachés y apagado. Los efectos externos y listeners Bukkit siguen siendo at-least-once; `recordConsumerReceipt` sólo proporciona deduplicación transaccional para efectos SQL que se registren en la misma transacción. Pendiente antes de habilitar PostgreSQL/clúster: validación real multi-nodo de contención, reinicio, partición de red, expiración de leases, fencing y recuperación. Los nodos legacy activos sin metadata de versión o sin instance-id se rechazan de forma fail-closed; un registro antiguo solo puede reclamarse cuando está OFFLINE o su heartbeat ya es obsoleto. Los proveedores remotos siguen deshabilitados.


## Fase 6.4 — MySQL y MariaDB

Estado: **auditoría y endurecimiento inicial en curso; proveedores deshabilitados**.

Hallazgos y cambios:
- El catálogo SQLite contiene 70 CREATE TABLE, 33 ALTER TABLE, 70 índices, 93 triggers y 10 grupos de restricciones CHECK; el port requiere cubrir todos esos objetos, no solo adaptar consultas.
- Migrations.runMigrations sigue rechazando MySQL/MariaDB. Existe un motor base de journal por sentencia, pero todavía no está integrado ni dispone del traductor/inspector requerido para recuperar DDL; el rechazo protege la base de datos mientras esos componentes se completan.
- SqlDialect.lower implementa plegado ASCII byte a byte con CAST AS BINARY y REPLACE, evitando el plegado Unicode de LOWER() que no coincide con SQLite NOCASE.
- La auditoría MySQL/MariaDB limita las comprobaciones a tablas de Source Economy y ahora compara tipos, nulabilidad, defaults, AUTO_INCREMENT, claves primarias/UNIQUE, índices adicionales y acciones de claves foráneas.
- Se endurecieron los requisitos de servidor: MySQL 8.0.16+ y MariaDB 10.8+; se mantienen verificaciones de InnoDB, modo SQL estricto, enforcement de FK/CHECK y collations binarias NO PAD.
- Los índices únicos parciales encontrados usan predicados IS NOT NULL; su port debe conservar la semántica de múltiples valores NULL permitidos por índices UNIQUE, y verificarse por catálogo.

Bloqueos restantes antes de habilitar:
- Se añadió `MySqlMigrationLock`, un primitive de lock de sesión compartido por MySQL/MariaDB basado en `GET_LOCK`/`RELEASE_LOCK`, con timeout acotado, validación de resultado y liberación idempotente. Aún no está conectado al arranque: debe envolverse alrededor del futuro journal/runner usando la misma conexión física que ejecuta el DDL.
- Se implementó `MySqlMigrationJournal` como motor base de journal: bootstrap de tablas `meta` y journal InnoDB, huellas SHA-256 por sentencia, estados `PENDING`/`RUNNING`/`APPLIED`, recuperación por inspector, reintento explícito de DML idempotente, registro de errores, validación de ordinales y avance monotónico de `schema_version`. Todavía no está conectado al runner ni puede recuperar DDL sin el inspector exacto.
- Se añadió `MySqlMigrationDialect` para traducir el subconjunto de triggers SQLite `RAISE(ABORT, ...)` a `SIGNAL SQLSTATE '45000'`, con `UPDATE OF` convertido a trigger `UPDATE` y validación de expresiones fail-closed. Traduce `GLOB` a regex binaria portable; rechaza collations NOCASE en índices salvo el único índice no único de jugadores ya auditado, y rechaza sintaxis no soportada. Aún no se ha conectado al runner ni se ha demostrado paridad de las 93 reglas.
- Integración del lock y del journal con `Migrations.run`, incluyendo preflight de versión/servidor y uso de la misma conexión física durante todo el ciclo. El primitive de lock y el motor base del journal ya existen, pero aún no se invocan en el arranque.
- Traductor DDL completo para tablas, columnas, índices funcionales/descendentes y triggers; UPDATE OF requiere emulación segura.
- Conectar el motor de journal ya implementado con el runner y completar la recuperación por tipo de DDL; el journal por sí solo no puede decidir si un objeto parcial está completo sin un inspector exacto.
- Verificación exacta de expresiones CHECK, expresiones de índices y cuerpos de triggers en information_schema.
- Auditoría de ON DUPLICATE KEY UPDATE/INSERT IGNORE: MySQL no permite indicar el objetivo de conflicto como SQLite/PostgreSQL y puede activar triggers de UPDATE o reaccionar a otra clave UNIQUE.
- Paridad de todas las consultas runtime y acciones FK con la semántica SQLite.

MySQL y MariaDB permanecen deshabilitados hasta cerrar estos puntos. No se ejecutaron pruebas, compilaciones ni simulaciones.

El contrato detallado de journal, recuperación ante caídas, inspección de catálogo y criterios de activación queda documentado en [MYSQL_MARIADB_MIGRATION_RECOVERY.md](MYSQL_MARIADB_MIGRATION_RECOVERY.md). Es una especificación de implementación, no un journal ya implementado ni una certificación de compatibilidad.


### Corrección del inventario de tablas para el port MySQL/MariaDB

La relectura directa de `Migrations.java` en el HEAD auditado confirma **70 sentencias CREATE TABLE en total: 68 con IF NOT EXISTS y 2 sin esa cláusula**, para 70 nombres de tabla distintos en el catálogo. Una frase anterior de esta auditoría indicaba 69 CREATE TABLE; ese total era incorrecto y queda sustituido por el conteo 70. Los demás conteos estructurales del inventario se mantienen: 70 índices, 33 ALTER TABLE y 93 definiciones de triggers.

Este ajuste es importante para MySQL/MariaDB: el traductor no puede considerarse completo hasta cubrir las 70 tablas y las 33 alteraciones históricas en orden de versión, tanto en instalación vacía como en upgrades. El conteo no implica que ya exista una representación DDL compatible ni que las migraciones puedan ejecutarse en esos motores. Los proveedores siguen rechazados antes de tocar la base de datos.


#### Avance del traductor de índices MySQL/MariaDB

Se añadió un parser fail-closed para sentencias `CREATE [UNIQUE] INDEX` del catálogo. Acepta únicamente claves compuestas de columnas identificadoras con orden ASC/DESC explícito u omitido; rechaza expresiones, collations y formas que no pueda inspeccionar sin ambigüedad. Las cláusulas `IF NOT EXISTS` se normalizan fuera del DDL resultante: la idempotencia debe decidirla el journal mediante inspección exacta, no una cláusula que MySQL no soporta.

El parser permite traducir índices únicos parciales únicamente cuando el predicado es una condición simple `columna IS NOT NULL` y esa columna forma parte de la clave. En ese caso, la semántica se conserva porque los índices UNIQUE de MySQL/MariaDB permiten múltiples claves NULL. Predicados parciales no únicos y predicados más complejos siguen rechazados; el índice no único `idx_players_name` dispone de una excepción auditada, pero cualquier otro índice NOCASE permanece bloqueado. Este avance no integra todavía el parser con el runner ni constituye verificación del catálogo real.

También se incorporó una inspección exacta de índices mediante `information_schema.statistics`: verifica tabla, unicidad, tipo BTREE, número y orden de columnas, y dirección ASC/DESC. Un índice con el mismo nombre pero distinta forma genera error; solo la ausencia devuelve `false`. La inspección cubre el subconjunto de columnas simples que el traductor acepta y no sustituye la auditoría de collations/expresiones que siguen rechazadas.

El inspector de triggers también puede comprobar el objeto completo: tabla destino, timing, evento y cuerpo traducido consultando `information_schema.triggers`. Un trigger preexistente con el mismo nombre pero distinta regla se considera conflicto, no éxito de recuperación. Para `UPDATE OF`, el evento catalogado se compara como `UPDATE` y el cuerpo conserva el predicado de la regla. La integración de este inspector con el journal y la comprobación de las 93 reglas siguen pendientes.

Se añadió además una comprobación de CHECK por nombre y tabla que compara la expresión traducida con `information_schema.check_constraints`, normalizando espacios y paréntesis externos redundantes sin alterar el contenido de literales. La comprobación falla ante expresiones vacías, comillas desbalanceadas o diferencias de regla. Aún debe conectarse con el catálogo de 10 grupos CHECK y con el inspector de tablas/journal; no implica que el DDL de creación ya genere estos nombres de forma uniforme.

El inspector de claves foráneas ahora puede verificar, por columna local, la tabla/columna referenciada y las acciones ON DELETE/ON UPDATE mediante `information_schema.key_column_usage` y `referential_constraints`. Trata `NO ACTION`/`RESTRICT` como equivalentes en InnoDB y rechaza destinos o acciones diferentes y referencias duplicadas. Falta generar el DDL FK en el traductor de tablas y ejecutar la verificación sobre el conjunto completo de `Migrations.expectedForeignKeys()`.

#### Bloqueo runtime específico: objetivo de conflicto en MySQL

La revisión de `SqlDialect.upsert`, `upsertIncrement` e `insertIgnore` confirma que MySQL/MariaDB no reciben el `conflictTarget`: `ON DUPLICATE KEY UPDATE` se dispara ante cualquier clave PRIMARY/UNIQUE que colisione. Por tanto, el helper no garantiza la semántica de SQLite/PostgreSQL cuando una tabla tiene más de una clave única. El comentario que restringe los callsites a su clave de aplicación no es una garantía ejecutable. Antes de habilitar el provider hay que auditar cada llamada y diseñar una operación que preserve el objetivo exacto y la concurrencia; no se debe considerar esta traducción como paridad cerrada. Los providers siguen bloqueados.

Corrección de seguridad adicional del traductor: `skipExistingTriggerIfRequested` ya no omite un trigger existente basándose únicamente en nombre y tabla. Cuando la migración declara `IF NOT EXISTS`, exige ahora que `triggerExistsAndMatches` confirme también timing, evento y cuerpo; cualquier trigger divergente detiene la migración. Esto evita que un objeto homónimo creado manualmente o por una versión distinta satisfaga el journal como si fuera el objeto esperado.

#### Inventario de triggers MySQL/MariaDB en el verificador de esquema

Se añadió un catálogo de sentencias de trigger finales derivado del orden real de `Migrations.STEPS` (los `DROP TRIGGER` eliminan definiciones anteriores y los duplicados `IF NOT EXISTS` deben ser idénticos). El verificador de esquema remoto MySQL/MariaDB ahora compara los triggers presentes en las tablas del plugin contra ese catálogo y exige para cada uno la coincidencia exacta de tabla, timing, evento y cuerpo traducido; también rechaza triggers adicionales en tablas del plugin. Esto refuerza la verificación de arranque, pero no habilita el provider ni sustituye la migración/recuperación DDL. No se ejecutaron pruebas ni compilaciones.

El verificador de esquema MySQL/MariaDB ahora también compara el inventario de CHECK constraints contra `Migrations.expectedCheckConstraints()`: rechaza restricciones inesperadas, exige todas las esperadas y valida la expresión traducida mediante `information_schema.check_constraints`. La ruta presupone que el futuro DDL remoto asignará explícitamente los nombres derivados del catálogo; hasta que el traductor de tablas lo haga, el provider continúa bloqueado. La verificación no se ha validado en servidores reales.

#### Auditoría estática de objetivos de conflicto SQL MySQL/MariaDB

Se cotejaron los callsites de `Sql.execIgnore`, `Sql.execUpsert`, `Sql.execUpsertIncrement` y el upsert directo de `Currencies` contra las claves del catálogo. Los objetivos usados corresponden a claves PRIMARY o UNIQUE declaradas: `economic_operations.operation_id`; `cluster_outbox.event_id`; recibos y entregas por sus claves compuestas; `meta.key`; `cluster_nodes.server_id`; `cluster_locks.lock_name`; `cluster_fences.resource_key`; `bank_members(account,uuid)`; `bank_interest_runs(account,period_key)`; `trader_command_deliveries(operation_id,ordinal)`; `reward_cooldowns(reward_id,player)`; `market_limits(product_id,player)`; `pshop_managers(shop_id,uuid)`; `trader_bindings.npc_key`; `trader_uses(offer_id,player)`; `treasury_votes(project_id,voter)`; `stock_history(company,ts)`; `stock_index.ts`; `players.uuid` y `currencies.id`. Estas tablas no declaran una segunda clave UNIQUE que pueda desviar el conflicto de los callsites revisados; en `trader_command_deliveries`, el id autogenerado no colisiona en una inserción normal. Por tanto, el riesgo de objetivo alternativo documentado para `ON DUPLICATE KEY UPDATE` no aparece en estos callsites actuales. La auditoría es estática: cualquier nueva clave UNIQUE o nuevo callsite debe volver a revisarse. `INSERT IGNORE` no se usa como traducción; `execIgnore` usa no-op `ON DUPLICATE KEY UPDATE` para no suprimir errores de datos.

El journal MySQL/MariaDB recibió una barrera adicional de integridad: ahora valida la nulabilidad del contrato (incluida la excepción histórica `meta.value` nullable), exige índices BTREE completos y ascendentes (sin prefijos) y rechaza índices adicionales o ausentes en ambas tablas de control. Esto evita aceptar estructuras homónimas que aparenten ser válidas pero alteren las garantías de unicidad o durabilidad. El motor sigue sin estar conectado al runner.

Corrección posterior basada en auditoría completa: el parser permite exclusivamente `idx_players_name` (no único, una sola columna `players.name`) como índice binario, porque ningún callsite depende de su collation ni de su orden. Cualquier otro índice NOCASE y todo UNIQUE NOCASE siguen rechazados.

#### Verificación exacta de los 70 índices del catálogo

Se añadió un catálogo de índices esperado derivado directamente de `Migrations.STEPS` y el verificador MySQL/MariaDB ahora inspecciona cada definición con `information_schema.statistics`: tabla, unicidad, BTREE, columnas completas (sin prefijos), cantidad/orden y dirección ASC/DESC. El inventario adicional sigue rechazando índices inesperados. La única excepción de collation es `idx_players_name`, cuyo uso real fue auditado; cualquier otro índice NOCASE permanece bloqueado. El catálogo solo se considerará cubierto cuando la traducción de tablas/índices y la inspección se validen en ambos motores.

La comparación de cuerpos de triggers se endureció para ignorar diferencias de capitalización de identificadores/palabras clave y formato de espacios, conservando exactamente el contenido de literales de texto. También normaliza el wrapper exterior `BEGIN ... END` que puede presentar el catálogo. Un cuerpo con literales distintos, condición diferente o instrucciones diferentes sigue siendo conflicto.

Ajuste de compatibilidad del journal: la columna `meta.value` permanece nullable, igual que el contrato histórico del esquema compartido y el verificador de columnas MySQL. La validación estricta de `NOT NULL` se aplica a las demás columnas de control, pero permite explícitamente esa columna heredada; el journal sigue validando que `schema_version` exista y sea un entero no negativo cuando se lee.

Corrección importante del journal: sus tablas de control ya no fijan `utf8mb4_bin` (PAD SPACE), que habría incumplido el requisito de comparación binaria NO PAD del provider. Antes de crear `meta` o el journal, el código selecciona una collation disponible de `utf8mb4` terminada en `_bin` y con `PAD_ATTRIBUTE='NO PAD'` desde `information_schema.collations`; si no existe, aborta antes de crear las tablas. Esto permite elegir la collation correcta según el motor sin concatenar nombres arbitrarios del servidor.

El journal ahora vuelve a leer las collations reales de todas sus columnas de texto después de `CREATE TABLE IF NOT EXISTS`; si `meta` o la tabla journal ya existían con otra collation (incluida una antigua PAD SPACE), se detiene en lugar de asumir que la creación idempotente las corrigió.

#### Primera capa del traductor DDL de tablas MySQL/MariaDB

Se añadió un traductor explícito para `CREATE TABLE` y `ALTER TABLE ... ADD COLUMN` del catálogo actual. Convierte `INTEGER` a `BIGINT`, `REAL` a `DOUBLE`, `INTEGER PRIMARY KEY AUTOINCREMENT` a `BIGINT AUTO_INCREMENT`, y `TEXT` a `VARCHAR(254)` cuando la columna participa en claves, índices o foreign keys; el resto se conserva como `LONGTEXT`. Las referencias inline se emiten como constraints `FOREIGN KEY` reales (no se confía en el comportamiento históricamente inconsistente de `REFERENCES` inline en MySQL), los CHECK de columna reciben nombres deterministas y sus expresiones pasan por el traductor fail-closed existente. Las tablas se crean como InnoDB y con la collation binaria NO PAD detectada en el servidor. El único índice NOCASE se traduce como índice binario tras auditar todos los callsites; el resto de índices NOCASE y cualquier UNIQUE NOCASE se rechazan. Se rechazan acciones `SET DEFAULT`, CHECK de tabla y cualquier DDL desconocido.

Esta capa es todavía una primitiva de traducción, no una migración activada: el runner sigue rechazando MySQL/MariaDB. Faltan el inspector exacto de tablas/columnas/constraints para recuperación después de cortes, la ejecución journalizada de los statements traducidos y la integración del bloqueo de sesión. No se ejecutaron pruebas ni builds.

El journal ahora exige que cada `executeVersion` corresponda exactamente a `schema_version + 1`, rechaza ordinales negativos y solo permite avanzar `schema_version` mediante una conexión viva en autocommit. La rutina valida también que no existan filas del journal de versiones futuras antes de ejecutar. Esto impide que un caller salte versiones o ejecute fuera de orden; el runner aún debe llamar primero a `ensureMetaTable` y mantener el mismo handle físico bajo `MySqlMigrationLock`.

Compatibilidad regex MySQL/MariaDB: el traductor de `GLOB` ya no genera `REGEXP_LIKE(..., 'c')`, porque esa función y su argumento `match_type` no forman parte de la sintaxis de MariaDB 10.8. Genera en su lugar el operador portable `BINARY expr REGEXP BINARY pattern`, que fuerza comparación sensible a mayúsculas sin depender de la firma exclusiva de MySQL. La equivalencia del motor regex sigue pendiente de validación en los dos servidores.

#### Traducción de migraciones de datos históricas

El traductor ya no reenvía DML desconocido a MySQL. Se agregó una whitelist de las sentencias de datos que existen en `Migrations.STEPS`: los `UPDATE` de normalización se conservan como operaciones idempotentes; `CAST(... AS NUMERIC)` se convierte a `DECIMAL(65,30)`; `MAX(x,1)` escalar pasa a `GREATEST(x,1)`; `printf('%064d',0)` se sustituye por el literal SHA-256 de 64 ceros; y las concatenaciones SQLite `||` se convierten a `CONCAT`. Los dos backfills `INSERT ... SELECT` se hicieron repetibles: el inventario usa una `operation_id` determinista respaldada por el índice único ya definido, y los recibos de intereses usan `NOT EXISTS` sobre el identificador determinista. Cualquier DML fuera de esa lista se rechaza.

El journal aún debe asignar `RETRY_IDEMPOTENT` a estas sentencias de datos y `INSPECT_OBJECT` solo a DDL con inspector exacto. Esta clasificación y su integración al runner siguen pendientes; no se habilitó el provider.

Se añadió un inspector de recuperación reutilizable para índices y triggers: verifica la definición completa del índice (incluyendo orden, unicidad y prefijos) y el trigger (tabla, timing, evento y cuerpo). Para `DROP TRIGGER`, el estado deseado se considera presente cuando el trigger ya no existe. Después se añadió el inspector exacto para `CREATE TABLE` y `ALTER TABLE ADD COLUMN`: compara engine/collation, inventario y tipos de columnas, nulabilidad, defaults, AUTO_INCREMENT, claves PRIMARY/UNIQUE, foreign keys con acciones y CHECK con expresión. Una tabla/columna existente pero divergente se trata como conflicto, nunca como éxito.

La auditoría de índices reconoce ahora una particularidad de InnoDB: puede crear un índice auxiliar no único para respaldar una foreign key cuando no existe un índice previo utilizable. El verificador solo permite ese caso si el índice tiene exactamente una columna, su nombre coincide con la columna o con el nombre determinista `fk_<tabla>_<columna>`, y la columna es una FK local declarada en el catálogo. No se acepta un índice auxiliar arbitrario ni uno compuesto/prefijado por esta excepción.

Se incorporó la construcción de planes MySQL/MariaDB por versión con claves de journal estables (`vN:sM`) y clasificación obligatoria de recuperación. DML whitelist recibe `RETRY_IDEMPOTENT`; triggers, índices, tablas y columnas con inspector exacto reciben `INSPECT_OBJECT`. Un statement sin traductor o política no puede entrar en el plan. El plan es una primitiva de preparación, todavía no lo consume `Migrations.runMigrations`.

Se añadió un ejecutor por statement que aplica primero el inspector: omite un índice o trigger solo si su definición coincide exactamente, ejecuta `DROP TRIGGER` solo cuando aún existe, y rechaza tablas/columnas preexistentes cuando todavía no hay inspector exacto. Esto evita que `CREATE TABLE IF NOT EXISTS` o un ALTER ambiguo se considere exitoso por la semántica silenciosa de MySQL. El ejecutor no está conectado al startup runner.

Se agregó la precondición de upgrade MySQL/MariaDB para detectar `cluster_nodes` en el catálogo seleccionado y bloquear la migración si algún nodo sigue en estado `ONLINE` o `DRAINING`. Se omite únicamente cuando la tabla todavía no existe en esa versión del esquema. La rutina está preparada para el runner, pero todavía no se invoca porque el provider permanece deshabilitado.

Se añadió una guarda de bootstrap MySQL/MariaDB: cuando no hay `schema_version`, rechaza cualquier tabla o vista distinta de `meta`, y rechaza claves ajenas dentro de `meta`. Un journal huérfano también bloquea el bootstrap. Así no se adopta silenciosamente una base con objetos existentes ni se intenta inicializar encima de una instalación parcial.

La recuperación de `CREATE TABLE` y `ALTER TABLE ADD COLUMN` ya no queda en modo manual: se comparan las columnas reales con el DDL de origen traducido y se validan las constraints presentes en esa sentencia. El journal puede resolver un corte ocurrido después de que el servidor aplicó el DDL pero antes de que se registrara `APPLIED`, siempre que la definición completa coincida. Si el objeto existe con una forma distinta, la migración aborta y no lo sobreescribe.

Preflight de capacidades del servidor: el backend rechaza MySQL anterior a 8.0.16 y MariaDB anterior a 10.8; comprueba que `foreign_key_checks` esté activo y que `check_constraint_checks` no esté deshabilitado cuando el motor expone esa variable (MariaDB). Esto evita aceptar CHECK parseados pero no aplicados, o relaciones que el servidor dejó de validar. La rutina se invoca al verificar el esquema y queda disponible para el futuro preflight anterior al DDL.

Para maximizar el tamaño de clave conservando índices utf8mb4 completos, las tablas del plugin y las tablas del journal usan InnoDB `ROW_FORMAT=DYNAMIC`; el preflight exige `innodb_page_size >= 16 KiB` e `innodb_strict_mode=ON`. El límite de 254 caracteres en columnas de texto indexadas permite cubrir el mayor índice compuesto actual (tres columnas de texto más columnas numéricas) dentro del límite de 3072 bytes de InnoDB de 16 KiB. `meta.key` mantiene su longitud contractual de 191.

#### Barrido de SQL de producción (142 archivos Java)

Se recorrieron los 142 archivos Java de `src/main/java` buscando construcciones SQLite no portables (`INSERT OR`, `ON CONFLICT`, `GLOB`, `COLLATE NOCASE`, `sqlite_master`, `PRAGMA`, `last_insert_rowid`, `RETURNING`, `strftime`, `CAST AS REAL/NUMERIC`, `MAX/MIN` escalares y concatenación `||`). Los usos encontrados fuera de migraciones pertenecían a ramas específicas de SQLite o a la implementación SQLite. Se detectó además un `ORDER BY CAST(min_amount AS REAL)` sin rama de dialecto en `EconomyMenus`; se reemplazó por `SqlDialect.castDecimal`, que usa `NUMERIC` en SQLite/PostgreSQL y `DECIMAL(65,30)` en MySQL/MariaDB. La búsqueda por nombre de jugadores también confirmó que el único índice NOCASE puede usar índice binario sin cambiar consultas actuales.

#### Integración de startup y runner MySQL/MariaDB

El camino de arranque ya está conectado: `Db.open` acepta `sqlite`, `mysql` y `mariadb`; `StorageBackends` construye los providers remotos desde `database.remote.*`; antes de migrar, el backend verifica producto/versión, InnoDB, page size, `ROW_FORMAT=DYNAMIC`, modo estricto y enforcement de FKs/CHECK. `Migrations.run` adquiere `GET_LOCK` en la misma conexión física, valida todos los planes y catálogos antes de DDL, protege bootstrap vacío/recuperable, bloquea upgrades con nodos activos, crea/verifica `meta` y el journal, ejecuta cada versión con inspección de objetos y avanza `schema_version` de forma monotónica. La recuperación de un bootstrap interrumpido permite únicamente tablas conocidas y vacías con journal válido. El historial del journal comprueba rangos, estados y cobertura completa de versiones ya confirmadas. Los providers permanecen opt-in (`database.provider` sigue en `sqlite` por defecto).

**Pendiente antes de declarar el soporte certificado:** ejecución de las pruebas de integración en servidores MySQL y MariaDB, validación de versiones/driver reales y corrección de cualquier diferencia que aparezca. No se han ejecutado builds, tests ni pruebas de servidor durante esta fase de código.

**Semántica de triggers `UPDATE OF`:** MySQL/MariaDB no tienen la cláusula SQLite `UPDATE OF columna`. El traductor usa el evento `UPDATE` y agrega un predicado con comparación null-safe `NEW.col <=> OLD.col` para que la regla solo se evalúe cuando cambie realmente alguna de las columnas declaradas. La única diferencia inevitable es una sentencia que incluya la columna en `SET` pero le asigne exactamente el mismo valor: SQLite dispara el trigger por la lista de columnas, mientras que MySQL/MariaDB no pueden observar esa lista desde el trigger. En actualizaciones que cambian el valor de una columna protegida, la condición se evalúa como en SQLite; las actualizaciones de otras columnas no disparan esa regla. La diferencia restante se limita a asignar explícitamente el mismo valor a una columna protegida: SQLite dispara el trigger por la lista `SET`, mientras que MySQL/MariaDB no pueden observar esa lista. Debe incluirse en la validación final de ambos motores.

#### Paridad de conflictos en escrituras runtime

Se endurecieron los helpers MySQL/MariaDB de `SqlDialect`: `INSERT IGNORE` no se usa porque puede degradar/truncar datos en ciertos modos; `ON DUPLICATE KEY UPDATE` ahora incorpora una guarda explícita sobre todas las columnas del conflict target. Si el duplicado procede de otra clave única, la guarda intenta violar la nulabilidad de la primera columna de la clave primaria declarada y la transacción falla en vez de modificar/ignorar una fila ajena. Los callsites actuales usan claves primarias no nulas. Los upserts rechazan además que una columna del conflict target aparezca entre las columnas actualizadas/incrementadas.

#### Equivalencia de triggers `UPDATE OF`

MySQL/MariaDB no exponen la lista de columnas del `SET` dentro de un trigger. Para no permitir que una asignación del mismo valor evada una regla, las reglas SQLite `UPDATE OF` se instalan como triggers `BEFORE UPDATE` que evalúan el predicado de integridad en cada actualización. Antes de crear cada trigger, el runner consulta las filas existentes con el predicado traducido y aborta si encuentra alguna que ya lo viole. Los predicados que dependen de `OLD` describen transiciones (por ejemplo, inmutabilidad) y se mantienen como tales; no se evalúan como invariantes estáticas. Esta adaptación es deliberadamente fail-closed y debe cubrirse en la validación final de ambos motores.
