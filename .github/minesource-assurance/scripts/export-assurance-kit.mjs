import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const repoRoot=path.resolve(path.dirname(fileURLToPath(import.meta.url)),"..");

const kitReadme=[
"# MineSource Assurance Kit",
"",
"Este kit contiene el runner y sus contratos para copiar las pruebas a otro repositorio. No instala nada en un servidor real.",
"",
"## Instalación en un repositorio de plugin",
"",
"1. Copia el contenido de este kit a .github/minesource-assurance/ en el repositorio destino.",
"2. Copia .github/workflows/reusable-minecraft-production-assurance.yml del kit a .github/workflows/ del repositorio destino.",
"3. Copia templates/production-assurance-v3.json a .github/qa/production-assurance.json y completa inventario, escenarios, capacidades, plataformas y hashes.",
"4. Copia templates/production-assurance-caller.yml a .github/workflows/production-assurance.yml y ajusta el JAR exacto y la versión Minecraft.",
"5. Define la variable SPIGOT_BUILDTOOLS_SHA256 con el SHA-256 verificado de BuildTools solo si el plugin requiere Spigot.",
"6. Revisa las plataformas que el plugin realmente soporta. No declares compatibilidad que no esté demostrada.",
"",
"## Estructura",
"",
"- runner/: motor, adaptadores, pruebas y puente Bukkit de QA.",
"- schemas/: contratos de manifiesto e informes.",
"- templates/: manifiesto base y workflow invocador.",
"- docs/: límites y estado real de cobertura.",
"- .github/workflows/: workflow reutilizable y análisis CodeQL.",
"",
"## Ejecución local",
"",
"Desde la raíz del kit, ejecuta npm install --prefix runner, node --test runner/tests/*.test.mjs y node runner/cli.mjs validate .github/qa/production-assurance.json.",
"",
"El workflow crea servidores efímeros aislados, usa artefactos con SHA-256 fijado y adjunta evidencias. Un resultado PASS solo cubre el alcance declarado y ejecutado; no promete ausencia absoluta de defectos."
].join("\n");

export function exportAssuranceKit(destination=path.join(repoRoot,"dist","minesource-assurance-kit")) {
  const target=path.resolve(destination);
  const distRoot=path.join(repoRoot,"dist");
  if(!target.startsWith(distRoot+path.sep))
    throw new Error("Export destination must be a dedicated child directory inside the repository dist folder.");
  fs.rmSync(target,{recursive:true,force:true});
  fs.mkdirSync(target,{recursive:true});
  const copy=(source,relative)=>fs.cpSync(path.join(repoRoot,source),path.join(target,relative),{recursive:true});
  copy("runner","runner");
  copy("schemas","schemas");
  fs.mkdirSync(path.join(target,"templates"),{recursive:true});
  fs.copyFileSync(path.join(repoRoot,"templates","production-assurance-v3.json"),path.join(target,"templates","production-assurance-v3.json"));
  fs.copyFileSync(path.join(repoRoot,"templates","production-assurance-caller.yml"),path.join(target,"templates","production-assurance-caller.yml"));
  copy("docs/runner-implementation-status.md","docs/runner-implementation-status.md");
  fs.mkdirSync(path.join(target,"scripts"),{recursive:true});
  fs.copyFileSync(fileURLToPath(import.meta.url),path.join(target,"scripts","export-assurance-kit.mjs"));
  fs.mkdirSync(path.join(target,".github","workflows"),{recursive:true});
  for(const name of ["reusable-minecraft-production-assurance.yml","runner-security.yml"])
    fs.copyFileSync(path.join(repoRoot,".github","workflows",name),path.join(target,".github","workflows",name));
  fs.writeFileSync(path.join(target,"README.md"),kitReadme+"\n");
  return target;
}

if(process.argv[1]&&path.resolve(process.argv[1])===path.resolve(fileURLToPath(import.meta.url))) {
  try {
    const target=exportAssuranceKit(process.argv[2]||undefined);
    console.log("MineSource Assurance Kit exported to "+target);
  } catch(error) {
    console.error(error?.stack||String(error));
    process.exitCode=1;
  }
}
