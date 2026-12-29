# Source Economy — validación de preproducción

Esta guía documenta las validaciones automatizadas configuradas que deben estar verdes antes de etiquetar un release. Su presencia en el workflow no significa que ya se hayan ejecutado ni aprobado. No depende de que el operador tenga un servidor Minecraft propio para ejecutar las pruebas de CI: el workflow crea servidores temporales y clientes simulados.

## Plataforma y alcance

- Java 21.
- Paper, Spigot y Purpur 1.21.11.
- SQLite es el proveedor predeterminado para una sola instancia. MySQL/MariaDB son proveedores remotos opt-in; la coordinación multi-nodo SQL está implementada, pero permanece deshabilitada/no certificada hasta completar la validación real.
- Vault, PlaceholderAPI y LuckPerms son integraciones opcionales.
- Folia no está soportado.
- La matriz de seis combinaciones (tres servidores × dos arquitecturas) forma parte de la validación final de Phase 7; ninguna combinación debe anunciarse como aprobada antes de que todos los jobs estén verdes.

## Validaciones automatizadas configuradas (pendientes de ejecución final)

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

## Criterios de aprobación

- [ ] Todos los jobs del commit/tag exacto están verdes.
- [ ] Ambos perfiles Maven (Paper y Spigot) compilan y pasan sus pruebas.
- [ ] El JAR es reproducible byte a byte y contiene los recursos/JDBC requeridos.
- [ ] Paper, Purpur y Spigot 1.21.11 arrancan todos los módulos.
- [ ] Vault, PlaceholderAPI y LuckPerms pasan el probe de integración y el re-registro tras restore.
- [ ] Las 1.000 transferencias concurrentes conservan el total exacto.
- [ ] La operación de inventario no comprometida se reembolsa una sola vez después del crash.
- [ ] La operación comprometida no se reembolsa después del crash.
- [ ] Backup y restore completan correctamente.
- [ ] La matriz ARM64 de Phase 7 está verde antes del release final.

## Validación obligatoria fuera del CI genérico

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
