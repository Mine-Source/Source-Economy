# Auditoría de portabilidad SQL remota

Estado: **implementación de MySQL/MariaDB integrada en código y disponible como proveedor opt-in; certificación en servidores reales pendiente**. SQLite continúa como predeterminado. PostgreSQL permanece deshabilitado.

Rama auditada: `work/phase1-p0`  
Fuente de esquema: `src/main/java/com/minesource/economy/core/Migrations.java`  
Versión observada: `Migrations.currentVersion() = STEPS.length`  
Inventario del catálogo: 34 bloques versionados.


> **Nota de vigencia (2026-12-27):** este archivo conserva snapshots históricos de auditorías anteriores. Las secciones antiguas que describen MySQL/MariaDB como no implementados, bloqueados a SQLite o con traducciones pendientes son contexto histórico y quedan supersedidas por el estado actual de la subfase 6.4 descrito arriba y en `docs/STORAGE.md` / `docs/MYSQL_MARIADB_MIGRATION_RECOVERY.md`. El código actual integra los proveedores MySQL/MariaDB opt-in, el traductor y el journal; no está certificado hasta ejecutar la matriz de validación real en ambos motores. Las limitaciones de visibilidad de metadatos de `information_schema` están documentadas al final de este informe.

## Seguimiento de la subfase 6.4 — MySQL y MariaDB

Estado: **código integrado; pendiente certificación real de ambos motores**.

### Ya existe en código

- Proveedores JDBC separados, configuración remota opt-in y TLS con verificación de certificado/hostname.
- Preflight de producto/versión, base dedicada, InnoDB, page size, ROW_FORMAT, modo estricto, enforcement de FK/CHECK y capacidades JDBC.
- Traductor DDL fail-closed para el catálogo: tablas, tipos, columnas, AUTO_INCREMENT, claves, FKs, CHECK, índices y triggers.
- Traducción de las 93 definiciones de triggers, incluida la adaptación conservadora de UPDATE OF y validación previa de filas.
- Journal InnoDB con fingerprints SHA-256, estados PENDING/RUNNING/APPLIED, recuperación por inspección exacta y avance monotónico de schema_version.
- Lock GET_LOCK en la misma conexión física que journal, DDL, inspección y avance de versión.
- Verificación de objetos exactos, columnas, orden, defaults, nulabilidad, índices, claves, FKs, CHECK, triggers, collation binaria NO PAD y engines.
- Auditoría estática de SQL runtime en los 142 archivos Java de producción; helpers de upsert, inserción idempotente, locks, generated keys, concatenación y plegado ASCII.
- Backups locales y restore limitados a SQLite; documentación de backup nativo para MySQL/MariaDB.

### Pendiente para cerrar la certificación

1. Ejecutar instalación limpia y upgrades en MySQL 8.0.17 o superior.
2. Ejecutar instalación limpia y upgrades en MariaDB 10.8 o superior.
3. Interrumpir DDL y DML en transiciones del journal y comprobar recuperación después de reinicios y pérdida de conexión.
4. Verificar triggers, CHECK, FKs, índices, collation, generated keys, operaciones económicas concurrentes y TLS con ambos drivers.
5. Corregir cualquier diferencia real y repetir la validación completa.
6. Si se habilitará cluster, validar dos o más nodos, heartbeats, leases, fencing, lock contention y failover.

### Regla de cierre

El trabajo de código de la subfase está integrado en esta rama. No se considera soporte certificado hasta completar y aprobar el runbook de MySQL y MariaDB en servidores reales. No ejecutar builds, tests ni simulaciones antes de terminar la implementación; las pruebas de servidor quedan para el cierre.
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

Nota de implementación del preflight: `check_constraint_checks` es una variable de sesión de MariaDB y se consulta en cada conexión física MariaDB (incluidas las lectoras); debe estar activa. Si el servidor/driver no expone la variable o no permite confirmar su valor, la conexión se rechaza. MySQL no expone esa variable: allí el enforcement de `CHECK` se garantiza exigiendo MySQL 8.0.17 o posterior. Ambos motores exigen además `STRICT_TRANS_TABLES` o `STRICT_ALL_TABLES` en el `sql_mode` de cada sesión para impedir coerciones y truncamientos silenciosos de valores persistidos.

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

