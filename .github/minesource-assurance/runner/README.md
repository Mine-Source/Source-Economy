# MineSource Universal Production Assurance Runner

MineSource-Universe es el repositorio fuente del kit de QA. El código se exporta como un paquete autocontenido que se copia a cada repositorio de plugin bajo `.github/minesource-assurance/`; así, cada proyecto ejecuta localmente la versión revisada del runner, sus contratos y adaptadores. Los manifiestos declaran inventario, escenarios y plataformas reales del plugin. Registra el commit fuente del kit para poder actualizarlo de forma reproducible.

## Estado de implementación

Consultar [estado de implementación y gates](../docs/runner-implementation-status.md). El motor v3 ya contiene un validador fail-closed, ejecución de escenarios con timeout/cleanup, políticas de mensajes por audiencia y canal, descubrimiento estático de descriptores JAR, servidores Bukkit efímeros (Paper, Spigot y Purpur según la matriz declarada), jugadores sintéticos, puente Bukkit de QA, pruebas GUI declarativas, fuzzing de comandos, perfiles de carga y reportes normalizados con hashes.

**Una suite verde del runner no certifica por sí sola los ocho plugins ni garantiza ausencia de defectos.** Antes de anunciar un plugin como listo para producción se exige una ejecución end-to-end con su JAR real, manifiesto completo y cada plataforma que el plugin declare como requerida, además de sus adaptadores de dominio y evidencia.

## Componentes implementados

- `core/`: contratos, validación, escenarios, mensajería, privacidad, reportes, descubrimiento JAR, perfiles por capacidades e identidades sintéticas.
- `adapters/minecraft/`: runtime Bukkit para Paper/Spigot/Purpur según los targets declarados, RCON aislado, cliente Mineflayer, fixtures de mundos, permisos Bukkit reales, GUI, fuzzing y métricas. El workflow aprovisiona Paper/Spigot; Purpur necesita un JAR preaprovisionado con hash.
- `tools/`: aprovisionamiento versionado de Paper estable, BuildTools/Spigot con hash fijado y compilación del puente.
- `tests/`: autopruebas del motor, routing, JAR discovery, GUI, fuzzing, métricas, shutdown, proveedores, identidades, perfiles de dominio y reportes.
- `reporters`: JSON normalizado conforme a `schemas/assurance-report.schema.json`, JUnit XML, logs/client events redactados, métricas, JFR y SHA-256.
- `schemas/`: manifiestos legacy v1/v2 y contrato extendido v3.

## Límite de seguridad del GUI crawler

El crawler solo intenta navegar por slots cuyos nombres internos aparecen en `allowedItemNames`, y exige `readOnlyNavigationOnly: true`, límites de estados/profundidad/clics y verificación de fingerprint antes de cada clic. **Esto no demuestra que un clic sea inocuo:** el nombre y NBT del ítem no permiten conocer de forma universal la semántica del manejador del plugin. Una opción llamada `compass` podría ejecutar una compra, borrar datos o cambiar estado.

Por tanto, cada manifiesto debe incluir únicamente ítems de navegación previamente auditados en el plugin bajo prueba. No incluir botones de compra, confirmación, eliminación, ejecución, edición ni acciones desconocidas. Si no se puede demostrar externamente que un ítem es navegación inocua, excluirlo del allowlist y probarlo mediante un escenario explícito con fixture, precondiciones, postcondiciones y cleanup. El crawler no debe describirse como sandbox ni como garantía autónoma de solo lectura.

## Crear un manifiesto inicial sin certificar

Después de compilar el JAR, genera un borrador a partir del descriptor empaquetado:

    node runner/cli.mjs scaffold target/SourceCore.jar .github/qa/production-assurance.json --id source-core --repository Mine-Source/Source-Core --domain core --capabilities lifecycle,items,world-management,public-api --platforms Paper,Spigot,Purpur --minecraft-version 1.21.11

El scaffold inventaría comandos, permisos y dependencias detectables, y crea TODOs para las superficies del dominio. **Queda bloqueado deliberadamente** hasta que se implementen pasos/assertions reales, allowlists GUI, escenarios y evidencias. No lo uses como certificación ni marques placeholders como cobertura.

## Exportar el kit para copiarlo a otros repositorios\n\nDesde la raíz de MineSource-Universe:\n\n    node scripts/export-assurance-kit.mjs\n\nEl kit aparece en `dist/minesource-assurance-kit/`. Copia su contenido a `.github/minesource-assurance/` del plugin destino y mueve los workflows incluidos a `.github/workflows/`. Consulta el `README.md` incluido en el kit para los pasos de integración.\n\n## Uso local del motor

Desde la raíz del repositorio:

    npm install --prefix runner
    node --test runner/tests/*.test.mjs
    node runner/cli.mjs validate ruta/al/manifest-v3.json
    node runner/cli.mjs plan ruta/al/manifest-v3.json
    node runner/cli.mjs discover ruta/al/plugin.jar ruta/al/manifest-v3.json
    node runner/adapters/minecraft/runtime.mjs ruta/al/manifest-v3.json ruta/al/plugin.jar evidencias/

El runtime requiere un JAR y SHA-256 para cada plataforma Bukkit requerida por el manifiesto, una versión de Java compatible con cada servidor, el puente de QA compilado y hash verificado, clientes sintéticos compatibles con la versión indicada, y cualquier provider requerido con hash fijado.

## Aprovisionamiento de servidores

    PAPERMC_USER_AGENT="Mine-Source QA https://github.com/Mine-Source" node runner/tools/provision-servers.mjs <minecraft-version> <output-dir> <BuildTools.jar> <BuildTools-sha256>

Paper se resuelve desde el API oficial solo con builds estables y checksum. Spigot se compila con un BuildTools JAR local cuyo hash debe coincidir. El workflow de aprovisionamiento no usa ningún servidor del usuario.

## Reglas no negociables

1. Sin PASS con inventario incompleto, pruebas requeridas omitidas, aserciones vacías o evidencia ausente.
2. Ninguna acción que cambie estado sin fixture, precondiciones, postcondiciones y cleanup obligatorio.
3. Cada salida declara audiencia y canal: consola RCON, log de proceso, privado, público, actionbar, title, bossbar o silencioso.
4. Mensajes privados nunca llegan a terceros; datos sensibles se redactan antes de persistir evidencias.
5. Fuzzing y ataques solo contra servidores efímeros locales, identidades sintéticas y datos desechables.
6. El mismo SHA-256 del plugin se prueba en todas las plataformas que el manifiesto declara como requeridas.
7. Cualquier parada forzada, cleanup fallido, proceso superviviente o pérdida de evidencia bloquea el resultado.
8. Paper/Purpur MSPT p95 y Spigot tick-interval p95 se miden y reportan como señales distintas.
9. Las capacidades de un plugin activan escenarios de dominio; las funciones que no existan no se inventan ni se exigen.
10. Ningún reporte implica “cero errores”; incluye alcance, resultados y riesgos residuales.

## Compatibilidad de contrato

- `runner-v2-manifest.schema.json` y `production-assurance.schema.json` mantienen compatibilidad legacy.
- `runner-v3-manifest.schema.json` define capacidades, actores, canales, escenarios, security/performance gates y evidencia.
- No migrar todos los plugins a v3 de una vez. Pilotar en dos plugins de dominios distintos, comparar evidencia y después releasear el runner con tag inmutable.
