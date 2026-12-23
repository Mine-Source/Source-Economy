# Almacenamiento y coordinación

## Estado de soporte

- **SQLite:** soportado para una única instancia de Minecraft. El archivo `plugins/SourceEconomy/data/economy.db` pertenece exclusivamente a ese servidor.
- **MySQL / MariaDB / PostgreSQL:** previstos por la abstracción de almacenamiento, pero todavía no habilitados. Faltan dialectos SQL, migraciones equivalentes y verificación de las garantías transaccionales.
- **Redis:** Pub/Sub opcional ya implementado como señal de activación para despertar el dispatcher. El polling SQL continúa como fallback y la pérdida de mensajes Redis no pierde eventos. Redis no es fuente de verdad ni almacena saldos; caché distribuida con invalidación/versionado sigue pendiente.
- **Modo cluster:** permanece deshabilitado. El plugin rechaza activarlo con SQLite para impedir que varias instancias compartan por error un archivo local.

No configures dos servidores contra el mismo archivo SQLite ni declares una economía compartida hasta que exista un proveedor SQL compartido habilitado.

## Arquitectura implementada

- `StorageBackend` separa la apertura/configuración de conexiones y checkpoints del coordinador `Db`.
- `Sql.bind(...)` envía valores `Boolean` mediante `PreparedStatement.setBoolean`, evitando codificar la representación numérica de un booleano en el helper JDBC.
- `balance_locks` mantiene una fila estable por cuenta/moneda. `Ledger.add` y `Ledger.set` adquieren `SELECT ... FOR UPDATE` sobre esa fila antes de leer/modificar el saldo; transferencias y liquidaciones adquieren todas sus cuentas en orden lexicográfico para evitar deadlocks entre instancias. En SQLite, el dialecto omite `FOR UPDATE` y se conserva el escritor serializado local.
- `Tx.savepoint(...)`, `release(...)` y `rollbackTo(...)` usan la API JDBC `Savepoint` (`Connection.setSavepoint`, `releaseSavepoint` y `rollback(Savepoint)`), no sentencias SQL de savepoint específicas del motor.
- `Sql.insert(...)` solicita claves generadas mediante `Statement.RETURN_GENERATED_KEYS`; ya no depende de `last_insert_rowid()` ni de una segunda consulta sobre el estado implícito de la conexión. Cada proveedor compartido deberá implementar y conservar esta semántica JDBC.
- `SQLiteStorageBackend` conserva WAL, foreign keys, busy timeout y conexiones de lectura `query_only`; también verifica sus propios archivos de backup (`integrity_check`, versión de esquema y `foreign_key_check`). `Db` delega esa verificación al backend en lugar de cargar directamente el driver SQLite.
- Las migraciones de SQLite siguen siendo versionadas y se ejecutan antes de habilitar los módulos.
- `cluster_outbox` conserva el evento canónico y `cluster_outbox_deliveries` crea una entrega/lease independiente para cada servidor con heartbeat reciente. El servidor productor se incluye incluso si todavía no completó su primer heartbeat programado. El consumidor debe deduplicar usando `event_id`.
- Cada recibo económico completado genera un evento `ECONOMIC_OPERATION` en la misma transacción que el recibo. Si no se puede persistir el evento, tampoco se confirma esa transacción.
- Cada mutación de saldo (`Ledger.add`/`Ledger.set`) genera `BALANCE_INVALIDATE` y sus entregas por nodo en la misma transacción del saldo. El consumidor elimina la clave local de `Ledger.CACHE`; los saldos nunca se replican por Redis ni por el payload del outbox. La invalidación también llega al productor para que no conserve una lectura en caché indefinidamente. Si un nodo pierde acceso al SQL compartido y luego recupera el heartbeat, vacía toda su caché local para reconciliar cualquier invalidación que no pudo recibir durante la desconexión.
- `cluster_consumer_receipts` permite registrar una deduplicación por evento/consumidor dentro de la misma transacción SQL del efecto local. `OutboxStore.recordConsumerReceipt(...)` devuelve `false` si ya existe el recibo; debe llamarse en la misma `Tx` que modifica los datos. Esto no hace exactly-once una llamada externa ni un evento Bukkit.
- `cluster_locks` conserva leases con tokens de fencing monotónicos y `cluster_fences` mantiene el último token aceptado por recurso. El consumidor debe llamar `DistributedLockStore.fence(...)` en la misma transacción que su escritura protegida; un token antiguo no puede retroceder el watermark. El lock por sí solo no garantiza exclusión frente a procesos pausados.
- `cluster_nodes` guarda presencia/heartbeat, pero un heartbeat vencido no demuestra por sí solo que un servidor haya muerto.
- Redis publica únicamente el identificador del evento después del commit. Sus mensajes pueden perderse o duplicarse; el dispatcher siempre reclama el evento desde SQL.