Estado del código: **runner integrado y providers remotos opt-in; certificación en servidores pendiente**.

> Las notas anteriores a esta sección son snapshots históricos de las fases previas. Si alguna indica que MySQL/MariaDB estaban deshabilitados o que el journal no estaba integrado, queda supersedida por este estado vigente. PostgreSQL continúa deshabilitado.

### Alcance implementado

- `Db.open` y `StorageBackends` admiten `sqlite`, `mysql` y `mariadb`. SQLite sigue siendo el proveedor predeterminado. La conexión remota se configura con `database.remote.host`, `port`, `database`, `username`, `password` y `tls`.
- El startup ejecuta `verifyMigrationCapabilities` antes de DDL y `verifySchema` después. Se exigen MySQL 8.0.17+ o MariaDB 10.8+, InnoDB, `ROW_FORMAT=DYNAMIC`, page size mínimo de 16 KiB, `innodb_strict_mode`, modo SQL estricto y enforcement de claves foráneas/CHECK.
- `Migrations.run` despacha MySQL/MariaDB a `runMySqlMigrations`. El runner adquiere `GET_LOCK` y lo libera en la misma conexión física que usa el journal y el DDL. Los planes de todas las versiones se validan antes de empezar a modificar el esquema.
- Los `INSERT` de migración se clasifican `MANUAL_ONLY` para recuperación tras un resultado ambiguo: un `INSERT ... SELECT` podría duplicar filas si se repite después de perder la conexión. La primera ejecución sigue siendo automática; solo una interrupción con estado incierto exige reconciliación manual. Los `UPDATE` solo se reintentan si coinciden con una lista explícita de sentencias históricas cuya idempotencia fue revisada; un `UPDATE` nuevo o cualquier `DELETE` sin inspector específico bloquea el preflight.
- El journal InnoDB guarda fingerprint SHA-256, ordinal, clave estable, estado `PENDING`/`RUNNING`/`APPLIED`, intentos y errores. Valida forma, índices, nulabilidad, collation y continuidad histórica; permite recuperar DDL solo cuando el inspector confirma el objeto completo. El avance de `schema_version` es monotónico y compare-and-set.
- Antes de tocar el esquema, el runner también inventaría todos los triggers existentes: admite nombres y tablas presentes en todo el catálogo histórico de Source Economy, incluso triggers que una versión posterior elimina; cualquier trigger externo o reasignado bloquea el upgrade. Después, el journal comprueba el inventario activo exacto correspondiente a la versión aplicada.
- El preflight y la verificación posterior también rechazan rutinas almacenadas (procedures/functions) y eventos programados en el esquema remoto; no deben existir escritores SQL externos al ciclo de vida transaccional del plugin.
- La revisión estática del proveedor remoto eliminó una declaración duplicada del verificador CHECK que impedía compilar la clase; se conserva una única ruta compatible con el enforcement de MySQL y MariaDB.
- El bootstrap rechaza tablas desconocidas, instalaciones parciales no recuperables y metadata ajena. La recuperación inicial solo acepta tablas del catálogo conocidas y vacías con journal válido; incluso si el journal existe tras una interrupción, no se adoptan filas preexistentes sin versión aplicada. Los upgrades se bloquean si quedan nodos del clúster en `ONLINE` o `DRAINING`.
- El traductor fail-closed cubre el catálogo versionado: 70 tablas, 33 alteraciones, índices, claves primarias/UNIQUE, foreign keys con acciones, 10 grupos CHECK, triggers y backfills de datos whitelisted. No reenvía DDL/DML desconocido.
- Los inspectores consultan `information_schema` para comprobar columnas y orden, tipos, defaults, nulabilidad, identidad, engine/collation, claves, índices, foreign keys, CHECK y triggers. Un objeto homónimo pero divergente no satisface la recuperación.
- Las sentencias históricas de datos solo se reintentan cuando su traducción está identificada como idempotente. Los backfills que insertan recibos usan claves deterministas y `NOT EXISTS`.
- El provider remoto no programa backups locales ni expone `/eco backup` o `/eco restore`; los snapshots de archivos son exclusivos de SQLite. Para MySQL/MariaDB se deben usar backups nativos del motor.
- Los servicios runtime usan los helpers de `SqlDialect` para concatenación, casts, comparación ASCII, locks de fila y upserts. En MySQL/MariaDB `execIgnore` usa un INSERT normal y captura únicamente el error de duplicado 1062; extrae el nombre del índice que falló, exige que coincida con un índice UNIQUE cuyas columnas sean exactamente el conflict target y confirma la fila mediante una lectura bloqueante actual. Una colisión en otro índice único nunca se convierte en no-op. Así no dispara triggers UPDATE. Los upserts que sí deben actualizar usan `ON DUPLICATE KEY UPDATE` con una guarda para que una colisión en otra clave única falle. Los callsites de upsert apuntan a claves primarias no nulas. `bank_interest_runs` también tiene un índice único por `operation_id`; su `execIgnore` solo ignora el error si la fila de la clave primaria declarada existe, y propaga una colisión exclusiva de `operation_id`.
- Se hizo un barrido estático de los servicios SQL de subastas, analítica, bancos, bazaar, compañías, economía, tiendas de jugadores, escaparates, sinks, bolsa, comercio, traders, tesorería, vault y los stores de clúster/mailbox/operaciones/outbox, además de `Sql`, `Currencies` e `IntegrityAuditor`. `AuctionService` e `IntegrityAuditor` mantienen ramas explícitas por dialecto. `SinkSettings` conserva el comportamiento ASCII case-insensitive de SQLite usando `SqlDialect.lower()` antes de `LIKE`. `Currencies` limita `sqlite_master` y `pragma_table_info` a SQLite y usa `DatabaseMetaData` para los proveedores remotos. Las expresiones `GLOB` de `IntegrityAuditor` también están limitadas a SQLite. En las rutas MySQL/MariaDB inspeccionadas no quedan construcciones SQLite-only sin una rama de traducción o sustitución: `COLLATE NOCASE`, `INSERT OR IGNORE`, `INSERT OR REPLACE`, `ON CONFLICT`, `last_insert_rowid`, `RETURNING`, `GLOB`, `PRAGMA` y funciones SQLite de fecha.

### Semántica de triggers `UPDATE OF`

SQLite puede observar qué columnas aparecen en `SET`; MySQL/MariaDB no. El port instala estas reglas como `BEFORE UPDATE` y evalúa el predicado de integridad en cada actualización, en lugar de comparar únicamente `OLD` y `NEW` (lo que permitiría evadir una regla asignando el mismo valor). Antes de crear cada trigger, el runner consulta las filas existentes usando el predicado traducido y aborta si encuentra alguna que ya lo viole. Los predicados dependientes de `OLD` que representan transiciones, como la inmutabilidad de una delivery key, se mantienen como reglas de transición.

Esta adaptación es deliberadamente conservadora: debe confirmarse con datos reales que no existan filas heredadas incompatibles y que los motores ejecuten los triggers con la semántica esperada.

### Pendiente antes de cerrar la fase

1. Ejecutar las pruebas de integración en **MySQL y MariaDB reales**, incluyendo instalación limpia, upgrades desde versiones anteriores, recuperación después de interrumpir DDL/DML, claves, triggers, CHECK, collation y operaciones económicas concurrentes.
2. Verificar los drivers y las versiones exactas de servidor soportadas, incluidos TLS/validación de certificados y permisos mínimos del usuario SQL.
3. Corregir cualquier diferencia que aparezca en esas pruebas y repetir la validación completa.
4. Validar multi-nodo con dos o más instancias, lock de migración, heartbeats, leases, fencing y recuperación tras desconexiones si se va a usar `database.cluster.enabled`.

No se han ejecutado builds, tests, simulaciones ni pruebas de servidor en este tramo, de acuerdo con la instrucción de posponerlas hasta cerrar el trabajo de código. La compatibilidad está integrada en código, pero no debe anunciarse como certificada hasta completar las pruebas reales de ambos motores.



#### Barrido adicional de SQL runtime (actualización)

Se extendió la búsqueda estática a los 142 archivos Java de producción presentes en esta rama, incluyendo GUI y API, y se revisaron los call sites Sql.* encontrados fuera de los servicios principales. Esto actualiza la limitación histórica indicada arriba: GUI/API ya no quedan fuera de la búsqueda por patrones.

Correcciones adicionales aplicadas:
- PlaceholderData, SinkSettings y SinksModule consultaban o escribían meta.key sin quoting. Ahora usan SqlDialect.quoteIdentifier("key"); también se corrigieron ClusterNodeStore y StockService. El traductor DDL y el journal mantienen el quoting específico de MySQL/MariaDB.
- SqlDialect ahora quotea los identificadores de asignación de ON DUPLICATE KEY UPDATE y upsertIncrement; el parser de execIgnore acepta columnas entrecomilladas.
- IntegrityAuditor y el traductor de migraciones usaban expresiones regex sobre cadenas BINARY. Se sustituyeron por REGEXP_LIKE(..., 'c') para preservar sensibilidad a mayúsculas sin depender del soporte de regex sobre cadenas binarias.
- Se confirmó que las expresiones de concatenación y orden decimal de AuctionService y EconomyService tienen ramas específicas para MySQL/MariaDB; las consultas adicionales de API, GUI, sinks y vigilancia usan SQL portable o helpers del dialecto.

El barrido sigue siendo estático: no sustituye una compilación, pruebas automatizadas ni las pruebas de integración en servidores reales. No se ejecutó ninguna de ellas; quedan reservadas para el cierre de la fase.

- El descubrimiento de referencias de moneda ahora se limita a las tablas del catálogo de Source-Economy; no inspecciona ni modifica tablas ajenas que compartan el mismo schema SQL. `balance_locks` queda fuera del re-key de configuración: al borrar una moneda se eliminan sus locks obsoletos, evitando colisiones con locks de la moneda destino que `Ledger.add` pudo crear durante la conversión.

- La eliminación de monedas ahora excluye también las tablas históricas de subastas, ejecuciones de intereses bancarios y hallazgos de auditoría de escrow; no reescribe la moneda con la que ocurrieron hechos pasados.

### Visibilidad de metadatos y privilegios del usuario SQL

La comprobación de rutinas y eventos consulta `information_schema.routines` y `information_schema.events`. Esas vistas están sujetas a las reglas de visibilidad del motor y de la cuenta conectada: una consulta vacía no demuestra por sí sola que no existan objetos que la cuenta no puede ver. Por tanto:

- El schema debe ser dedicado exclusivamente a Source Economy y no debe contener rutinas ni eventos creados por otros componentes.
- La cuenta JDBC debe tener visibilidad de metadatos suficiente para enumerar todas las rutinas y eventos del schema, además de los privilegios DDL/DML necesarios para ejecutar las migraciones y operar el plugin.
- No se debe interpretar un resultado vacío de esas vistas como prueba de ausencia global si el DBA ha restringido la visibilidad de metadatos.
- La cuenta no debe compartir credenciales con aplicaciones que creen objetos SQL ajenos ni concederse privilegios globales innecesarios. El DBA debe validar los grants efectivos para la versión concreta de MySQL/MariaDB.

El plugin falla si encuentra objetos visibles no admitidos, pero no puede demostrar la ausencia de objetos ocultos por permisos. Esta limitación se debe incluir en cualquier checklist de despliegue y revisión de seguridad.
