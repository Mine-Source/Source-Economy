import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { spawn } from "node:child_process";

function sha256(file) {
  return crypto.createHash("sha256").update(fs.readFileSync(file)).digest("hex");
}
const MAX_PAPER_METADATA_BYTES=4*1024*1024;
const PAPER_API_HOST="fill.papermc.io";
function assertPaperApiUrl(value) {
  let parsed;
  try { parsed=new URL(value); } catch { throw new Error("Paper API URL is invalid."); }
  if(parsed.protocol!=="https:"||parsed.hostname!==PAPER_API_HOST||parsed.username||parsed.password||parsed.port)
    throw new Error("Paper API URL must use the official HTTPS API host.");
  return parsed;
}
export async function requestJson(url,headers={},fetchImpl=fetch) {
  let current=assertPaperApiUrl(url), response;
  for(let redirects=0;redirects<=2;redirects++) {
    response=await fetchImpl(current,{headers,redirect:"manual",signal:AbortSignal.timeout(30000)});
    if(![301,302,303,307,308].includes(response.status)) break;
    const location=response.headers.get("location");
    if(!location||redirects===2) throw new Error("Paper API redirect limit exceeded or location missing.");
    current=assertPaperApiUrl(new URL(location,current).toString());
  }
  if(!response?.ok) throw new Error("HTTP "+(response?.status??"unknown")+" for "+current);
  const declared=Number(response.headers.get("content-length")||0);
  if(declared>MAX_PAPER_METADATA_BYTES) throw new Error("Paper API metadata exceeds the maximum permitted response size.");
  if(!response.body) throw new Error("Paper API response has no readable body.");
  const reader=response.body.getReader(),chunks=[]; let bytes=0;
  try {
    while(true) {
      const {done,value}=await reader.read();
      if(done) break;
      bytes+=value.byteLength;
      if(bytes>MAX_PAPER_METADATA_BYTES) {
        await reader.cancel();
        throw new Error("Paper API metadata exceeds the maximum permitted response size.");
      }
      chunks.push(Buffer.from(value));
    }
  } finally { reader.releaseLock(); }
  try { return JSON.parse(Buffer.concat(chunks,bytes).toString("utf8")); }
  catch { throw new Error("Paper API returned invalid JSON."); }
}
const MAX_SERVER_ARTIFACT_BYTES=512*1024*1024;
const PAPER_DOWNLOAD_HOST="fill-data.papermc.io";
function assertPaperDownloadUrl(value) {
  let parsed;
  try { parsed=new URL(value); } catch { throw new Error("Paper download URL is invalid."); }
  if(parsed.protocol!=="https:"||parsed.hostname!==PAPER_DOWNLOAD_HOST||parsed.username||parsed.password||parsed.port)
    throw new Error("Paper download URL must use the official HTTPS artifact host.");
  return parsed;
}
export async function downloadVerified(url,destination,expectedSha256,headers={},fetchImpl=fetch) {
  if(!/^[a-f0-9]{64}$/i.test(String(expectedSha256||"")))
    throw new Error("A valid SHA-256 checksum is required before downloading an artifact.");
  let current=assertPaperDownloadUrl(url);
  let response;
  for(let redirects=0;redirects<=3;redirects++) {
    response=await fetchImpl(current,{headers,redirect:"manual",signal:AbortSignal.timeout(180000)});
    if(![301,302,303,307,308].includes(response.status)) break;
    const location=response.headers.get("location");
    if(!location||redirects===3) throw new Error("Paper artifact redirect limit exceeded or location missing.");
    current=assertPaperDownloadUrl(new URL(location,current).toString());
  }
  if(!response?.ok) throw new Error("Download failed ("+(response?.status??"unknown")+"): "+current);
  const declared=Number(response.headers.get("content-length")||0);
  if(declared>MAX_SERVER_ARTIFACT_BYTES) throw new Error("Paper artifact exceeds the maximum permitted download size.");
  if(!response.body) throw new Error("Paper artifact response has no readable body.");
  const reader=response.body.getReader();
  const chunks=[]; let bytes=0;
  try {
    while(true) {
      const {done,value}=await reader.read();
      if(done) break;
      bytes+=value.byteLength;
      if(bytes>MAX_SERVER_ARTIFACT_BYTES) {
        await reader.cancel();
        throw new Error("Paper artifact exceeds the maximum permitted download size.");
      }
      chunks.push(Buffer.from(value));
    }
  } finally { reader.releaseLock(); }
  const buffer=Buffer.concat(chunks,bytes);
  const actual=crypto.createHash("sha256").update(buffer).digest("hex");
  if(actual.toLowerCase()!==String(expectedSha256).toLowerCase())
    throw new Error("SHA-256 mismatch for "+destination+": expected "+expectedSha256+", got "+actual);
  const requested=path.resolve(destination);
  fs.mkdirSync(path.dirname(requested),{recursive:true});
  const parent=fs.realpathSync(path.dirname(requested));
  const safeDestination=path.join(parent,path.basename(requested));
  const fd=fs.openSync(safeDestination,"wx",0o600);
  try { fs.writeFileSync(fd,buffer); fs.fsyncSync(fd); }
  catch(error) { try { fs.unlinkSync(safeDestination); } catch {} throw error; }
  finally { fs.closeSync(fd); }
  return {path:safeDestination,sha256:actual,bytes:buffer.length};
}

