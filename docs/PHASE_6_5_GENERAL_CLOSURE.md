# Subfase 6.5 — Cierre técnico general de almacenamiento

Estado: **cierre estático/documental completado en la rama de trabajo; certificación operativa reservada para la etapa final de validación**.

Rama objetivo: `work/phase1-p0`  
Base de integración: SQLite  
Proveedores remotos opt-in: MySQL y MariaDB  
Proveedor independiente deshabilitado: PostgreSQL  
Coordinación multiserver: implementada en código, no certificada para producción.

## Objetivo

Cerrar la coherencia global de la capa de almacenamiento después de las subfases 6.1–6.4, evitando que cada dialecto, el runner de migraciones, la API de almacenamiento, los backups y la coordinación distribuida documenten contratos incompatibles.

Esta subfase no habilita automáticamente proveedores ni cambia el proveedor predeterminado.

## Matriz de estado

| Área | Estado de implementación | Condición para producción |
|---|---|---|
| SQLite single-server | Proveedor predeterminado y ruta operativa | Mantener validación de regresión en el cierre final |
| PostgreSQL | Infraestructura/dialecto independiente, deshabilitado | No habilitar hasta certificación específica |
| MySQL | Proveedor opt-in, migraciones journal-backed y auditoría estática | Instalación, upgrade, recuperación, TLS y carga en servidor real |
| MariaDB | Proveedor opt-in, migraciones journal-backed y auditoría estática | Instalación, upgrade, recuperación, TLS y carga en servidor real |
| Backups | Snapshots locales exclusivos de SQLite | Usar herramientas nativas para SQL remoto |
| Cluster SQL | Heartbeats, leases, outbox, recibos y fencing implementados | Validación multi-nodo, failover y particiones antes de habilitar |
| Redis | Wake-up Pub/Sub opcional; SQL sigue siendo la fuente de verdad | No convertir Redis en almacenamiento económico ni mecanismo de consistencia |

## Cierre de coherencia realizado

- Se alineó el estado vigente de MySQL/MariaDB entre la auditoría remota, la guía de almacenamiento y el runbook de recuperación: el código está integrado, pero los motores no están certificados.
- Se dejó explícito que SQLite sigue siendo el proveedor predeterminado y el único que debe tratarse como certificado hasta completar la matriz real de MySQL/MariaDB.
- Se documentó que cambiar el proveedor no migra automáticamente los datos existentes. La exportación/importación entre SQLite y SQL remoto requiere un procedimiento independiente y verificado.
- Se aclaró que los backups de archivo son exclusivos de SQLite y que MySQL/MariaDB requieren backups nativos del motor.
- Se consolidó el límite de seguridad del modo cluster: no habilitarlo con SQLite ni antes de validar el comportamiento real con dos o más nodos.
- Se conservó el contrato de entrega at-least-once del outbox; los recibos SQL solo deduplican efectos SQL que se registran en la misma transacción y no convierten efectos externos/Bukkit en exactly-once.
- Se documentó la limitación de visibilidad de metadatos de `information_schema`: un resultado vacío no prueba la ausencia de objetos ocultos a la cuenta JDBC.
- Se mantuvo el principio fail-closed de las migraciones remotas: no adoptar objetos desconocidos, no repetir DML ambiguo y no reparar automáticamente un esquema divergente destruyendo datos.

## Inventario técnico de referencia

El catálogo remoto documentado comprende 34 bloques versionados, 70 tablas, 33 alteraciones, 70 índices, 93 definiciones de triggers y 10 grupos CHECK. La auditoría estática runtime cubre 142 archivos Java de producción según el último inventario documentado.

Estas cifras describen el inventario revisado; no sustituyen compilación, pruebas automatizadas ni pruebas de integración con servidores reales.

## Restricciones que permanecen vigentes

1. No ejecutar compilaciones, tests, simulaciones, CI ni pruebas de servidor durante el trabajo de implementación; se reservan para la validación final, conforme a la instrucción del proyecto.
2. No declarar MySQL/MariaDB certificados hasta completar sus runbooks en servidores reales.
3. No habilitar PostgreSQL ni el modo cluster por el mero hecho de que existan clases/configuración.
4. No asumir que cambiar `database.provider` copia saldos, operaciones, historiales o datos de módulos.
5. No compartir un archivo SQLite entre servidores.
6. No modificar `main`, no fusionar PR existentes y no crear PR nuevos durante esta continuidad.

## Puerta de salida de la subfase 6.5

La revisión estática/documental de los contratos generales queda cerrada. La salida de esta subfase no certifica los proveedores remotos: esa certificación pertenece a la validación final y solo puede aprobarse con resultados reproducibles.

Antes de pasar a una etapa de validación o publicación, deben conservarse como bloqueos explícitos:
- matriz MySQL y MariaDB (instalación limpia, upgrades, recuperación DDL/DML, constraints, triggers, claves generadas, concurrencia, TLS y privilegios mínimos);
- regresión SQLite;
- validación de compatibilidad Paper/Spigot/Purpur;
- pruebas de coordinación multi-nodo si se pretende habilitar cluster;
- inspección del JAR sombreado y de los checksums de release.

## Siguiente paso

Continuar con la siguiente fase normal del plan sin repetir la implementación de 6.1–6.4. Antes de ejecutar cualquier certificación, conservar todas las pruebas para la etapa final. Si la siguiente fase modifica contratos de almacenamiento, debe actualizar esta matriz y mantener las restricciones anteriores.
