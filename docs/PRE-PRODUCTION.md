# Source Economy — validación de preproducción

Esta guía documenta las validaciones automatizadas que deben estar verdes antes de etiquetar un release. No depende de que el operador tenga un servidor Minecraft propio para ejecutar las pruebas de CI: el workflow crea servidores temporales y clientes simulados.

## Plataforma y alcance

- Java 21.
- Paper, Spigot y Purpur 1.21.11.
- SQLite local en una sola instancia; no hay backend multi-servidor.
- Vault, PlaceholderAPI y LuckPerms son integraciones opcionales.
- Folia no está soportado.
- La matriz ARM64 de seis combinaciones (tres servidores × dos arquitecturas) forma parte de la validación final de Phase 7; no se debe anunciar como aprobada antes de que todos los jobs estén verdes.

## Validaciones ejecutadas en CI

1. Compilación y pruebas Maven contra Paper API.
2. Compilación y pruebas Maven contra Spigot API.
3. Validación del contenido del JAR y SQLite JDBC sombreado.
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

## Límites conocidos

El staging automatizado cubre el arranque, API económica, integraciones, ledger concurrente, backups y recuperación de diarios de inventario. No pretende hacer clic en cada botón de cada menú de todos los módulos ni probar todos los plugins de terceros. No se deben inferir compatibilidades no indicadas en la [matriz](ECOSYSTEM-COMPATIBILITY.md).

No se anuncia soporte para Folia, varias instancias compartiendo un SQLite, ni versiones de Minecraft distintas de las que aparecen como verificadas.

## Evidencia de release

Para cada release conserva:
- SHA del commit y tag.
- URL del workflow y resultado de todos los jobs.
- SHA-256 del JAR reproducible.
- Matriz de plataformas e integraciones.
- Changelog y procedimiento de rollback.

Si un job económico o de recuperación falla, no se publica el release. Conserva logs y artefactos del job fallido y corrige el defecto antes de volver a etiquetar.