export async function provisionPaper({minecraftVersion,outputDir,userAgent}) {
  if(!/^\d+\.\d+(\.\d+)?$/.test(String(minecraftVersion||"")))
    throw new Error("Paper requires an explicit Minecraft version, e.g. 1.21.11.");
  if(!userAgent||!userAgent.includes("https://"))
    throw new Error("Paper downloads require an identifying User-Agent with a contact URL.");
  const headers={"User-Agent":userAgent,"Accept":"application/json"};
  const endpoint="https://fill.papermc.io/v3/projects/paper/versions/"+encodeURIComponent(minecraftVersion)+"/builds";
  const builds=await requestJson(endpoint,headers);
  if(!Array.isArray(builds)) throw new Error("Paper downloads API returned an unexpected payload.");
  const stable=builds.filter(b=>b?.channel==="STABLE"&&Number.isSafeInteger(b.id)&&b.id>0&&
    typeof b?.downloads?.["server:default"]?.url==="string"&&
    /^[a-f0-9]{64}$/i.test(String(b.downloads["server:default"].checksums?.sha256||"")))
    .sort((a,b)=>b.id-a.id)[0];
  if(!stable) throw new Error("No stable Paper build with SHA-256 metadata exists for Minecraft "+minecraftVersion+".");
  const download=stable.downloads["server:default"];
  const destination=path.resolve(outputDir,"paper-"+minecraftVersion+"-"+stable.id+".jar");
  const artifact=await downloadVerified(download.url,destination,download.checksums.sha256,{ "User-Agent":userAgent });
  return {platform:"Paper",minecraftVersion,serverVersion:String(stable.id),channel:"STABLE",downloadUrl:download.url,...artifact};
}

function signalProcessTree(child,signal) {
  if(!child.pid) return;
  if(process.platform!=="win32") {
    try { process.kill(-child.pid,signal); } catch(error) {
      if(error.code!=="ESRCH") throw error;
    }
    return;
  }
  // Windows child.kill() does not terminate descendants. Use taskkill's tree mode.
  const killer=spawn("taskkill",["/pid",String(child.pid),"/t","/f"],{stdio:"ignore",windowsHide:true});
  killer.unref();
}

export function run(command,args,{cwd,timeoutMs=30*60*1000,killGraceMs=5000}={}) {
  return new Promise((resolve,reject)=>{
    const child=spawn(command,args,{cwd,stdio:["ignore","pipe","pipe"],windowsHide:true,detached:process.platform!=="win32"});
    let output="";
    const append=chunk=>{output=(output+String(chunk)).slice(-2_000_000);};
    child.stdout.on("data",append); child.stderr.on("data",append);
    let settled=false, timedOut=false, escalation;
    const timer=setTimeout(()=>{
      if(settled)return;
      timedOut=true;
      try { signalProcessTree(child,"SIGTERM"); } catch {}
      escalation=setTimeout(()=>{
        try { signalProcessTree(child,"SIGKILL"); } catch {}
      },killGraceMs);
      escalation.unref();
    },timeoutMs);
    child.once("error",error=>{
      if(settled)return; settled=true; clearTimeout(timer); clearTimeout(escalation);
      reject(new Error(command+" failed: "+error.message+"\\n"+output));
    });
    child.once("close",(code,signal)=>{
      if(settled)return; settled=true; clearTimeout(timer);
      // Keep escalation armed: descendants may outlive the direct child after SIGTERM.
      if(!timedOut) clearTimeout(escalation);
      if(timedOut) reject(new Error(command+" timed out.\\n"+output.slice(-20000)));
      else if(code!==0) reject(new Error(command+" exited with code "+code+" ("+signal+").\\n"+output.slice(-20000)));
      else resolve(output);
    });
  });
}

