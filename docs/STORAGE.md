# Almacenamiento y coordinación

## Estado de soporte

- **SQLite:** soportado para una única instancia de Minecraft. El archivo `plugins/SourceEconomy/data/economy.db` pertenece exclusivamente a ese servidor.
- **MySQL / MariaDB / PostgreSQL:** previstos por la abstracción de almacenamiento, pero todavía no habilitados. Faltan dialectos SQL, migraciones equivalentes y verificación de las garantías transaccionales.
- **Redis:** no es requisito y no es fuente de verdad. Su adaptador de caché/pub-sub queda pendiente; ningún saldo ni recibo económico se guarda únicamente en Redis.
- **Modo cluster:** permanece deshabilitado. El plugin rechaza activarlo con SQLite para impedir que varias instancias compartan por error un archivo local.

No configures dos servidores contra el mismo archivo SQLite ni declares una economía compartida hasta que exista un proveedor SQL compartido habilitado.

## Arquitectura implementada

- `StorageBackend` separa la apertura/configuración de conexiones y checkpoints del coordinador `Db`.
- `SQLiteStorageBackend` conserva WAL, foreign keys, busy timeout y conexiones de lectura `query_only`.
- Las migraciones de SQLite siguen siendo versionadas y se ejecutan antes de habilitar los módulos.
- `cluster_outbox` conserva el evento canónico y `cluster_outbox_deliveries` crea una entrega/lease independiente para cada servidor con heartbeat reciente. El servidor productor se incluye incluso si todavía no completó su primer heartbeat programado. El consumidor debe deduplicar usando `event_id`.
- Cada recibo económico completado genera un evento `ECONOMIC_OPERATION` en la misma transacción que el recibo. Si no se puede persistir el evento, tampoco se confirma esa transacción.
- `cluster_consumer_receipts` permite registrar una deduplicación por evento/consumidor dentro de la misma transacción SQL del efecto local. `OutboxStore.recordConsumerReceipt(...)` devuelve `false` si ya existe el recibo; debe llamarse en la misma `Tx` que modifica los datos. Esto no hace exactly-once una llamada externa ni un evento Bukkit.
- `cluster_locks` conserva leases con tokens de fencing monotónicos y `cluster_fences` mantiene el último token aceptado por recurso. El consumidor debe llamar `DistributedLockStore.fence(...)` en la misma transacción que su escritura protegida; un token antiguo no puede retroceder el watermark. El lock por sí solo no garantiza exclusión frente a procesos pausados.
- `cluster_nodes` guarda presencia/heartbeat, pero un heartbeat vencido no demuestra por sí solo que un servidor haya muerto.

## Contrato de entrega

El outbox ofrece **at-least-once**, no exactly-once. Un proceso puede ejecutar un efecto externo y caer antes de confirmar el evento; por eso el consumidor debe hacer el efecto idempotente usando el identificador estable del evento. Cada nodo online recibe su propia entrega; los nodos offline al producirse el evento deben reconstruir su caché/estado desde SQL al reconectar. El dispatcher entrega `ClusterOutboxEvent` en el hilo principal y confirma el intento; los plugins consumidores deben mantener sus manejadores breves e idempotentes. Una entrega marcada `DEAD` requiere intervención/observabilidad, no se considera procesada correctamente. Tras reconciliar el efecto, puede inspeccionarse con `OutboxStore.listDeadDeliveries(...)` y reintentarse mediante `OutboxStore.requeueDeadDelivery(...)`. Los eventos económicos actuales notifican que un recibo cambió; no replican saldos ni sustituyen al ledger.

## Requisitos antes de habilitar multiserver

1. Implementar proveedores JDBC completos para MySQL/MariaDB y PostgreSQL, incluyendo migraciones y consultas específicas de cada dialecto.
2. Portar las consultas de `Sql`, `Db`, módulos y migraciones: el código actual contiene sintaxis SQLite (`PRAGMA`, `INSERT OR IGNORE`, `last_insert_rowid()`, `AUTOINCREMENT`, triggers y `ON CONFLICT`). Verificar aislamiento, bloqueo de filas, índices únicos, precisión decimal, recuperación y orden de commits en cada motor.
3. Activar el heartbeat y el dispatcher del outbox sobre una base compartida, con apagado limpio y leases renovables.
4. Añadir invalidación de caché/pub-sub opcional mediante Redis, manteniendo la base SQL como autoridad.
5. Validar reintentos, fencing, caídas de nodos, failover y reconciliación antes de declarar soporte de clúster.

Hasta completar esos puntos, la única configuración segura es `provider: sqlite` y `cluster.enabled: false`.
