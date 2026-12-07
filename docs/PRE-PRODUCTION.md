# Source-Economy — Guía de preproducción

Esta guía define el paso controlado entre las pruebas automáticas y la primera prueba funcional en un servidor real. **Preproducción no equivale a certificación de producción**: los flujos de inventario, integraciones externas, permisos y concurrencia deben verificarse dentro de Minecraft.

## Estado y alcance

- Plataforma objetivo: Paper 1.21.11, Java 21.
- Persistencia: SQLite local; no mover el archivo de base de datos mientras el servidor está encendido.
- Dependencias externas: Vault y PlaceholderAPI son opcionales.
- La CI compila, ejecuta pruebas unitarias, verifica recursos/JDBC y arranca Paper con los 16 módulos predeterminados.
- El smoke test de CI no simula jugadores, clics de GUI, plugins externos ni fallos forzados durante transferencias de objetos.

## Reglas antes de instalar

1. Usa una copia del servidor, nunca el servidor principal ni una copia de datos de producción.
2. Apaga completamente el servidor antes de copiar o reemplazar el JAR o la carpeta de datos.
3. Haz una copia íntegra de `plugins/Source-Economy/` y conserva también `plugins/EconomyCore/` si vienes de la versión anterior.
4. Comprueba que haya un solo JAR de Source-Economy/EconomyCore cargándose. No mantengas dos copias del plugin.
5. Usa Java 21 y Paper 1.21.11. No declares compatibilidad con otras versiones basándote solo en esta CI.
6. No uses `/reload`, PlugMan ni recarga en caliente para actualizar el plugin.
7. Para la primera prueba, usa cuentas de prueba y objetos sin valor. No conectes economías reales ni permitas que jugadores normales entren.

## Instalación inicial

1. Descarga el JAR del Release indicado en el repositorio.
2. Colócalo en `plugins/`.
3. Arranca Paper y espera a que Source-Economy termine de habilitarse.
4. Revisa la consola: no debe haber excepciones, módulos fallidos, errores de SQLite ni advertencias de migración no resueltas.
5. Comprueba que se hayan creado `plugins/Source-Economy/config.yml`, `messages.yml` y `data/economy.db`.
6. Ejecuta `/eco` con una cuenta administradora y verifica que el panel administrativo abra.
7. Detén el servidor de forma normal y confirma que la base de datos y los backups permanecen en disco.

## Configuración segura para el entorno de pruebas

- Mantén `database.synchronous: FULL` para priorizar durabilidad.
- Mantén backups automáticos habilitados y `on-shutdown: true`.
- No habilites `vault.force-priority` si hay otra economía activa que todavía deban usar otros plugins.
- Instala Vault/PlaceholderAPI solo si se van a probar; confirma que no haya otro proveedor de economía que gane prioridad accidentalmente.
- Asigna `economycore.admin` solo a los testers administradores.
- Usa una moneda de pruebas y saldos pequeños. Revisa los precios, impuestos, comisiones, intereses, dividendos y sumideros antes de permitir usuarios.
- Los módulos pueden probarse individualmente. Si desactivas módulos, reinicia el servidor; la configuración indica que los cambios de módulos requieren reinicio.

## Matriz de pruebas funcionales

Registra el resultado, versión del servidor, número de jugadores y cualquier error de consola. Cada prueba debe repetirse después de reiniciar para verificar persistencia.

