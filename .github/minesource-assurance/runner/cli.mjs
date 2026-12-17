import fs from "node:fs";
import path from "node:path";
import { inspectManifest, makePlan } from "./core/manifest-validator.mjs";
import { inspectPluginJar, compareDescriptorToManifest } from "./core/discovery.mjs";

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
    throw new Error("Commands: validate <manifest.json>, plan <manifest.json>, discover <plugin.jar> [manifest.json]");
  }
} catch(error) {
  console.error(error?.stack||String(error));
  process.exitCode=1;
}