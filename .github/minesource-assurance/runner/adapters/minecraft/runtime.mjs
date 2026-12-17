import fs from "node:fs";
import path from "node:path";
import crypto from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";
import { spawnSync } from "node:child_process";
import { EphemeralMinecraftServer, fileSha256 } from "./server.mjs";
import { SyntheticMinecraftClient, MAX_TOTAL_CLIENT_EVENTS } from "./client.mjs";
import { createMinecraftScenarioAdapter } from "./scenario-adapter.mjs";
import { executeScenario } from "../../core/scenario-engine.mjs";
import { createReport, addCheck, recordFileEvidence, finalizeReport, toAssuranceReport } from "../../core/report.mjs";
import { inspectManifest } from "../../core/manifest-validator.mjs";
import { syntheticUsername } from "../../core/actors.mjs";
import { inspectPluginJar, compareDescriptorToManifest } from "../../core/discovery.mjs";

function resolvePluginArtifact(manifest, cliPath) {
  const candidate=cliPath||manifest.artifact?.path;
  if(!candidate) throw new Error("Plugin artifact path is required.");
  const absolute=path.resolve(candidate);
  if(!fs.existsSync(absolute)||!fs.statSync(absolute).isFile()) throw new Error("Plugin artifact not found: "+absolute);
  return absolute;
}

const idForActor = syntheticUsername;
export const MAX_RUNTIME_ACTORS=65;
export function clientEventBufferLimit(playerActorCount) {
  if(!Number.isInteger(playerActorCount)||playerActorCount<1||playerActorCount>MAX_RUNTIME_ACTORS-1)
    throw new Error("Synthetic player actor count must be between 1 and "+(MAX_RUNTIME_ACTORS-1)+".");
  return Math.max(100,Math.floor(MAX_TOTAL_CLIENT_EVENTS/playerActorCount));
}
export function parseJavaMajor(output) {
  const text=String(output??"");
  const match=text.match(/version\s+"([^"]+)"/i)||text.match(/openjdk\s+(\d+(?:\.\d+)?)/i);
  if(!match) throw new Error("Could not determine Java version from: "+text);
  const version=match[1];
  const legacy=version.match(/^1\.([0-9]+)/);
  const modern=version.match(/^([0-9]+)/);
  const major=legacy?Number(legacy[1]):modern?Number(modern[1]):NaN;
  if(!Number.isInteger(major)||major<1) throw new Error("Invalid Java version: "+match[1]);
  return {major,version};
}

function verifyJava(java,expectedMajor) {
  const result=spawnSync(java,["-version"],{encoding:"utf8",timeout:15000});
  if(result.error) throw new Error("Cannot execute Java binary "+java+": "+result.error.message);
  if(result.status!==0) throw new Error("Java version check failed for "+java+": "+String(result.stderr||result.stdout));
  const parsed=parseJavaMajor(String(result.stderr||"")+"\n"+String(result.stdout||""));
  if(parsed.major!==Number(expectedMajor))
    throw new Error("Wrong Java runtime for Minecraft server. Expected Java "+expectedMajor+", found "+parsed.major+" ("+parsed.version+").");
  return {...parsed,binary:java};
}

export function writeJunit(report,file) {
  const escapeXml=value=>String(value??"").replace(/[&<>"']/g,c=>({
    "&":"&amp;","<":"&lt;",">":"&gt;",'"':"&quot;","'":"&apos;"
  }[c]));
  const cases=report.checks.map(check=>{
    const title=escapeXml(check.id);
    if(check.status==="passed")
      return '<testcase classname="MineSource.Assurance" name="'+title+'"/>';
    if(check.status==="skipped")
      return '<testcase classname="MineSource.Assurance" name="'+title+'"><skipped message="skipped">'+
        escapeXml(check.details||"Not executed")+'</skipped></testcase>';
    if(check.status==="blocked")
      return '<testcase classname="MineSource.Assurance" name="'+title+'"><failure type="blocked" message="blocked">'+
        escapeXml(check.details||"Blocked by missing prerequisite")+'</failure></testcase>';
    return '<testcase classname="MineSource.Assurance" name="'+title+'"><failure type="failure" message="failed">'+
      escapeXml(check.details||"Failed")+'</failure></testcase>';
  }).join("");
  const failures=report.checks.filter(c=>c.status==="failed"||c.status==="blocked").length;
  const skipped=report.checks.filter(c=>c.status==="skipped").length;
  fs.writeFileSync(file,'<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="MineSource Production Assurance" tests="'+report.checks.length+
    '" failures="'+failures+'" skipped="'+skipped+'">'+cases+'</testsuite>\n');
}

function escapeRegexLiteral(value) {
  let escaped="";
  for(const character of String(value)) {
    if("\\^$.*+?()[]{}|".includes(character)) escaped+="\\";
    escaped+=character;
  }
  return escaped;
}

