import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { fileURLToPath } from "node:url";
import { inspectManifest, makePlan } from "./core/manifest-validator.mjs";
import { inspectPluginJar, compareDescriptorToManifest } from "./core/discovery.mjs";
import { scaffoldManifest } from "./core/manifest-scaffold.mjs";

function readJson(file) {
  const absolute=path.resolve(process.cwd(),file);
  if(!fs.existsSync(absolute)) throw new Error("File not found: "+absolute);
  return JSON.parse(fs.readFileSync(absolute,"utf8"));
}

const [command,...args]=process.argv.slice(2);
try {
  if(command==="validate"||command==="plan") {
    const [file]=args;
    if(!file) throw new Error("Usage: node runner/cli.mjs <validate|plan> <manifest.json>");
    const manifest=readJson(file);
    const result=inspectManifest(manifest);
    if(!result.valid) {
      console.error("Runner v3 manifest rejected (fail-closed):");
      for(const error of result.errors) console.error(" - "+error);
      process.exitCode=1;
    } else if(command==="validate") {
      console.log("Manifest valid: "+manifest.plugin.id+"; "+manifest.platforms.length+" platform entries; "+
        (manifest.scenarios||[]).length+" scenarios; "+(manifest.messagePolicies||[]).length+" message policies.");
    } else {
      const output=path.resolve(process.cwd(),"production-assurance-plan.json");
      fs.writeFileSync(output,JSON.stringify(makePlan(manifest),null,2)+"\n");
      console.log("Coverage plan written: "+output);
    }
  } else if(command==="scaffold") {
    const [jarPath,outputPath,...rawOptions]=args;
    if(!jarPath||!outputPath) throw new Error("Usage: node runner/cli.mjs scaffold <plugin.jar> <output.json> --id <slug> --repository <owner/repo> --domain <domain> --capabilities <csv> --platforms <csv> --minecraft-version <version>");
    const options={};
    for(let i=0;i<rawOptions.length;i++) {
      const key=rawOptions[i];
      if(!key.startsWith("--")||!rawOptions[i+1]) throw new Error("Invalid scaffold option: "+key);
      options[key.slice(2)]=rawOptions[++i];
    }
    for(const key of ["id","repository","domain","capabilities","platforms","minecraft-version"])
      if(!options[key]) throw new Error("Missing required scaffold option --"+key);
    const discovered=inspectPluginJar(jarPath);
    const templatePath=path.resolve(path.dirname(fileURLToPath(import.meta.url)),"../templates/production-assurance-v3.json");
    const template=JSON.parse(fs.readFileSync(templatePath,"utf8"));
    const absoluteJar=path.resolve(jarPath);
    const artifactPath=path.relative(process.cwd(),absoluteJar)||path.basename(absoluteJar);
    const manifest=scaffoldManifest({
      template,descriptor:discovered.primary,pluginId:options.id,repository:options.repository,
      domain:options.domain,capabilities:options.capabilities.split(",").map(x=>x.trim()).filter(Boolean),
      platforms:options.platforms.split(",").map(x=>x.trim()).filter(Boolean),
      minecraftVersion:options["minecraft-version"],artifactPath
    });
    manifest.artifact.sha256=crypto.createHash("sha256").update(fs.readFileSync(absoluteJar)).digest("hex");
    const output=path.resolve(process.cwd(),outputPath);
    fs.mkdirSync(path.dirname(output),{recursive:true});
    fs.writeFileSync(output,JSON.stringify(manifest,null,2)+"\n");
    console.log("Draft manifest scaffold written: "+output);
    console.log("Discovered "+discovered.primary.commands.length+" descriptor commands, "+
      discovered.primary.permissions.length+" permissions and "+discovered.primary.dependencies.length+" dependencies.");
    console.log("This scaffold is intentionally BLOCKED until real scenario steps/assertions, GUI allowlists, inventories and evidence contracts are completed.");
  } else if(command==="discover") {
    const [jarPath,manifestPath]=args;
    if(!jarPath) throw new Error("Usage: node runner/cli.mjs discover <plugin.jar> [manifest.json]");
    const discovered=inspectPluginJar(jarPath);
    const output={jarPath:discovered.jarPath,descriptors:discovered.descriptors};
    if(manifestPath) {
      const manifest=readJson(manifestPath);
      output.comparison=discovered.descriptors.map(descriptor=>compareDescriptorToManifest(descriptor,manifest));
      const blocking=output.comparison.flatMap(x=>x.findings).filter(f=>f.severity==="high");
      if(blocking.length) process.exitCode=1;
    }
    console.log(JSON.stringify(output,null,2));
  } else {
    throw new Error("Commands: validate <manifest.json>, plan <manifest.json>, scaffold <plugin.jar> <output.json> --id ... --repository ... --domain ... --capabilities ... --platforms ... --minecraft-version ..., discover <plugin.jar> [manifest.json]");
  }
} catch(error) {
  console.error(error?.stack||String(error));
  process.exitCode=1;
}