import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";

const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),"../adapters/minecraft/permission-bridge");
const apiVersion=process.argv[2]||process.env.PAPER_API_VERSION;
const output=path.resolve(process.argv[3]||path.join(root,"target"));
if(!apiVersion||!/^\d+(\.\d+){1,2}-R0\.1-SNAPSHOT$/.test(apiVersion))
  throw new Error("Provide an exact Paper API version, e.g. 1.21.11-R0.1-SNAPSHOT.");
fs.mkdirSync(output,{recursive:true});
const args=["-B","-f",path.join(root,"pom.xml"),"-DpaperApiVersion="+apiVersion,"-DskipTests","clean","package"];
await new Promise((resolve,reject)=>{
  const child=spawn(process.env.MAVEN_CMD||"mvn",args,{cwd:root,stdio:"inherit",windowsHide:true});
  child.once("error",reject);
  child.once("close",code=>code===0?resolve():reject(new Error("Maven failed with exit code "+code)));
});
const jar=path.join(root,"target","minesource-qa-bridge.jar");
if(!fs.existsSync(jar)) throw new Error("Maven completed without creating "+jar);
const digest=crypto.createHash("sha256").update(fs.readFileSync(jar)).digest("hex");
const lock={artifact:jar,sha256:digest,paperApiVersion:apiVersion,builtAt:new Date().toISOString()};
const lockFile=path.join(output,"permission-bridge.lock.json");
fs.writeFileSync(lockFile,JSON.stringify(lock,null,2)+"\n");
console.log("QA bridge built: "+jar);
console.log("SHA-256: "+digest);
console.log("Lock: "+lockFile);