| Área | Pruebas mínimas | Resultado esperado |
|---|---|---|
| Inicio y datos | Arranque limpio, segundo arranque, actualización sobre datos existentes | Sin errores; datos y configuración conservados |
| Monedas | Consultar, crear, cambiar predeterminada, transferir y validar decimales | Saldos correctos; no aceptar moneda inválida ni precisión excesiva |
| Permisos | Probar comandos y menús como jugador, moderador y admin | Cada rol solo ejecuta acciones autorizadas |
| Tienda | Comprar/vender, stock insuficiente, inventario lleno, límites | Cobro/devolución y stock coherentes; sin pérdida ni duplicación |
| Subastas | Publicar, pujar, BIN, cancelar, expirar y reclamar | Un solo ganador; fondos y objetos entregados una sola vez |
| Bazaar | Órdenes BUY/SELL, parciales, IOC, cancelar y reembolso escrow | Reservas y saldos correctos |
| Comerciantes | Tratos de objetos, dinero y comandos; usos/stock/permisos | Costes y recompensas se ejecutan una sola vez |
| Trade | Aceptación bilateral, cambio de oferta, cancelación, desconexión | Cambios reinician aceptación; no se duplica dinero ni objetos |
| Tiendas de jugadores | Crear, comprar, retirar stock/ganancias, límites | Propiedad, stock, comisiones y ganancias coherentes |
| Bancos | Crear, invitar, roles, depósitos, retiros, transferencias e intereses | Sin acceso no autorizado; saldos y tasas correctos |
| Bolsa | IPO, órdenes, ejecuciones parciales, cancelaciones, dividendos | Acciones y dinero cuadran; precios dentro de límites |
| Empresas | Crear, miembros/roles, productos, nómina, impuestos y dividendos | Permisos y movimientos contables coherentes |
| Tesorería | Comisiones, impuestos, presupuestos, subsidios y propuestas | Entradas/salidas trazables; no pagar sin fondos |
| Analítica | Rankings, instantáneas, alertas y reinicio | Datos consistentes y sin tareas duplicadas |
| Buzón y bóveda | Reclamar con inventario lleno/parcial, páginas y blacklist | No perder objetos; permisos de acceso correctos |
| Vitrinas | Crear, editar, rotar, quitar y reiniciar | Entidades limpiadas y sin duplicados |
| Vault/PAPI | Proveedor activo, depósitos/retiros, bancos y placeholders | Integraciones correctas sin interferir con otros plugins |

## Pruebas de estrés y recuperación

Realiza estas pruebas exclusivamente en un entorno desechable con copias de seguridad:

1. Dos o más jugadores hacen pagos y compras simultáneamente.
2. Varios jugadores intentan comprar el último artículo o pujar al mismo tiempo.
3. Repite operaciones con inventario lleno, desconexiones y cierre de menús.
4. Reinicia normalmente mientras hay operaciones en cola; verifica que todas terminen o se recuperen de forma visible.
5. Fuerza una detención abrupta solo en la copia de pruebas y revisa saldos, buzón, inventarios y logs antes de repetir cualquier reclamación.
6. Comprueba que el servidor no se bloquee durante consultas/listados y que el tamaño de la base de datos/cola se mantenga controlado.

**Límite importante:** SQLite y el inventario Bukkit no forman una única transacción atómica. Un cierre abrupto en la ventana exacta de retirada/entrega de objetos puede necesitar conciliación manual. No anuncies transferencias de objetos como a prueba de fallos hasta validar este escenario y sus procedimientos de recuperación.

## Criterios de aprobación

Marca la preproducción como aprobada solo cuando:

- [ ] CI verde en el commit exacto del JAR probado.
- [ ] Arranque limpio en Paper 1.21.11 / Java 21.
- [ ] No hay errores ni excepciones relevantes en logs.
- [ ] Todos los módulos que se van a usar han pasado sus pruebas funcionales.
- [ ] Permisos de jugador/moderador/admin verificados.
- [ ] Saldos, reservas, comisiones, impuestos y entregas conciliados antes y después del reinicio.
- [ ] Backup restaurado satisfactoriamente en una copia de prueba.
- [ ] Integraciones externas verificadas o explícitamente deshabilitadas.
- [ ] Prueba con varios jugadores completada.
- [ ] Se documentaron versión, fecha, testers, incidencias y resolución.

Si falla una prueba económica o de entrega de objetos, no se aprueba el despliegue: conserva logs y copia de la base de datos, detén el servidor y abre una incidencia con pasos reproducibles.

## Despliegue posterior

Una vez aprobada la preproducción, programa una ventana de mantenimiento, anuncia el reinicio, toma un backup verificable, instala un único JAR, inicia el servidor y observa los logs. Conserva el JAR anterior y el backup para rollback. No borres los datos antiguos hasta confirmar la migración y validar los saldos.

## Registro de ejecución

- Build/JAR:
- Commit:
- Paper:
- Java:
- Fecha:
- Jugadores simultáneos:
- Integraciones:
- Resultado:
- Incidencias:
- Responsable:
