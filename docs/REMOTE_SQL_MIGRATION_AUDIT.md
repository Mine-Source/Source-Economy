# Auditoría de portabilidad SQL remota

Estado: **auditoría estática; no habilita MySQL, MariaDB ni PostgreSQL**.

Rama auditada: `work/phase1-p0`  
Fuente de esquema: `src/main/java/com/minesource/economy/core/Migrations.java`  
Versión observada: `Migrations.currentVersion() = STEPS.length`  
Tamaño observado: 59,754 caracteres; 32 bloques versionados.

## Inventario comprobado

| Elemento | Cantidad |
|---|---:|
| Bloques de migración | 32 |
| Definiciones de triggers | 93 |
| Usos de `RAISE(ABORT)` | 93 |
| Columnas identity con `AUTOINCREMENT` | 30 |
| Índices parciales | 11 |
| Predicados `GLOB` | 3 |
| Colaciones `NOCASE` | 1 |
| Llamadas `printf(...)` | 1 |
| `INSERT OR REPLACE` en migraciones | 0 |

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

En esa muestra no aparecieron usos directos de `INSERT OR REPLACE`, `INSERT OR IGNORE`, `ON CONFLICT`, `PRAGMA`, `GLOB`, `COLLATE NOCASE`, `AUTOINCREMENT`, `REPLACE INTO`, `IFNULL` ni `printf` en las rutas de servicio examinadas, salvo:
- `Currencies`: referencia a `sqlite_master` en la rama de introspección SQLite; el código también dispone de ruta basada en `DatabaseMetaData`.
- `IntegrityAuditor`: `GLOB` en predicados específicos del dialecto SQLite.

La expresión `MAX(CAST(SUBSTR(id,2) AS INTEGER))` encontrada en `BankService` es una agregación de una sola expresión, no la función escalar SQLite `MAX(a,b)`. Las búsquedas heurísticas de texto no sustituyen una revisión semántica completa de todas las sentencias SQL, parámetros, locks y transacciones.

## Orden de trabajo requerido antes de habilitar proveedores

1. Construir una representación de esquema versionada por dialecto, sin reescritura regex del SQL SQLite.
2. Portar tablas, constraints, claves foráneas, identities e índices, preservando tipos y claves.
3. Portar las 93 reglas de integridad y verificar equivalencia de INSERT/UPDATE/DELETE.
4. Diseñar migraciones remotas reanudables, especialmente para DDL con commit implícito.
5. Auditar cada sentencia SQL de los 138 archivos Java de producción, incluidos locks, generated keys, paginación, orden decimal, timestamps y upserts.
6. Revisar todos los índices únicos de cada tabla usada por `ON DUPLICATE KEY UPDATE`; MySQL/MariaDB no permiten limitar el conflicto a un target concreto.
7. Sólo entonces registrar el backend en `StorageBackends` y habilitar el modo cluster.

## Estado operativo

La selección de proveedor sigue bloqueada a SQLite y el modo cluster sigue deshabilitado. Los drivers JDBC y las clases de conexión remota son infraestructura preliminar; no representan soporte remoto funcional. No se han ejecutado builds, tests, simulaciones ni CI.
