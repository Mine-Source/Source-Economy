# Independencia entre plugins Mine Source

Source Economy es un producto autónomo. No requiere Source-Core, Source-Chat, Source-Minions ni ningún otro plugin de Mine Source para compilar, arrancar, ejecutar sus funciones económicas o conservar sus datos.

## Reglas obligatorias

- No añadir dependencias Maven/Gradle, bibliotecas empaquetadas, imports Java, clases compartidas, workflows reutilizables ni pasos de release que requieran otro repositorio Mine Source.
- No descargar JARs, scripts, acciones o artefactos de otro plugin durante build, instalación, arranque o ejecución.
- Las integraciones con terceros deben ser opcionales, detectadas en runtime y protegidas para que su ausencia no impida iniciar el plugin.
- Las APIs públicas y los contratos de integración se mantienen dentro de este repositorio y deben ser versionados y documentados localmente.
- Compartir estándares, documentación conceptual o ideas de QA no crea una dependencia técnica. Cualquier herramienta de QA utilizada por este repositorio debe estar vendorizada aquí, revisada y ejecutable sin consultar Source-Core.
- Un cambio en Source-Core no puede ser requisito para compilar, probar, publicar o usar Source Economy; lo mismo aplica a la inversa.

## Estado verificado

En el commit de esta política, el workflow de Source Economy define localmente sus pasos de compilación, pruebas, servidores temporales y matriz de plataformas. No invoca un workflow reutilizable de Source-Core ni descarga código de ese repositorio.

La rama de trabajo no contiene una carpeta de kit de QA compartido ni referencias de código a Source-Core. La integración opcional de Vault, PlaceholderAPI y LuckPerms no convierte a esos plugins en requisitos de instalación.

## Control para cambios futuros

Antes de aceptar una modificación de build o release, revisar:

1. pom.xml y cualquier archivo de dependencias.
2. .github/workflows/ y scripts llamados por los workflows.
3. Dockerfiles, scripts de instalación y descargas externas.
4. imports, plugin.yml, softdepend/depend y detección de plugins en runtime.
5. documentación de instalación y release.

La ausencia de Source-Core debe ser una condición válida para compilar, arrancar, probar y publicar Source Economy.