## Contrato de entrega

El outbox ofrece **at-least-once**, no exactly-once. Un proceso puede ejecutar un efecto externo y caer antes de confirmar el evento; por eso el consumidor debe hacer el efecto idempotente usando el identificador estable del evento. Cada nodo online recibe su propia entrega; los nodos offline al producirse el evento deben reconstruir su caché/estado desde SQL al reconectar. El dispatcher entrega `ClusterOutboxEvent` en el hilo principal y confirma que el evento Bukkit fue emitido; esto **no** confirma que cada listener haya completado su efecto externo. Los listeners deben ser breves y observacionales. Para efectos SQL propios, deben registrar `recordConsumerReceipt(...)` en la misma transacción que el efecto. No uses el evento Bukkit como una cola de trabajos con garantía de ejecución exitosa. Una entrega marcada `DEAD` requiere intervención/observabilidad, no se considera procesada correctamente. Tras reconciliar el efecto, puede inspeccionarse con `OutboxStore.listDeadDeliveries(...)` y reintentarse mediante `OutboxStore.requeueDeadDelivery(...)`. Los eventos económicos actuales notifican que un recibo cambió; no replican saldos ni sustituyen al ledger.

## Requisitos antes de habilitar multiserver

1. Completar la capa de dialectos: `SqlDialect` declara capacidades explícitas y no reescribe SQL de forma heurística. Su presencia no implica que un motor esté habilitado. Los helpers de inserción idempotente y upsert exigen un objetivo de conflicto explícito y columnas de actualización: `ON CONFLICT (...) DO NOTHING` en SQLite/PostgreSQL y una actualización no-op de la primera columna del objetivo en MySQL/MariaDB. No intenta adivinar índices ni reescribir SQL arbitrario. `Ledger` ya usa el helper de upsert para las filas de saldo.
2. Implementar proveedores JDBC completos para MySQL/MariaDB y PostgreSQL, incluyendo migraciones y consultas específicas de cada dialecto. La auditoría de código ya localizó SQL dependiente de motor fuera de las migraciones: `Db` usa `PRAGMA integrity_check` y `PRAGMA foreign_key_check` en la validación de backups; `Ledger` contiene upserts `ON CONFLICT`; `MailboxStore` e `IntegrityAuditor` también dependen de `ON CONFLICT`. La auditoría adicional de servicios encontró `INSERT OR IGNORE` en `BankService`, `INSERT OR REPLACE` en `PShopService` y `StockService`, `ON CONFLICT` en `MarketService` y `TreasuryService`, y comparaciones `COLLATE NOCASE` en `CompanyService` y `TreasuryService`. Estas consultas deben migrarse preservando unicidad, colisiones por mayúsculas/minúsculas y semántica de reemplazo; no basta con añadir drivers ni cambiar el DDL.
3. Portar las consultas de `Sql`, `Db`, módulos y migraciones: el código actual contiene sintaxis SQLite (`PRAGMA`, `INSERT OR IGNORE`, `last_insert_rowid()`, `AUTOINCREMENT`, triggers y `ON CONFLICT`). Verificar aislamiento, bloqueo de filas, índices únicos, precisión decimal, recuperación y orden de commits en cada motor.
4. Activar el heartbeat y el dispatcher del outbox sobre una base compartida, con apagado limpio y leases renovables. El evento de invalidación de caché ya se emite junto con las escrituras del ledger; aún debe completarse el backend SQL compartido para poder habilitarlo.
5. Añadir invalidación de caché/versionado opcional mediante Redis; Pub/Sub de wake-up ya existe, pero no debe sustituir la reconciliación/polling SQL.
6. Validar reintentos, fencing, caídas de nodos, failover y reconciliación antes de declarar soporte de clúster.

Hasta completar esos puntos, la única configuración segura es `provider: sqlite` y `cluster.enabled: false`.
