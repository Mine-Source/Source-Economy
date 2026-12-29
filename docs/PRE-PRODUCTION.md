# Source Economy — validación de preproducción

Esta guía conserva la evidencia de validación automatizada de Source Economy v1.0.1 y añade la validación posterior de los cambios Bazaar que forman la candidatura v1.0.2. Separa explícitamente las capacidades aprobadas de las que siguen sin certificación. El workflow crea servidores temporales y clientes simulados; no se requiere un servidor Minecraft persistente. No depende de que el operador tenga un servidor Minecraft propio para ejecutar las pruebas de CI: el workflow crea servidores temporales y clientes simulados.

## Plataforma y alcance

- Java 21.
- Paper, Spigot y Purpur 1.21.11.
- SQLite es el proveedor predeterminado para una sola instancia. MySQL/MariaDB son proveedores remotos opt-in; la coordinación multi-nodo SQL está implementada, pero permanece deshabilitada/no certificada hasta completar pruebas multi-nodo.
- Vault, PlaceholderAPI y LuckPerms son integraciones opcionales.
- Folia no está soportado.
- La matriz de seis combinaciones (tres servidores × dos arquitecturas) forma parte de la validación final de Phase 7; ninguna combinación debe anunciarse como aprobada antes de que todos los jobs estén verdes.

## Ajuste de rendimiento de Bazaar

La migración de esquema añade `idx_bzt_product_id` sobre `bazaar_trades(product,id)`.
Las consultas de último precio ordenan por el identificador monotónico del trade, no por timestamp;
el índice anterior `(product,ts)` obligaba a SQLite a construir un orden temporal adicional.
La prueba de migración comprueba que SQLite elige el nuevo índice para esa consulta.

La medición local sintética con SQLite (1.000 productos, 100 trades por producto, 9 ejecuciones
y mediana) pasó de 42,8 ms a 5,84 ms para 1.000 consultas individuales de último precio
(86,4 % menos tiempo en ese microbenchmark). No es un benchmark end-to-end del plugin ni
representa una garantía de rendimiento en MySQL/MariaDB o servidores reales.

## Validaciones ejecutadas para v1.0.1

1. Compilación y pruebas Maven contra Paper API.
2. Compilación y pruebas Maven contra Spigot API.
3. Validación del contenido del JAR, clases core de SQLite JDBC, bibliotecas nativas empaquetadas y registro JDBC.
4. Comparación byte a byte de dos builds para verificar reproducibilidad.
5. Arranque real de Paper, Purpur y Spigot 1.21.11 con los módulos configurados.
6. Prueba Paper con Vault, PlaceholderAPI y LuckPerms: servicio Bukkit SourceEconomyAPI, depósitos/retiros Vault, expansión PlaceholderAPI y recuperación tras restaurar/re-habilitar Source Economy.
7. Staging con cliente Minecraft simulado: 1.000 transferencias concurrentes y comprobación de conservación exacta del ledger.
8. Terminación forzada del proceso después de reservar/quitar objetos y antes del commit; reinicio y verificación de reembolso exactamente una vez.
9. Terminación forzada después del commit económico y antes de limpiar el diario; reinicio y verificación de que no se reembolsa dos veces.
10. Backup y restauración SQLite en servidores temporales.

## Resultados de aprobación v1.0.1

- [x] Todos los jobs aplicables del commit exacto `8ece4b099cddf5ccea307fae203ad81e6e668c60` terminaron correctamente.
- [x] Ambos perfiles Maven (Paper y Spigot) compilaron y pasaron sus pruebas.
- [x] El JAR es reproducible byte a byte y contiene los recursos/JDBC requeridos.
- [x] Paper, Purpur y Spigot 1.21.11 arrancaron los módulos.
- [x] Vault, PlaceholderAPI y LuckPerms pasaron los probes de integración y re-registro tras restore.
- [x] Las 1.000 transferencias concurrentes conservaron el total exacto.
- [x] La operación de inventario no comprometida se reembolsó una sola vez después del crash.
- [x] La operación comprometida no se reembolsó después del crash.
- [x] Backup y restore completaron correctamente.
- [x] La matriz ARM64 de Phase 7 está verde.