export async function provisionSpigot({minecraftVersion,outputDir,buildToolsJarPath,buildToolsSha256,java="java"}) {
  if(!/^\d+\.\d+(\.\d+)?$/.test(String(minecraftVersion||"")))
    throw new Error("Spigot requires an explicit Minecraft version.");
  if(!buildToolsJarPath||!fs.existsSync(buildToolsJarPath))
    throw new Error("A locally supplied, pinned BuildTools.jar is required.");
  if(!/^[a-f0-9]{64}$/i.test(String(buildToolsSha256||"")))
    throw new Error("BuildTools.jar requires a pinned SHA-256.");
  const actualToolsHash=sha256(buildToolsJarPath);
  if(actualToolsHash.toLowerCase()!==buildToolsSha256.toLowerCase())
    throw new Error("BuildTools.jar SHA-256 mismatch.");
  const work=path.resolve(outputDir,"spigot-buildtools-"+minecraftVersion);
  const artifacts=path.resolve(outputDir,"spigot");
  fs.mkdirSync(work,{recursive:true});
  fs.mkdirSync(artifacts,{recursive:true});
  const jar=path.resolve(artifacts,"spigot-"+minecraftVersion+".jar");
  const logs=await run(java,["-jar",path.resolve(buildToolsJarPath),"--rev",minecraftVersion,
    "--output-dir",artifacts,"--final-name",path.basename(jar)],{cwd:work,timeoutMs:45*60*1000});
  if(!fs.existsSync(jar)) throw new Error("BuildTools finished but expected artifact is missing: "+jar);
  return {platform:"Spigot",minecraftVersion,serverVersion:minecraftVersion,buildToolsSha256:actualToolsHash,
    buildToolsPath:path.resolve(buildToolsJarPath),...{path:jar,sha256:sha256(jar),bytes:fs.statSync(jar).size},
    buildLog:logs.slice(-20000)};
}

export function writeServerLock(outputDir,{minecraftVersion,paper,spigot}={}) {
  if(!/^\d+\.\d+(\.\d+)?$/.test(String(minecraftVersion||"")))
    throw new Error("Server lock requires an explicit Minecraft version.");
  const root=path.resolve(outputDir);
  fs.mkdirSync(root,{recursive:true});
  const realRoot=fs.realpathSync(root);
  const normalizeArtifact=(artifact,platform)=>{
    if(!artifact||artifact.platform!==platform||artifact.minecraftVersion!==minecraftVersion)
      throw new Error("Server lock contains an unexpected platform or Minecraft version.");
    if(!/^[a-f0-9]{64}$/i.test(String(artifact.sha256||""))||!Number.isSafeInteger(artifact.bytes)||artifact.bytes<=0)
      throw new Error("Server lock contains invalid artifact integrity metadata.");
    if(platform==="Paper"&&(!Number.isSafeInteger(Number(artifact.serverVersion))||Number(artifact.serverVersion)<=0||artifact.channel!=="STABLE"))
      throw new Error("Server lock contains an invalid stable Paper build identifier.");
    if(platform==="Spigot"&&artifact.serverVersion!==minecraftVersion)
      throw new Error("Server lock contains an invalid Spigot version.");
    const artifactPath=fs.realpathSync(artifact.path);
    const relative=path.relative(realRoot,artifactPath);
    if(!relative||relative.startsWith(".."+path.sep)||relative===".."||path.isAbsolute(relative))
      throw new Error("Server artifact must be located inside the lock output directory.");
    const stat=fs.statSync(artifactPath);
    const actualHash=sha256(artifactPath);
    if(!stat.isFile()||stat.size<=0||stat.size>MAX_SERVER_ARTIFACT_BYTES||
      stat.size!==artifact.bytes||actualHash.toLowerCase()!==String(artifact.sha256).toLowerCase())
      throw new Error("Server artifact bytes do not match the supplied integrity metadata.");
    return {
      platform,
      minecraftVersion,
      serverVersion:platform==="Paper"?String(Number(artifact.serverVersion)):minecraftVersion,
      ...(platform==="Paper"?{channel:"STABLE"}:{}),
      path:artifactPath,
      sha256:artifact.sha256.toLowerCase(),
      bytes:artifact.bytes
    };
  };
  if(!paper) throw new Error("Server lock requires a verified Paper artifact.");
  const normalized={minecraftVersion,paper:normalizeArtifact(paper,"Paper")};
  if(spigot) normalized.spigot=normalizeArtifact(spigot,"Spigot");
  const destination=path.join(realRoot,"servers.lock.json");
  const fd=fs.openSync(destination,"wx",0o600);
  try {
    fs.writeFileSync(fd,JSON.stringify(normalized,null,2)+"\n");
    fs.fsyncSync(fd);
  } catch(error) {
    try { fs.unlinkSync(destination); } catch {}
    throw error;
  } finally { fs.closeSync(fd); }
  return destination;
}

if(process.argv[1]&&path.resolve(process.argv[1])===path.resolve(new URL(import.meta.url).pathname)) {
  try {
    const [minecraftVersion,outputDir="runtime-artifacts",buildToolsJarPath,buildToolsSha256]=process.argv.slice(2);
    if(!minecraftVersion) throw new Error("Usage: node runner/tools/provision-servers.mjs <minecraft-version> [output-dir] [BuildTools.jar] [BuildTools-sha256]");
    const userAgent=process.env.PAPERMC_USER_AGENT;
    const paper=await provisionPaper({minecraftVersion,outputDir,userAgent});
    const result={minecraftVersion,paper};
    if(buildToolsJarPath) result.spigot=await provisionSpigot({minecraftVersion,outputDir,buildToolsJarPath,buildToolsSha256});
    const lock=writeServerLock(outputDir,{minecraftVersion,paper,spigot:result.spigot});
    console.log("Pinned server artifacts recorded in "+lock);
  } catch(error) { console.error(error?.stack||String(error)); process.exitCode=1; }
}