export function redactText(value,manifest) {
  let text=String(value??"");
  for(const policy of manifest.messagePolicies||[]) {
    const literal=String(policy.contentPattern||"");
    if(literal) {
      const escaped=escapeRegexLiteral(literal);
      text=text.replace(new RegExp(escaped,"gi"),()=>"[REDACTED:"+String(policy.id)+"]");
    }
  }
  text=text.replace(/((?:password|token|secret|api[-_]?key|authorization)\s*[:=]\s*)(?:"[^"]*"|'[^']*'|[^\s,;]+)/gi,"$1[REDACTED]");
  text=text.replace(/(Bearer\s+)[A-Za-z0-9._~+\/-]+=*/gi,"$1[REDACTED]");
  return text;
}

function sanitizeClientEvents(actors) {
  const result={};
  for(const [id,client] of actors) {
    result[id]={
      eventsDropped:client.eventsDropped||0,
      eventsTextTruncated:client.eventsTextTruncated||0,
      events:client.snapshot().map(event=>({
        sequence:event.sequence,at:event.at,actor:event.actor,role:event.role,channel:event.channel,
        textSha256:crypto.createHash("sha256").update(String(event.text??"")).digest("hex"),
        textLength:String(event.text??"").length,
        textTruncated:event.textTruncated===true,
        originalTextBytes:event.originalTextBytes??String(event.text??"").length,
        contentOmitted:true
      }))
    };
  }
  return result;
}

export function parseBridgeMetrics(response,pluginName) {
  const expected=("MSQA|METRICS|"+pluginName+"|").toLowerCase();
  const line=String(response||"").split(/\r?\n/).find(value=>value.toLowerCase().includes(expected));
  if(!line) throw new Error("Bukkit QA bridge metrics unavailable for "+pluginName+": "+String(response));
  const parts=line.trim().split("|");
  if(parts.length<5||parts[0]!=="MSQA"||parts[1]!=="METRICS") throw new Error("Invalid QA metrics response: "+line);
  const metrics={pluginName:parts[2]};
  for(let i=3;i+1<parts.length;i+=2) {
    const value=Number(parts[i+1]);
    if(!Number.isFinite(value)) throw new Error("Invalid numeric metric "+parts[i]+": "+parts[i+1]);
    metrics[parts[i]]=value;
  }
  const required=["heapUsedBytes","heapCommittedBytes","heapMaxBytes","nonHeapUsedBytes",
    "gcCollectionCount","gcCollectionTimeMs","processCpuLoadP95","threadCount",
    "pluginPendingTasks","totalPendingTasks","entityCount","loadedChunks","onlinePlayers"];
  for(const key of required) if(!Object.hasOwn(metrics,key)) throw new Error("Missing QA runtime metric: "+key);
  if(metrics.processCpuLoadP95<0||metrics.processCpuLoadP95>1)
    throw new Error("Invalid processCpuLoadP95; expected a normalized value from 0 to 1.");
  return metrics;
}

export function parseBridgeInfo(response,expectedApiVersion) {
  const line=String(response||"").split(/\r?\n/).find(value=>value.includes("MSQA|INFO|MineSourceQABridge|"));
  if(!line) throw new Error("Bukkit QA bridge metadata unavailable: "+String(response));
  const parts=line.trim().split("|");
  if(parts.length!==5||parts[0]!=="MSQA"||parts[1]!=="INFO")
    throw new Error("Invalid QA bridge metadata response: "+line);
  const info={name:parts[2],version:parts[3],paperApiVersion:parts[4]};
  if(info.paperApiVersion!==expectedApiVersion)
    throw new Error("QA bridge compiled against Paper API "+info.paperApiVersion+" but manifest pins "+expectedApiVersion+".");
  return info;
}

export function evaluatePerformanceDelta(platform,baseline,current,budgets) {
  const spigotLike=platform==="Spigot";
  const metricName=spigotLike?"tickIntervalP95Ms":"msptP95";
  const budgetName=spigotLike?"maxTickIntervalDeltaP95Ms":"maxMsptDeltaP95";
  const budget=Number(budgets?.[budgetName]);
  const before=Number(baseline?.[metricName]);
  const after=Number(current?.[metricName]);
  if(!Number.isFinite(before)||!Number.isFinite(after)) {
    return {passed:false,metricName,budget,deltaMs:null,
      error:"Required "+metricName+" measurement is unavailable on "+platform+"."};
  }
  if(!Number.isFinite(budget)||budget<0) {
    return {passed:false,metricName,budget,deltaMs:after-before,
      error:"Performance budget "+budgetName+" is missing or invalid."};
  }
  const deltaMs=after-before;
  return {
    passed:deltaMs<=budget,
    metricName,budget,deltaMs,
    error:deltaMs>budget
      ?metricName+" delta p95 grew by "+deltaMs.toFixed(3)+" ms above budget "+budget+" ms."
      :null
  };
}

export function evaluateAdditionalResourceBudgets(baseline,current,budgets={}) {
  const errors=[];
  const gcDelta=Number(current?.gcCollectionCount)-Number(baseline?.gcCollectionCount);
  const maxGc=Number(budgets.maxGcCollectionsDelta);
  if(!Number.isFinite(gcDelta)||!Number.isFinite(maxGc)||maxGc<0)
    errors.push("GC collection count or maxGcCollectionsDelta budget is unavailable or invalid.");
  else if(gcDelta>maxGc)
    errors.push("GC collection count grew by "+gcDelta+" above maxGcCollectionsDelta "+maxGc+".");
  const cpu=Number(current?.processCpuLoadP95);
  const maxCpu=Number(budgets.maxProcessCpuLoadP95);
  if(!Number.isFinite(cpu)||!Number.isFinite(maxCpu)||maxCpu<0||maxCpu>1)
    errors.push("Process CPU p95 or maxProcessCpuLoadP95 budget is unavailable or invalid.");
  else if(cpu>maxCpu)
    errors.push("Process CPU p95 "+cpu.toFixed(3)+" exceeds maxProcessCpuLoadP95 "+maxCpu+".");
  return {passed:errors.length===0,errors,gcDelta,processCpuLoadP95:cpu};
}

export async function runSyntheticLoadProfile(profile,actors,options={}) {
  const signal=options.signal;
  const actorIds=profile.actorIds||[];
  const players=Number(profile.players);
  const durationSeconds=Number(profile.durationSeconds);
  const actionsPerSecond=Number(profile.actionsPerSecond);
  const minimumRateRatio=Number(profile.minimumRateRatio??0.9);
  if(!Number.isFinite(minimumRateRatio)||minimumRateRatio<0.5||minimumRateRatio>1) throw new Error(profile.id+" minimumRateRatio must be between 0.5 and 1.");
  if(!Array.isArray(actorIds)||actorIds.length===0) throw new Error(profile.id+" requires actorIds.");
  if(players!==actorIds.length) throw new Error(profile.id+" players must equal actorIds length.");
  if(!/^\/[^\r\n]{1,255}$/.test(String(profile.command||""))) throw new Error(profile.id+" command must be an explicit slash command.");
  if(!Number.isFinite(durationSeconds)||durationSeconds<1||durationSeconds>3600) throw new Error(profile.id+" durationSeconds is outside the allowed range.");
  if(!Number.isFinite(actionsPerSecond)||actionsPerSecond<=0||actionsPerSecond>1000) throw new Error(profile.id+" actionsPerSecond is outside the allowed range.");
  if(durationSeconds*actionsPerSecond>100000) throw new Error(profile.id+" exceeds the 100000 dispatch safety budget.");
  const clients=actorIds.map(id=>{
    const client=actors.get(id);
    if(!client||!client.connected) throw new Error(profile.id+" references unavailable synthetic actor "+id);
    return {id,client};
  });
  const start=Date.now();
  const deadline=start+durationSeconds*1000;
  const intervalMs=1000/actionsPerSecond;
  let nextDispatch=start;
  let count=0;
  let errors=0;
  const actorDispatches=new Map(actorIds.map(id=>[id,0]));
  let index=0;
  while(Date.now()<deadline) {
    if(signal?.aborted) throw signal.reason||new Error("Synthetic load profile was cancelled.");
    const wait=Math.max(0,nextDispatch-Date.now());
    if(wait>0) await delay(wait,undefined,signal?{signal}:undefined);
    if(signal?.aborted) throw signal.reason||new Error("Synthetic load profile was cancelled.");
    if(Date.now()>=deadline) break;
    const selected=clients[index%clients.length];
    index++;
    try {
      await selected.client.command(profile.command,0,signal);
      count++;
      actorDispatches.set(selected.id,actorDispatches.get(selected.id)+1);
    } catch(error) {
      if(signal?.aborted) throw signal.reason||error;
      errors++;
    }
    nextDispatch+=intervalMs;
    if(nextDispatch<Date.now()-intervalMs) nextDispatch=Date.now();
  }
  const elapsedMs=Date.now()-start;
  return {
    id:profile.id,commandSha256:crypto.createHash("sha256").update(String(profile.command)).digest("hex"),players:clients.length,minimumRateRatio,
    durationMs:elapsedMs,actionsPerSecondConfigured:actionsPerSecond,
    dispatched:count,errors,actualActionsPerSecond:elapsedMs>0?count/(elapsedMs/1000):0,
    actorDispatches:Object.fromEntries(actorDispatches),
    passed:errors===0&&count>0&&(elapsedMs>0?count/(elapsedMs/1000):0)>=actionsPerSecond*minimumRateRatio
  };
}

async function readBridgeMetrics(server,pluginName) {
  const response=await server.command("msqa metrics "+pluginName);
  return parseBridgeMetrics(response,pluginName);
}

export function resolveSupportPlugins(providers=[]) {
  const resolved=(providers||[]).map(provider=>{
    const jarPath=path.resolve(provider.jarPath||"");
    const required=provider.required!==false;
    if(!fs.existsSync(jarPath)) {
      if(required) throw new Error("Required support plugin JAR missing: "+provider.name+" at "+jarPath);
      return {name:provider.name,path:null,sha256:null,required:false,available:false};
    }
    const actual=fileSha256(jarPath);
    if(actual.toLowerCase()!==String(provider.sha256||"").toLowerCase())
      throw new Error("Support plugin SHA-256 mismatch for "+provider.name);
    return {name:provider.name,path:jarPath,sha256:actual,required,available:true};
  });
  return {all:resolved,active:resolved.filter(provider=>provider.available)};
}

export function assessPokaYokeCoverage(manifest={}) {
  const configured=manifest.pokaYoke?.requiredDimensions||[];
  const scenarios=manifest.scenarios||[];
  const exemptions=manifest.pokaYoke?.notApplicableDimensions||[];
  const coveredBy=new Map();
  const errors=[];
  const exemptedBy=new Map();
  for(const scenario of scenarios) {
    if(scenario.required===false) continue;
    for(const dimension of scenario.covers||[]) {
      if(!coveredBy.has(dimension)) coveredBy.set(dimension,[]);
      coveredBy.get(dimension).push(scenario.id);
    }
  }
  for(const entry of exemptions) {
    const dimension=String(entry?.dimension||"");
    const justification=String(entry?.justification||"").trim();
    if(!configured.includes(dimension)) errors.push("Poka-Yoke not-applicable dimension is not declared required: "+dimension);
    if(exemptedBy.has(dimension)) errors.push("Poka-Yoke not-applicable dimension is duplicated: "+dimension);
    if(justification.length<20) errors.push("Poka-Yoke exemption for "+dimension+" requires a justification of at least 20 characters.");
    exemptedBy.set(dimension,justification);
  }
  for(const dimension of configured) {
    const covered=coveredBy.has(dimension);
    const exempted=exemptedBy.has(dimension);
    if(covered&&exempted) errors.push("Poka-Yoke dimension "+dimension+" cannot be both tested and marked not applicable.");
    else if(!covered&&!exempted) errors.push("Poka-Yoke dimension has no required executable scenario or justified exemption: "+dimension);
  }
  return {
    passed:errors.length===0,
    required:configured.length,
    covered:[...coveredBy.keys()].filter(dimension=>configured.includes(dimension)),
    exempted:[...exemptedBy.keys()],
    missing:configured.filter(dimension=>!coveredBy.has(dimension)&&!exemptedBy.has(dimension)),
    errors
  };
}

export function validateRuntimeManifest(manifest) {
  const errors=[];
  if(!/^[a-f0-9]{64}$/i.test(String(manifest.artifact?.sha256||"")))
    errors.push("artifact.sha256 must pin the exact plugin JAR bytes.");
  const platforms=manifest.platforms||[];
  const supportedRuntimePlatforms=new Set(["Paper","Spigot","Purpur"]);
  const requiredPlatforms=platforms.filter(p=>p.required===true);
  if(requiredPlatforms.length===0) errors.push("At least one required Bukkit runtime platform must be declared.");
  const platformNames=new Set();
  for(const p of platforms) {
    if(platformNames.has(p.name)) errors.push("Duplicate platform config: "+p.name);
    platformNames.add(p.name);
    if(p.required!==true) continue;
    if(!supportedRuntimePlatforms.has(p.name)) {
      errors.push("Required platform is not supported by the Minecraft runtime adapter: "+p.name);
      continue;
    }
    if(!p.serverJarPath) errors.push(p.name+" serverJarPath is required for ephemeral runtime");
    if(!/^[a-f0-9]{64}$/i.test(String(p.serverJarSha256||""))) errors.push(p.name+" requires a pinned serverJarSha256");
    if(!p.minecraftVersion||!p.serverVersion) errors.push(p.name+" Minecraft and server versions must be pinned");
    if(!Number.isInteger(p.javaVersion)||p.javaVersion<17) errors.push(p.name+" must declare a supported Java version.");
    if(!p.javaExecutable) errors.push(p.name+" must declare javaExecutable.");
  }

  const execution=manifest.execution||{};
  if(!execution.permissionBridgeJarPath) errors.push("permissionBridgeJarPath is required.");
  if(!/^[a-f0-9]{64}$/i.test(String(execution.permissionBridgeSha256||""))) errors.push("permissionBridgeSha256 must be a pinned SHA-256.");
  if(!execution.permissionBridgeApiVersion) errors.push("permissionBridgeApiVersion is required.");
  for(const provider of execution.supportPlugins||[]) {
    if(!provider.name||!provider.jarPath||!/^[a-f0-9]{64}$/i.test(String(provider.sha256||"")))
      errors.push("Every support plugin requires name, jarPath and pinned SHA-256.");
  }
  if(!/^[A-Za-z0-9_.-]{1,64}$/.test(String(manifest.plugin?.name||"")))
    errors.push("Plugin name must be a single safe Bukkit plugin identifier for runtime metrics.");
  const profiles=execution.actors||[];
  if(profiles.length>MAX_RUNTIME_ACTORS)
    errors.push("Runtime supports at most "+MAX_RUNTIME_ACTORS+" total actors (including console) to bound server and client resources.");
  const roles=new Set(profiles.map(a=>a.role));
  for(const role of ["console","admin","issuer","target","bystander","player"])
    if(!roles.has(role)) errors.push("Runtime actor role required: "+role);

  const actorIds=new Set();
  const usernames=new Set();
  for(const profile of profiles) {
    if(!profile.id||actorIds.has(profile.id)) errors.push("Actor IDs must be present and unique: "+profile.id);
    actorIds.add(profile.id);
    try {
      const username=idForActor(profile.id);
      if(usernames.has(username)) errors.push("Synthetic player usernames collide after normalization: "+profile.id);
      usernames.add(username);
    } catch(error) {
      errors.push("Invalid synthetic actor ID "+profile.id+": "+String(error?.message||error));
    }
  }

  const timeouts=manifest.execution?.timeouts;
  if(!timeouts) errors.push("Runtime timeouts are required.");
  else {
    for(const key of ["startupSeconds","stepSeconds","scenarioSeconds","shutdownSeconds"])
      if(!Number.isInteger(timeouts[key])||timeouts[key]<1) errors.push("Invalid runtime timeout: "+key);
  }

  if(typeof execution.clientVersion!=="string"||!execution.clientVersion.trim()) errors.push("A pinned synthetic clientVersion is required.");
  const performanceBudgets=manifest.performance?.budgets||{};
  for(const key of ["maxMsptDeltaP95","maxTickIntervalDeltaP95Ms","maxHeapDeltaMb","maxTaskLeakCount",
    "maxGcCollectionsDelta","maxProcessCpuLoadP95"]) {
    const value=Number(performanceBudgets[key]);
    if(!Number.isFinite(value)||value<0) errors.push("Performance budget "+key+" must be present and non-negative.");
    if(key==="maxProcessCpuLoadP95"&&value>1) errors.push("Performance budget maxProcessCpuLoadP95 must not exceed 1.");
  }

  const worldProfiles=profiles.filter(profile=>profile.role!=="console");
  for(const profile of worldProfiles) {
    const worldName=profile.world||"world";
    if(!/^[A-Za-z0-9_-]{1,32}$/.test(worldName))
      errors.push("Invalid synthetic world name for actor "+profile.id+": "+worldName);
  }

  const loadProfiles=manifest.performance?.loadProfiles||[];
  const syntheticIds=new Set(profiles.filter(profile=>profile.role!=="console").map(profile=>profile.id));
  const loadProfileIds=new Set();
  for(const profile of loadProfiles) {
    if(!profile.id||loadProfileIds.has(profile.id)) errors.push("Load profile IDs must be present and unique: "+profile.id);
    loadProfileIds.add(profile.id);
    if(!/^\/[^\r\n]{1,255}$/.test(String(profile.command||""))) errors.push(profile.id+" requires an explicit safe slash command.");
    if(!Array.isArray(profile.actorIds)||profile.actorIds.length===0) errors.push(profile.id+" requires actorIds.");
    if(Number(profile.players)!==profile.actorIds?.length) errors.push(profile.id+" players must equal actorIds length.");
    if(Number(profile.durationSeconds)<1||Number(profile.durationSeconds)>3600) errors.push(profile.id+" durationSeconds must be between 1 and 3600.");
    if(timeouts&&Number(profile.durationSeconds)>Number(timeouts.scenarioSeconds)) errors.push(profile.id+" durationSeconds cannot exceed execution.timeouts.scenarioSeconds.");
    if(!Number.isFinite(Number(profile.actionsPerSecond))||Number(profile.actionsPerSecond)<=0||Number(profile.actionsPerSecond)>1000)
      errors.push(profile.id+" actionsPerSecond must be greater than 0 and at most 1000.");
    if(profile.minimumRateRatio!==undefined&&(!Number.isFinite(Number(profile.minimumRateRatio))||Number(profile.minimumRateRatio)<0.5||Number(profile.minimumRateRatio)>1))
      errors.push(profile.id+" minimumRateRatio must be between 0.5 and 1.");
    if(Number(profile.durationSeconds)*Number(profile.actionsPerSecond)>100000)
      errors.push(profile.id+" exceeds the 100000 dispatch safety budget.");
    for(const actorId of profile.actorIds||[]) if(!syntheticIds.has(actorId)) errors.push(profile.id+" references unknown/non-player load actor "+actorId);
  }

  const scenarios=manifest.scenarios||[];
  const scenarioIds=new Set();
  for(const scenario of scenarios) {
    if(!scenario.id||scenarioIds.has(scenario.id)) errors.push("Scenario IDs must be present and unique: "+scenario.id);
    scenarioIds.add(scenario.id);
    if(!Array.isArray(scenario.steps)||scenario.steps.length===0) errors.push(scenario.id+" has no executable steps");
    if(!Array.isArray(scenario.assertions)||scenario.assertions.length===0) errors.push(scenario.id+" has no assertions");
    if(scenario.stateChanges===true&&(!Array.isArray(scenario.cleanup)||scenario.cleanup.length===0))
      errors.push(scenario.id+" changes state but has no cleanup");
    if(scenario.required!==false&&Array.isArray(scenario.platforms)) {
      const requiredNames=requiredPlatforms.map(platform=>platform.name);
      for(const name of requiredNames) if(!scenario.platforms.includes(name))
        errors.push(scenario.id+" is required but omits required runtime platform "+name+".");
      for(const name of scenario.platforms) if(!requiredNames.includes(name))
        errors.push(scenario.id+" targets undeclared or optional runtime platform "+name+".");
    }
    if(Array.isArray(scenario.platforms)&&scenario.platforms.length===0)
      errors.push(scenario.id+" platforms cannot be an empty array.");
    for(const step of scenario.steps||[]) {
      if(!["console-command","player-command","player-chat","fuzz-command","gui-crawl","persistence-lock","protocol-fuzz","click-slot","close-window","wait","disconnect","reconnect"].includes(step.action))
        errors.push(scenario.id+" has unsupported runtime action "+step.action);
      if(step.actor!=="console"&&!actorIds.has(step.actor))
        errors.push(scenario.id+" references unknown actor "+step.actor);
      if(step.action==="console-command"&&step.actor!=="console")
        errors.push(scenario.id+" console-command must use the console actor.");
      if(step.action==="protocol-fuzz") {
        if(step.actor!=="console") errors.push(scenario.id+" protocol-fuzz must use the console actor.");
        const limits=[["maxCases",1,6],["timeoutMs",100,5000],["intervalMs",50,1000]];
        for(const [key,min,max] of limits) if(step[key]!==undefined&&(!Number.isInteger(step[key])||step[key]<min||step[key]>max))
          errors.push(scenario.id+" protocol-fuzz "+key+" must be between "+min+" and "+max+".");
      }
      if(step.action==="persistence-lock") {
        if(step.actor!=="console") errors.push(scenario.id+" persistence-lock must use the console actor.");
        if(!/^[A-Za-z0-9_-]{1,48}$/.test(String(step.lockId||"")))
          errors.push(scenario.id+" persistence-lock requires a safe lockId.");
        const databasePath=String(step.databasePath||"");
        if(!/^plugins\/[A-Za-z0-9_-]{1,48}\/[A-Za-z0-9_./-]{1,180}\.(?:db|sqlite|sqlite3)$/i.test(databasePath)||
           databasePath.split("/").some(part=>part===".."||part==="."||part===""))
          errors.push(scenario.id+" persistence-lock requires an existing database path inside plugins/<plugin>/.");
        if(!Array.isArray(scenario.cleanup)||!scenario.cleanup.includes("persistence-unlock:"+String(step.lockId||"")))
          errors.push(scenario.id+" persistence-lock must declare matching persistence-unlock cleanup.");
      }
      if(step.action==="gui-crawl") {
        if(step.actor==="console") errors.push(scenario.id+" gui-crawl requires a player actor.");
        if(step.readOnlyNavigationOnly!==true) errors.push(scenario.id+" gui-crawl must explicitly acknowledge read-only navigation.");
        if(!/^\/[A-Za-z0-9_./ -]{1,120}$/.test(String(step.rootCommand||"")))
          errors.push(scenario.id+" gui-crawl requires a safe rootCommand.");
        if(!Array.isArray(step.allowedItemNames)||step.allowedItemNames.length===0)
          errors.push(scenario.id+" gui-crawl requires an explicit allowedItemNames list.");
        for(const name of step.allowedItemNames||[]) if(!/^[a-z0-9_]+$/i.test(String(name)))
          errors.push(scenario.id+" gui-crawl has an invalid navigation item name: "+name);
        const guiLimits=[["maxStates",1,500],["maxDepth",0,10],["maxClicks",1,2000],["waitMs",50,1500]];
        for(const [key,min,max] of guiLimits) if(step[key]!==undefined&&(!Number.isInteger(step[key])||step[key]<min||step[key]>max))
          errors.push(scenario.id+" gui-crawl "+key+" must be between "+min+" and "+max+".");
      }
      if(step.action==="fuzz-command") {
        const template=String(step.template||"");
        const maxPayloadLength=Number(step.maxPayloadLength??180);
        if(step.actor==="console") errors.push(scenario.id+" fuzz-command requires a synthetic player actor.");
        if(!template.startsWith("/")||template.split("{input}").length!==2)
          errors.push(scenario.id+" fuzz-command requires exactly one {input} placeholder in a slash command.");
        if(!Number.isInteger(step.iterations??32)||(step.iterations??32)<1||(step.iterations??32)>1000)
          errors.push(scenario.id+" fuzz-command iterations must be between 1 and 1000.");
        if(!Number.isInteger(maxPayloadLength)||maxPayloadLength<1||maxPayloadLength>220)
          errors.push(scenario.id+" fuzz-command maxPayloadLength must be between 1 and 220.");
        if(template.length-7+maxPayloadLength>256)
          errors.push(scenario.id+" fuzz-command may exceed the Minecraft chat command limit.");
      }
      if(["player-command","player-chat","click-slot","close-window","disconnect","reconnect"].includes(step.action)&&step.actor==="console")
        errors.push(scenario.id+" "+step.action+" requires a player actor.");
    }
    for(const assertion of scenario.assertions||[]) if(String(assertion).startsWith("message-policy:")) {
      const id=String(assertion).slice("message-policy:".length);
      if(!(manifest.messagePolicies||[]).some(p=>p.id===id)) errors.push(scenario.id+" references unknown message policy "+id);
    }
  }
  if(!scenarios.some(s=>s.required!==false)) errors.push("At least one required scenario is required for runtime execution.");

  const nonConsoleProfiles=profiles.filter(profile=>profile.role!=="console");
  for(const policy of manifest.messagePolicies||[]) {
    if(policy.visibility==="public-global"&&Number(policy.minimumRecipients)<3)
      errors.push(policy.id+" must require at least three online synthetic recipients.");
    if(policy.visibility==="public-global"&&Number(policy.minimumRecipients)>nonConsoleProfiles.length)
      errors.push(policy.id+" minimumRecipients exceeds the number of synthetic player actors.");
    if(policy.visibility==="public-world") {
      const scope=profiles.find(profile=>profile.id===policy.scopeActor);
      if(!scope||scope.role==="console") errors.push(policy.id+" scopeActor must identify a connected player actor.");
      const scopeWorld=scope?.world||"world";
      const same=nonConsoleProfiles.filter(profile=>(profile.world||"world")===scopeWorld).length;
      const other=nonConsoleProfiles.filter(profile=>(profile.world||"world")!==scopeWorld).length;
      if(same<Number(policy.minimumSameWorldRecipients||0)) errors.push(policy.id+" does not have enough configured same-world actors.");
      if(other<Number(policy.minimumOtherWorldRecipients||0)) errors.push(policy.id+" does not have enough configured other-world actors.");
    }
    if(policy.visibility==="public-permission") {
      const permission=String(policy.permission||"");
      if(!/^[A-Za-z0-9._:-]{1,128}$/.test(permission)) errors.push(policy.id+" has an invalid permission node.");
      const holders=nonConsoleProfiles.filter(profile=>profile.operator===true||profile.permissions?.includes("*")||profile.permissions?.includes(permission)).length;
      const bystanders=nonConsoleProfiles.filter(profile=>profile.operator!==true&&!profile.permissions?.includes("*")&&
        !profile.permissions?.includes(permission)).length;
      if(holders<Number(policy.minimumPermissionHolders||0)) errors.push(policy.id+" does not have enough configured permission-holder actors.");
      if(bystanders<Number(policy.minimumBystanders||0)) errors.push(policy.id+" does not have enough configured bystander actors.");
    }
    if(!Array.isArray(policy.tests)||policy.tests.length===0) errors.push(policy.id+" must link at least one executable message policy scenario.");
    for(const id of policy.tests||[]) {
      const scenario=scenarios.find(s=>s.id===id);
      if(!scenario) errors.push(policy.id+" references unknown scenario "+id);
      else if(!(scenario.assertions||[]).includes("message-policy:"+policy.id))
        errors.push(policy.id+" is not asserted by scenario "+id);
      else if(scenario.required===false)
        errors.push(policy.id+" message-routing scenario "+id+" must be required.");
      else if(Array.isArray(scenario.platforms)&&requiredPlatforms.some(platform=>!scenario.platforms.includes(platform.name)))
        errors.push(policy.id+" routing scenario "+id+" must run on every required runtime platform.");
    }
  }
  errors.push(...assessPokaYokeCoverage(manifest).errors);
  return errors;
}

export async function runMinecraftMatrix(manifest, options={}) {
  const contract=inspectManifest(manifest);
  if(!contract.valid) throw new Error("Production manifest rejected:\\n- "+contract.errors.join("\\n- "));
  const runtimeErrors=validateRuntimeManifest(manifest);
  if(runtimeErrors.length) throw new Error("Runtime manifest rejected:\n- "+runtimeErrors.join("\n- "));

  const pluginJar=resolvePluginArtifact(manifest,options.pluginJar);
  const pluginHash=fileSha256(pluginJar);
  const expectedPluginHash=String(manifest.artifact?.sha256||"").toLowerCase();
  if(!/^[a-f0-9]{64}$/.test(expectedPluginHash))
    throw new Error("Manifest must pin artifact.sha256 to the exact plugin JAR.");
  if(pluginHash.toLowerCase()!==expectedPluginHash)
    throw new Error("Plugin artifact SHA-256 mismatch: manifest does not describe the supplied JAR.");
  const discovered=inspectPluginJar(pluginJar);
  const discoveryComparisons=discovered.descriptors.map(descriptor=>compareDescriptorToManifest(descriptor,manifest));
  const discoveryFindings=discoveryComparisons.flatMap(comparison=>comparison.findings);
  const highDiscoveryFindings=discoveryFindings.filter(finding=>finding.severity==="high");
  const bridgeJar=path.resolve(manifest.execution.permissionBridgeJarPath);
  if(!fs.existsSync(bridgeJar)) throw new Error("QA permission bridge JAR missing: "+bridgeJar);
  const bridgeHash=fileSha256(bridgeJar);
  if(bridgeHash.toLowerCase()!==manifest.execution.permissionBridgeSha256.toLowerCase())
    throw new Error("QA permission bridge SHA-256 mismatch.");
  const supportResolution=resolveSupportPlugins(manifest.execution.supportPlugins||[]);
  const supportPlugins=supportResolution.all;
  const activeSupportPlugins=supportResolution.active;
  const outputDir=path.resolve(options.outputDir||"production-assurance");
  fs.mkdirSync(outputDir,{recursive:true});
  const report=createReport(
    {plugin:manifest.plugin,artifactSha256:pluginHash,repository:manifest.plugin.repository,
      commit:options.commit||process.env.GITHUB_SHA||"local"},
    {contract:3,version:options.runnerVersion||"0.1.0"}
  );
  const requiredEvidence=["serverLogs","junit","metrics","artifact","discovery","integrations"];
  if(manifest.evidence?.clientLogs===true) requiredEvidence.push("clientLogs");
  if(manifest.evidence?.jfr===true) requiredEvidence.push("jfr");
  const integrationFile=path.join(outputDir,"support-plugin-resolution.json");
  fs.writeFileSync(integrationFile,JSON.stringify(supportPlugins,null,2)+"\n");
  recordFileEvidence(report,"support-plugin-resolution","integrations",integrationFile);
  addCheck(report,{
    id:"integration.support-plugin-resolution",
    status:"passed",required:true,evidence:"support-plugin-resolution",
    details:supportPlugins.map(provider=>provider.available
      ?provider.name+" installed and SHA-256 verified"
      :provider.name+" optional provider absent (declared optional)").join("; ")||"No external support plugins declared."
  });

  const discoveryFile=path.join(outputDir,"plugin-discovery.json");
  fs.writeFileSync(discoveryFile,JSON.stringify({
    artifactSha256:pluginHash,
    descriptors:discovered.descriptors,
    comparisons:discoveryComparisons,
    findings:discoveryFindings
  },null,2)+"\n");
  recordFileEvidence(report,"plugin-discovery","discovery",discoveryFile);
  addCheck(report,{
    id:"discovery.descriptor-inventory",
    status:highDiscoveryFindings.length===0?"passed":"failed",
    required:true,
    evidence:"plugin-discovery",
    details:highDiscoveryFindings.map(f=>f.message).join("; ")||"JAR descriptor inventory matches the declared manifest."
  });

  const metrics=[];
  let scenarioFailure=highDiscoveryFindings.length>0;

  const matrix=manifest.platforms.filter(p=>p.required===true&&["Paper","Spigot","Purpur"].includes(p.name));
  for(const platform of matrix) {
    const server=new EphemeralMinecraftServer({
      platform:platform.name,
      serverJar:path.resolve(platform.serverJarPath),
      serverJarSha256:platform.serverJarSha256,
      pluginJar,
      pluginName:manifest.plugin.name,
      startupTimeoutSeconds:manifest.execution.timeouts.startupSeconds,
      supportPluginJars:[bridgeJar,...activeSupportPlugins.map(p=>p.path)],
      supportPluginNames:["MineSourceQABridge",...activeSupportPlugins.map(p=>p.name)],
      maxPlayers:Math.max(20,manifest.execution.actors.length+5),
      java:platform.javaExecutable||"java"
    });
    const actors=new Map();
    const platformStart=Date.now();
    let runtimeStarted=false;
    let javaInfo=null;

    try {
      javaInfo=verifyJava(platform.javaExecutable||"java",platform.javaVersion);
      const meta=await server.start();
      runtimeStarted=true;
      const bridgeInfo=parseBridgeInfo(
        await server.command("msqa info"),
        manifest.execution.permissionBridgeApiVersion
      );
      metrics.push({platform:platform.name,stage:"bridge",...bridgeInfo});

      const playerActorProfiles=manifest.execution.actors.filter(a=>a.role!=="console");
      const maxEventsPerActor=clientEventBufferLimit(playerActorProfiles.length);
      for(const profile of playerActorProfiles) {
        const client=new SyntheticMinecraftClient({
          port:meta.port,
          username:idForActor(profile.id),
          role:profile.role,
          version:manifest.execution.clientVersion||false,
          maxEvents:maxEventsPerActor
        });
        await client.connect(manifest.execution.timeouts.startupSeconds*1000);
        actors.set(profile.id,client);
      }

      const playerProfiles=manifest.execution.actors.filter(a=>a.role!=="console");
      const worldNames=[...new Set(playerProfiles.map(profile=>profile.world||"world"))];
      for(const worldName of worldNames) {
        if(!/^[A-Za-z0-9_-]{1,32}$/.test(worldName))
          throw new Error("Unsafe synthetic world name: "+worldName);
        const created=String(await server.command("msqa createworld "+worldName));
        if(!created.includes("MSQA|WORLD_CREATED|"+worldName))
          throw new Error("Failed to create isolated fixture world "+worldName+": "+created);
      }
      for(const profile of playerProfiles) {
        const username=idForActor(profile.id);
        const worldName=profile.world||"world";
        const moved=String(await server.command("msqa teleportworld "+username+" "+worldName));
        if(!moved.includes("MSQA|TELEPORTED|"+username+"|"+worldName+"|true"))
          throw new Error("Failed to place synthetic actor "+profile.id+" in "+worldName+": "+moved);
      }

      for(const profile of playerProfiles) {
        const username=idForActor(profile.id);
        await server.command((profile.operator===true?"op ":"deop ")+username);
        for(const permission of profile.permissions||[]) {
          if(permission==="*"&&profile.operator===true) continue;
          if(!/^[A-Za-z0-9._:-]{1,128}$/.test(permission))
            throw new Error("Invalid permission in actor profile "+profile.id+": "+permission);
          const response=String(await server.command("msqa perm "+username+" "+permission+" true"));
          if(!response.includes("MSQA|PERM|"+username+"|"+permission+"|true"))
            throw new Error("Failed to grant real Bukkit permission "+permission+" to "+profile.id+": "+response);
        }
        for(const permission of profile.deniedPermissions||[]) {
          if(!/^[A-Za-z0-9._:-]{1,128}$/.test(permission))
            throw new Error("Invalid denied permission in actor profile "+profile.id+": "+permission);
          const response=String(await server.command("msqa perm "+username+" "+permission+" false"));
          if(!response.includes("MSQA|PERM|"+username+"|"+permission+"|false"))
            throw new Error("Failed to revoke real Bukkit permission "+permission+" from "+profile.id+": "+response);
        }
      }

      const adapter=createMinecraftScenarioAdapter({server,actors,manifest});
      const warmupSeconds=Math.max(5,Math.min(120,Number(manifest.performance.warmupSeconds||10)));
      await delay(warmupSeconds*1000);
      const baselineMetrics=await readBridgeMetrics(server,manifest.plugin.name);
      metrics.push({platform:platform.name,stage:"baseline",warmupSeconds,...baselineMetrics});
      addCheck(report,{id:"runtime."+platform.name+".startup",status:"passed",evidence:"pending"});
      const initialClientEventLoss=[...actors.values()].reduce((total,client)=>total+(client.eventsDropped||0)+(client.eventsTextTruncated||0),0);
      addCheck(report,{
        id:"runtime."+platform.name+".client-event-integrity",
        status:initialClientEventLoss===0?"passed":"failed",required:true,evidence:"pending",
        details:initialClientEventLoss===0?"Synthetic client event capture remained complete during startup and warmup.":
          "Synthetic client event capture lost or truncated "+initialClientEventLoss+" event(s) during startup or warmup."
      });
      if(initialClientEventLoss>0) scenarioFailure=true;

      let platformHalted=false;
      for(const scenario of manifest.scenarios.filter(s=>!s.platforms||s.platforms.includes(platform.name))) {
        const scenarioStarted=Date.now();
        const clientEventLossBefore=[...actors.values()].reduce((total,client)=>total+(client.eventsDropped||0)+(client.eventsTextTruncated||0),0);
        const result=await executeScenario(scenario,adapter,{platform,actors,server,manifest},{
          stepTimeoutSeconds:manifest.execution.timeouts.stepSeconds,
          scenarioTimeoutSeconds:manifest.execution.timeouts.scenarioSeconds,
          cleanupTimeoutSeconds:manifest.execution.timeouts.stepSeconds,
          failOnScenarioFailure:true
        });
        const clientEventLossAfter=[...actors.values()].reduce((total,client)=>total+(client.eventsDropped||0)+(client.eventsTextTruncated||0),0);
        if(clientEventLossAfter>clientEventLossBefore) {
          result.status="failed";
          result.errors.push("Synthetic client event capture dropped or truncated evidence during this scenario.");
        }
        if(result.halted) {
          platformHalted=true;
          scenarioFailure=true;
          report.checks.push({
            id:"scenario."+platform.name+"."+scenario.id,
            status:"failed",required:true,evidence:"pending",
            details:(result.errors||[]).join("; ")||"Scenario halted because adapter work did not stop."
          });
          break;
        }
        if(result.status!=="passed"&&scenario.required!==false) scenarioFailure=true;
        let resourceMetrics;
        try {
          resourceMetrics=await readBridgeMetrics(server,manifest.plugin.name);
          const taskDelta=resourceMetrics.pluginPendingTasks-baselineMetrics.pluginPendingTasks;
          const heapDeltaMb=(resourceMetrics.heapUsedBytes-baselineMetrics.heapUsedBytes)/1048576;
          const taskBudget=Number(manifest.performance.budgets.maxTaskLeakCount);
          const heapBudget=Number(manifest.performance.budgets.maxHeapDeltaMb);
          if(taskDelta>taskBudget) {
            result.status="failed";
            result.errors.push("Plugin task count grew by "+taskDelta+" above maxTaskLeakCount "+taskBudget+".");
          }
          if(heapDeltaMb>heapBudget) {
            result.status="failed";
            result.errors.push("Heap usage grew by "+heapDeltaMb.toFixed(2)+" MiB above maxHeapDeltaMb "+heapBudget+".");
          }
          const additionalBudgets=evaluateAdditionalResourceBudgets(baselineMetrics,resourceMetrics,manifest.performance.budgets);
          if(!additionalBudgets.passed) {
            result.status="failed";
            result.errors.push(...additionalBudgets.errors);
          }
          const performanceResult=evaluatePerformanceDelta(platform.name,baselineMetrics,resourceMetrics,manifest.performance.budgets);
          if(!performanceResult.passed) {
            result.status="failed";
            result.errors.push(performanceResult.error);
          }
          const tickMetricName=performanceResult.metricName;
          const tickP95DeltaMs=performanceResult.deltaMs;
          const tickBudget=performanceResult.budget;
          metrics.push({platform:platform.name,scenario:scenario.id,stage:"after-scenario",
            durationMs:Date.now()-scenarioStarted,taskDelta,heapDeltaMb,tickMetricName,tickP95DeltaMs,tickBudget,
            ...resourceMetrics,status:result.status});
        } catch(error) {
          result.status="failed";
          result.errors.push("Runtime resource metrics failed: "+String(error?.message||error));
          metrics.push({platform:platform.name,scenario:scenario.id,stage:"metrics-error",
            error:String(error?.message||error),status:"failed"});
        }
        if(result.status!=="passed"&&scenario.required!==false) scenarioFailure=true;


        report.checks.push({
          id:"scenario."+platform.name+"."+scenario.id,
          status:result.status==="passed"?"passed":"failed",
          required:scenario.required!==false,
          evidence:"pending",
          details:(result.errors||[]).join("; ")
        });
      }
    for(const profile of manifest.performance.loadProfiles||[]) {
      if(platformHalted) {
        report.checks.push({
          id:"load-profile."+platform.name+"."+profile.id,
          status:"blocked",required:true,evidence:"pending",
          details:"Blocked because a prior adapter operation did not stop after cancellation."
        });
        continue;
      }
      const loadStarted=Date.now();
      let loadResult;
      let loadStatus="passed";
      let loadDetails="";
      try {
        const loadController=new AbortController();
        const timeoutController=new AbortController();
        const loadTimeout=delay(manifest.execution.timeouts.scenarioSeconds*1000,undefined,{signal:timeoutController.signal}).then(()=>{
          const error=new Error("Load profile "+profile.id+" exceeded scenario timeout.");
          loadController.abort(error);
          throw error;
        });
        try {
          loadResult=await Promise.race([
            runSyntheticLoadProfile(profile,actors,{signal:loadController.signal}),
            loadTimeout
          ]);
        } finally {
          timeoutController.abort();
          loadController.abort();
        }
        const afterLoad=await readBridgeMetrics(server,manifest.plugin.name);
        const additionalBudgets=evaluateAdditionalResourceBudgets(baselineMetrics,afterLoad,manifest.performance.budgets);
        if(!additionalBudgets.passed) throw new Error(additionalBudgets.errors.join("; "));
        const performanceResult=evaluatePerformanceDelta(platform.name,baselineMetrics,afterLoad,manifest.performance.budgets);
        const taskDelta=afterLoad.pluginPendingTasks-baselineMetrics.pluginPendingTasks;
        const heapDeltaMb=(afterLoad.heapUsedBytes-baselineMetrics.heapUsedBytes)/1048576;
        if(!loadResult.passed) throw new Error("Load profile had "+loadResult.errors+" failed dispatches or no executed requests.");
        if(!performanceResult.passed) throw new Error(performanceResult.error);
        if(taskDelta>Number(manifest.performance.budgets.maxTaskLeakCount))
          throw new Error("Load profile task growth "+taskDelta+" exceeds maxTaskLeakCount.");
        if(heapDeltaMb>Number(manifest.performance.budgets.maxHeapDeltaMb))
          throw new Error("Load profile heap growth "+heapDeltaMb.toFixed(2)+" MiB exceeds maxHeapDeltaMb.");
        metrics.push({platform:platform.name,stage:"load-profile",...loadResult,taskDelta,heapDeltaMb,
          tickMetric:performanceResult.metricName,tickP95DeltaMs:performanceResult.deltaMs,
          metricSnapshot:afterLoad,status:"passed"});
      } catch(error) {
        loadStatus="failed";
        loadDetails=String(error?.stack||error);
        scenarioFailure=true;
        metrics.push({platform:platform.name,stage:"load-profile",profile:profile.id,
          durationMs:Date.now()-loadStarted,error:String(error?.message||error),status:"failed"});
      }
      report.checks.push({
        id:"load-profile."+platform.name+"."+profile.id,
        status:loadStatus,required:true,evidence:"pending",
        details:loadDetails||JSON.stringify(loadResult)
      });
    }

    } catch(error) {
      scenarioFailure=true;
      const startupCheck=report.checks.find(check=>check.id==="runtime."+platform.name+".startup");
      if(startupCheck) {
        startupCheck.status="failed";
        startupCheck.details=String(error?.stack||error);
      } else {
        report.checks.push({
          id:"runtime."+platform.name+".startup",
          status:"failed",required:true,evidence:"pending",
          details:String(error?.stack||error)
        });
      }
    } finally {
      for(const client of actors.values()) {
        try { await client.disconnect("QA platform teardown"); } catch {}
      }
      let shutdownResult=null;
      let shutdownError=null;
      try {
        shutdownResult=await server.stop(manifest.execution.timeouts.shutdownSeconds*1000);
        if(!shutdownResult?.graceful) {
          scenarioFailure=true;
          report.checks.push({
            id:"runtime."+platform.name+".shutdown",
            status:"failed",required:true,evidence:"pending",
            details:"Server did not exit gracefully: "+JSON.stringify(shutdownResult)
          });
        } else {
          report.checks.push({
            id:"runtime."+platform.name+".shutdown",
            status:"passed",required:true,evidence:"pending",
            details:"Server exited cleanly."
          });
        }
      } catch(error) {
        shutdownError=String(error?.stack||error);
        scenarioFailure=true;
        report.checks.push({
          id:"runtime."+platform.name+".shutdown",
          status:"failed",required:true,evidence:"pending",
          details:shutdownError
        });
      }

      if(shutdownResult?.logTruncated||shutdownResult?.logWriteError) {
        scenarioFailure=true;
        report.checks.push({
          id:"runtime."+platform.name+".logs",
          status:"failed",required:true,evidence:"pending",
          details:shutdownResult.logTruncated
            ?"Server log exceeded the bounded capture limit; the evidence is incomplete."
            :"Server log could not be written completely: "+shutdownResult.logWriteError
        });
      }

      const suffix=platform.name.toLowerCase();
      const logOutput=path.join(outputDir,suffix+"-server.log");
      const rawServerLog=server.logFile&&fs.existsSync(server.logFile)
        ?fs.readFileSync(server.logFile,"utf8")
        :(server.logText||"No server log was created.\n");
      fs.writeFileSync(logOutput,redactText(rawServerLog,manifest));

      if(server.directory) {
        const jfr=path.join(server.directory,"server.jfr");
        if(fs.existsSync(jfr)) {
          const jfrOutput=path.join(outputDir,suffix+"-server.jfr");
          fs.copyFileSync(jfr,jfrOutput);
          recordFileEvidence(report,"jfr-"+suffix,"jfr",jfrOutput);
        }
      }

      const clientOutput=path.join(outputDir,suffix+"-client-events.json");
      const clientEvents=sanitizeClientEvents(actors);
      fs.writeFileSync(clientOutput,JSON.stringify(clientEvents,null,2)+"\n");
      recordFileEvidence(report,"client-logs-"+suffix,"clientLogs",clientOutput);

      try { await server.cleanup(); } catch(error) {
        scenarioFailure=true;
        report.checks.push({
          id:"runtime."+platform.name+".cleanup",
          status:"failed",required:true,evidence:"pending",
          details:"Sandbox cleanup failed: "+String(error?.stack||error)
        });
      }

      const evidence=recordFileEvidence(report,"log-"+suffix,"serverLogs",logOutput);
      for(const check of report.checks.filter(c=>
        c.id==="runtime."+platform.name+".startup"||
        c.id==="runtime."+platform.name+".client-event-integrity"||
        c.id.startsWith("scenario."+platform.name+".")||
        c.id.startsWith("load-profile."+platform.name+".")||
        c.id==="runtime."+platform.name+".cleanup"||
        c.id==="runtime."+platform.name+".shutdown"||
        c.id==="runtime."+platform.name+".logs"
      )) check.evidence=evidence.id;

      metrics.push({
        platform:platform.name,
        startupCompleted:runtimeStarted,
        totalRuntimeMs:Date.now()-platformStart,
        java:javaInfo||null,
        pluginSha256:pluginHash
      });
    }
  }

  const metricsFile=path.join(outputDir,"metrics.json");
  fs.writeFileSync(metricsFile,JSON.stringify(metrics,null,2)+"\n");
  recordFileEvidence(report,"metrics-json","metrics",metricsFile);
  recordFileEvidence(report,"plugin-jar","artifact",pluginJar);
  recordFileEvidence(report,"qa-bridge-jar","artifact",bridgeJar);
  for(const provider of activeSupportPlugins)
    recordFileEvidence(report,"support-"+provider.name.toLowerCase().replace(/[^a-z0-9-]/g,"-"),"artifact",provider.path);

  for(const check of report.checks) check.details=redactText(check.details,manifest);
  const junitFile=path.join(outputDir,"junit.xml");
  writeJunit(report,junitFile);
  recordFileEvidence(report,"junit-xml","junit",junitFile);

  finalizeReport(report,requiredEvidence);
  const reportFile=path.join(outputDir,"production-assurance-report.json");
  const normalizedReport=toAssuranceReport(report,{
    platform:matrix.map(p=>p.name).join(" + "),
    serverVersion:matrix
      .map(p=>p.name+" "+p.minecraftVersion+" / "+p.serverVersion).join("; "),
    javaVersion:matrix
      .map(p=>p.name+" Java "+p.javaVersion).join("; ")
  });
  fs.writeFileSync(reportFile,JSON.stringify(normalizedReport,null,2)+"\n");
  if(normalizedReport.run.status!=="passed"||scenarioFailure)
    throw Object.assign(new Error("Minecraft matrix did not pass; see "+reportFile),{report:normalizedReport});
  return normalizedReport;
}

if(process.argv[1]&&path.resolve(process.argv[1])===path.resolve(new URL(import.meta.url).pathname)) {
  try {
    const [manifestFile,pluginJar,outputDir]=process.argv.slice(2);
    if(!manifestFile) throw new Error("Usage: node runner/adapters/minecraft/runtime.mjs <manifest.json> [plugin.jar] [output-dir]");
    const manifest=JSON.parse(fs.readFileSync(path.resolve(manifestFile),"utf8"));
    const report=await runMinecraftMatrix(manifest,{pluginJar,outputDir,commit:process.env.PLUGIN_COMMIT||process.env.GITHUB_SHA});
    console.log("Production assurance matrix result: "+report.status+" ("+report.summary.passed+" checks)");
  } catch(error) {
    console.error(error?.stack||String(error));
    process.exitCode=1;
  }
}