## Evidencia adicional de la candidatura v1.0.2

El workflow post-merge [52506540787](https://github.com/Mine-Source/Source-Economy/actions/runs/52506540787) terminó en `success` para el SHA exacto `e15898a502dfd4d8ce370b8efa4ca247251832d8` de `main`.

- MySQL 8.0.17 y MariaDB 10.8: integración y migraciones, sin fallos.
- Compilación y validación: completadas.
- Paper, Purpur y Spigot 1.21.11: las seis combinaciones x86_64/ARM64 pasaron.
- Publicación de release omitida en ese run porque el commit no llevaba el marcador `[release]`; no es un fallo.
- PR #41 y PR #42 añadieron el batching de lecturas Bazaar y el índice de últimas transacciones. El benchmark SQLite descrito arriba es sintético; no es una garantía de latencia end-to-end.

La publicación v1.0.2 queda condicionada a que la candidatura final pase el mismo workflow en el SHA exacto de `main`. El workflow descarga el artefacto de ese run, verifica su SHA-256 y publica desde `main`.

## Certificación adicional pendiente fuera del CI de v1.0.1

Cuando se ejecute correctamente, el workflow genérico de Paper/Spigot/Purpur validará SQLite y el artefacto; **no certifica MySQL ni MariaDB**. Antes de habilitar un despliegue remoto, ejecutar y conservar evidencia independiente para ambos motores:

- Instalación limpia y upgrades desde cada versión de esquema soportada.
- Interrupciones controladas en transiciones DDL/DML del journal y recuperación sin duplicar ni perder operaciones.
- Verificación de tablas, columnas, índices, claves, CHECK, FK, triggers, collation y claves generadas.
- Operaciones económicas concurrentes, conflictos de unicidad y aislamiento entre nodos.
- TLS con verificación de certificado/hostname y usuario SQL con privilegios mínimos y visibilidad completa de metadatos del schema dedicado.
- Backup y restauración mediante herramientas nativas del motor, con comprobación de integridad posterior.

Si se pretende habilitar el modo cluster, añadir una matriz de al menos dos nodos que cubra identidad duplicada, heartbeats perdidos, expiración/renovación de leases, fencing, outbox atrasado, recuperación de nodo y desconexión temporal del SQL/Redis. Redis no sustituye SQL como fuente de verdad.

No marcar estas casillas como aprobadas por inferencia ni por una compilación correcta. Registrar motor/versión, configuración TLS (sin secretos), commit exacto, procedimiento, resultado y logs relevantes. El runbook detallado está en [MYSQL_MARIADB_MIGRATION_RECOVERY.md](MYSQL_MARIADB_MIGRATION_RECOVERY.md).

## Límites conocidos

El staging automatizado cubre el arranque, API económica, integraciones, ledger concurrente, backups y recuperación de diarios de inventario. No pretende hacer clic en cada botón de cada menú de todos los módulos ni probar todos los plugins de terceros. No se deben inferir compatibilidades no indicadas en la [matriz](ECOSYSTEM-COMPATIBILITY.md).

No se anuncia soporte para Folia, varias instancias compartiendo un archivo SQLite, ni versiones de Minecraft distintas de las que aparecen como verificadas. La presencia de código MySQL/MariaDB o de coordinación SQL no equivale a certificación ni habilita automáticamente un clúster.

## Evidencia de release

Para cada release conserva:
- SHA del commit y tag.
- URL del workflow y resultado de todos los jobs.
- SHA-256 del JAR reproducible.
- Matriz de plataformas e integraciones.
- Changelog y procedimiento de rollback.

Si un job económico o de recuperación falla, no se publica el release. Conserva logs y artefactos del job fallido y corrige el defecto antes de volver a etiquetar.
