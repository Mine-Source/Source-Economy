# Estado de implementación del simulador universal

Actualizado: 17-12-2026. Rama de desarrollo: `feat/universal-production-assurance-runner-v1`. La última validación debe consultarse en GitHub Actions para el HEAD actual; una ejecución anterior no certifica commits posteriores.

## Qué está implementado en Universe

| Capacidad | Estado | Alcance real |
|---|---|---|
| Contrato v3 y validación fail-closed | Implementado | Inventario, capabilities, trazabilidad, escenarios, Poka-Yoke, audiencias, budgets y evidencia |
| Motor de escenarios | Implementado | Steps, timeouts, deadlines, assertions, cleanup obligatorio y bloqueo por cleanup fallido |
| Mensajería y privacidad | Implementado | Consola RCON vs proceso log, jugador emisor/objetivo/observador, broadcast, mundo, permiso, title/actionbar/bossbar y silent |
| JAR discovery | Implementado | Extrae plugin.yml/paper-plugin.yml, compara comandos, aliases, permisos, children y dependencias declaradas |
| Runtime Bukkit | Adaptador inicial implementado | Paper y Spigot se aprovisionan en el workflow; el runtime acepta Paper, Spigot y Purpur con JAR/hash/build fijados. La descarga automática de Purpur en el workflow todavía está pendiente, por lo que Purpur requiere artefacto preaprovisionado |
| Clientes sintéticos | Adaptador inicial implementado | Chat, comandos, inventarios, slots, clicks, title/actionbar/bossbar, disconnect/reconnect |
| Puente Bukkit de QA | Implementado | Permisos reales, perfiles de actores, mundos fixture, contadores y fault injection SQLite confinado al sandbox |
| GUI | Crawling declarativo inicial implementado | Recorre estados/rutas mediante rootCommand e allowlist explícita de nombres de ítems; límites de profundidad/estados/clicks; rutas stale fallan. No pulsa acciones arbitrarias ni descubre de forma mágica controles no declarados como navegación |
| Fuzzing | Inicial ampliado | Corpus determinista de comandos y 19 casos únicos de handshake/frames Minecraft malformados enviados solo a 127.0.0.1; límites explícitos de casos, bytes, timeout, duración total y cancelación; detecta errores fatales del servidor. No es fuzzing completo de paquetes/estados, replay ni rate flood |
| Persistencia/chaos | Parcial | Inyección de bloqueo SQLite (BEGIN IMMEDIATE), `PRAGMA quick_check(1)` para rechazar DB corrupta, bloqueo de escritura concurrente, rollback verificado al cerrar una transacción interrumpida, readquisición posterior, liberación/recuperación, IDs inválidos/duplicados, rechazo de rutas absolutas/traversal/DB inexistente, separadores Windows, sintaxis JDBC tipo query y symlink externo, límite de ocho locks, cierre y readquisición con un manager nuevo. El cierre de conexión simula rollback de transacción, no un corte de energía ni reinicio real del proceso. No cubre disco lleno ni recuperación de migraciones/commits tras fallo de proceso |
| Perfiles de carga | Inicial | Comandos explícitos con jugadores sintéticos, tasa/tiempo acotados y verificación de dispatch |
| Rendimiento | Parcial | Heap/non-heap, hilos, tasks, entidades/chunks, GC count/time, CPU process p95 aproximado, Paper MSPT p95 y Spigot tick interval p95; faltan campañas largas, atribución JFR y comparación estadística |
| Poka-Yoke coverage | Implementado como gate | Cada dimensión obligatoria debe estar enlazada a escenario requerido o tener exención no aplicable justificada (mínimo 20 caracteres). No certifica que una prueba cubra todos los casos internos de esa dimensión |
| Reportes y procedencia | Implementado | JSON conforme al schema Universe, JUnit, logs/client events redactados, métricas, JFR si se genera y SHA-256 |
| Perfiles por dominio | Contrato implementado | Chat/economy/warp/games/cosmetics/admin/core/anticheat; cada plugin debe aportar inventario y escenarios concretos |
| CI de Universe | Implementado | Schema AJV, catálogo, compilación del puente, smoke SQLite, autopruebas y npm audit alto/crítico. npm audit reportó 0 vulnerabilidades en la última validación del HEAD verificado |
| CodeQL | Workflow añadido | Analiza JavaScript y puente Java del runner; el resultado debe consultarse para el SHA exacto |

## Qué sigue bloqueado antes de hablar de certificación

1. **Pilotos reales:** no se ha demostrado todavía la matriz declarada contra dos plugins reales de dominios diferentes, con sus JARs y manifiestos, en cada plataforma que realmente soporten. El workflow aprovisiona Paper/Spigot; Purpur aún requiere preaprovisionamiento.
2. **GUI por plugin:** el crawler necesita root commands y allowlists reales del manifiesto. No equivale a recorrer de forma segura todos los botones/acciones de un plugin sin declarar sus fixtures.
3. **Persistencia adicional:** SQLite smoke cubre corrupción detectada por `quick_check`, bloqueo concurrente, rollback de una transacción abandonada al cerrar su conexión, readquisición posterior, rutas/symlinks y sintaxis JDBC, límites, cleanup y readquisición con un manager nuevo. Faltan readonly, disco lleno, fallo de migración/commit tras reinicio real del proceso, validación tras power loss y sistemas distintos de SQLite.
4. **Red/protocol abuse:** ya hay 19 casos únicos de handshake/frames malformados contra el puerto loopback del servidor efímero, con límites de casos, bytes, timeout, duración total y cancelación. Falta packet replay, variación más amplia de estados/protocolos, rate flood controlado y cobertura de paquetes.
5. **Security por plugin:** CodeQL en Universe analiza el runner, no reemplaza SAST/SCA del código fuente ni auditoría de cada plugin.
6. **Anticheat:** falta corpus calibrado de movimiento legítimo/abusivo, jitter/latencia/replay y medición FP/FN por implementación.
7. **Integraciones externas:** cada provider y versión requiere JAR fijado por SHA, fixture real y matriz de compatibilidad por plugin.
8. **Performance de producción:** una prueba corta no demuestra capacidad máxima. Hace falta carga escalonada/soak, CPU/GC/allocation/JFR, MSPT p95/p99 y comparación de builds bajo el mismo entorno.

## Criterio de salida

El motor no debe publicarse como release estable hasta que CI y CodeQL estén verdes en el mismo SHA, las autopruebas pasen, las evidencias sean completas y al menos dos plugins de dominios distintos superen sus matrices reales de plataformas con artefactos hash-pinned. Un plugin individual solo se marca listo cuando su inventario está completo y su propia matriz end-to-end pasa.

El resultado es una evaluación de alcance y riesgo residual, nunca una promesa de cero defectos.
