import test from "node:test";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import assert from "node:assert/strict";
import { validateRuntimeManifest, assessPokaYokeCoverage, parseJavaMajor, redactText, parseBridgeMetrics, parseBridgeInfo, evaluatePerformanceDelta, evaluateAdditionalResourceBudgets, runSyntheticLoadProfile, resolveSupportPlugins, MAX_RUNTIME_ACTORS, clientEventBufferLimit } from "../adapters/minecraft/runtime.mjs";

const platforms=["Paper","Spigot"].map(name=>({
  name,required:true,minecraftVersion:"1.21.11",serverVersion:name+"-build-pinned",
  javaVersion:21,javaExecutable:"java",serverJarPath:name+".jar",serverJarSha256:"b".repeat(64)
}));
const baseActors=["console","admin","issuer","target","bystander","player"].map((role,i)=>({
  id:"actor"+i,role,permissions:[],deniedPermissions:[]
}));
const baseExecution={
  actors:baseActors,
  permissionBridgeJarPath:"bridge.jar",
  permissionBridgeSha256:"c".repeat(64),
  permissionBridgeApiVersion:"1.21.11-R0.1-SNAPSHOT",
  clientVersion:"1.21.11",
  timeouts:{startupSeconds:120,stepSeconds:30,scenarioSeconds:180,shutdownSeconds:20}
};
const scenarios=[{id:"smoke",required:true,stateChanges:false,steps:[{id:"wait",actor:"actor1",action:"wait",durationMs:1}],
  assertions:["actor-connected:actor1"]}];
const artifact={sha256:"a".repeat(64)};
const performance={budgets:{maxMsptDeltaP95:2,maxTickIntervalDeltaP95Ms:5,maxHeapDeltaMb:128,maxTaskLeakCount:0,
  maxGcCollectionsDelta:100,maxProcessCpuLoadP95:0.98}};

test("runtime manifest accepts a single declared Paper target without inventing Spigot coverage",()=>{
  const result=validateRuntimeManifest({artifact,plugin:{name:"Test"},platforms:platforms.slice(0,1),execution:baseExecution,scenarios,performance});
  assert.deepEqual(result,[]);
});
test("runtime manifest accepts Purpur as a declared Bukkit runtime target",()=>{
  const purpur={...platforms[0],name:"Purpur",serverVersion:"Purpur-build-pinned"};
  const result=validateRuntimeManifest({artifact,plugin:{name:"Test"},platforms:[purpur],execution:baseExecution,scenarios,performance});
  assert.deepEqual(result,[]);
});
test("runtime manifest rejects unsupported required proxy targets",()=>{
  const velocity={...platforms[0],name:"Velocity"};
  const result=validateRuntimeManifest({artifact,plugin:{name:"Test"},platforms:[velocity],execution:baseExecution,scenarios,performance});
  assert.ok(result.some(e=>e.includes("not supported by the Minecraft runtime adapter: Velocity")));
});
test("runtime manifest requires console/admin/issuer/target/bystander/player roles",()=>{
  const result=validateRuntimeManifest({artifact,platforms,execution:{...baseExecution,actors:baseActors.filter(a=>a.role!=="target")},scenarios,performance});
  assert.ok(result.some(e=>e.includes("target")));
});
test("runtime manifest accepts pinned Paper and Spigot plus privacy actors",()=>{
  const result=validateRuntimeManifest({artifact,plugin:{name:"Test"},platforms,execution:baseExecution,scenarios,performance});
  assert.deepEqual(result,[]);
});
test("runtime manifest rejects duplicate normalized usernames",()=>{
  const actors=[...baseActors,{id:"actor-0",role:"player",permissions:[]}];
  const result=validateRuntimeManifest({artifact,platforms,execution:{...baseExecution,actors},scenarios,performance});
  assert.ok(result.some(e=>e.includes("collide")));
});
test("runtime manifest requires bridge SHA and executable assertions",()=>{
  const result=validateRuntimeManifest({artifact,platforms,execution:{...baseExecution,permissionBridgeSha256:"bad"},scenarios:[{...scenarios[0],assertions:[]}],performance});
  assert.ok(result.some(e=>e.includes("permissionBridgeSha256")));
  assert.ok(result.some(e=>e.includes("no assertions")));
});
test("Java version parser handles legacy and modern version formats",()=>{
  assert.deepEqual(parseJavaMajor('openjdk version "21.0.2" 2024-01-16'),{major:21,version:"21.0.2"});
  assert.deepEqual(parseJavaMajor('openjdk version "25-ea" 2025-03-18'),{major:25,version:"25-ea"});
  assert.deepEqual(parseJavaMajor('java version "1.8.0_402"'),{major:8,version:"1.8.0_402"});
});
test("Java version parser rejects unknown output",()=>{
  assert.throws(()=>parseJavaMajor("Java runtime unavailable"),/Could not determine/);
});
test("artifact redaction matches message selectors case-insensitively and escapes regex syntax",()=>{
  const manifest={messagePolicies:[{id:"private-pm",contentPattern:"Secret.*Token"}]};
  const output=redactText("secret.*token leaked; Password=hunter2; Bearer abc.def",manifest);
  assert.match(output,/\[REDACTED:private-pm\]/);
  assert.doesNotMatch(output,/secret\.\*token/i);
  assert.match(output,/Password=\[REDACTED\]/);
  assert.match(output,/Bearer \[REDACTED\]/);
});

test("artifact redaction cannot reinsert matched secrets through replacement tokens in policy IDs",()=>{
  const manifest={messagePolicies:[{id:"$&",contentPattern:"super-secret-value"}]};
  const output=redactText("super-secret-value",manifest);
  assert.equal(output,"[REDACTED:$&]");
  assert.doesNotMatch(output,/super-secret-value/);
});

test("Bukkit bridge metrics parser reads typed resource counters",()=>{
  const response="MSQA|METRICS|SourceWarp|heapUsedBytes|10485760|heapCommittedBytes|20971520|heapMaxBytes|104857600|nonHeapUsedBytes|2097152|gcCollectionCount|3|gcCollectionTimeMs|45|processCpuLoadP95|0.42|threadCount|42|pluginPendingTasks|3|totalPendingTasks|8|entityCount|12|loadedChunks|6|onlinePlayers|4";
  const metrics=parseBridgeMetrics(response,"sourcewarp");
  assert.equal(metrics.heapUsedBytes,10485760);
  assert.equal(metrics.pluginPendingTasks,3);
  assert.equal(metrics.onlinePlayers,4);
});
test("Bukkit bridge metrics parser rejects missing or non-numeric fields",()=>{
  assert.throws(()=>parseBridgeMetrics("no metrics","SourceWarp"),/unavailable/);
  assert.throws(()=>parseBridgeMetrics("MSQA|METRICS|SourceWarp|heapUsedBytes|NaN","SourceWarp"),/Invalid numeric metric/);
});

test("Bukkit bridge metadata parser enforces the pinned Paper API version",()=>{
  const info=parseBridgeInfo("MSQA|INFO|MineSourceQABridge|1.0.0|1.21.11-R0.1-SNAPSHOT","1.21.11-R0.1-SNAPSHOT");
  assert.equal(info.name,"MineSourceQABridge");
  assert.equal(info.version,"1.0.0");
  assert.throws(()=>parseBridgeInfo("MSQA|INFO|MineSourceQABridge|1.0.0|1.20.4-R0.1-SNAPSHOT","1.21.11-R0.1-SNAPSHOT"),/compiled against Paper API/);
});

test("Paper performance gate compares actual MSPT p95",()=>{
  const result=evaluatePerformanceDelta("Paper",{msptP95:18},{msptP95:20},{maxMsptDeltaP95:2,maxTickIntervalDeltaP95Ms:5});
  assert.equal(result.passed,true);
  assert.equal(result.metricName,"msptP95");
  assert.equal(result.deltaMs,2);
});
test("Purpur performance gate uses Paper MSPT semantics",()=>{
  const result=evaluatePerformanceDelta("Purpur",{msptP95:18},{msptP95:20},{maxMsptDeltaP95:2,maxTickIntervalDeltaP95Ms:100});
  assert.equal(result.passed,true);
  assert.equal(result.metricName,"msptP95");
});
test("Spigot performance gate uses its own tick interval budget, not MSPT",()=>{
  const result=evaluatePerformanceDelta("Spigot",{tickIntervalP95Ms:50},{tickIntervalP95Ms:56},{maxMsptDeltaP95:100,maxTickIntervalDeltaP95Ms:5});
  assert.equal(result.passed,false);
  assert.equal(result.metricName,"tickIntervalP95Ms");
  assert.match(result.error,/tickIntervalP95Ms/);
});
test("missing performance data blocks the platform gate",()=>{
  const result=evaluatePerformanceDelta("Spigot",{}, {},{maxTickIntervalDeltaP95Ms:5});
  assert.equal(result.passed,false);
  assert.match(result.error,/unavailable/);
});

test("synthetic load profile dispatches the declared command across the selected players",async()=>{
  const calls=[];
  const actors=new Map([
    ["one",{connected:true,command:async(command)=>{calls.push(["one",command]);}}],
    ["two",{connected:true,command:async(command)=>{calls.push(["two",command]);}}]
  ]);
  const result=await runSyntheticLoadProfile({
    id:"load-smoke",players:2,actorIds:["one","two"],command:"/help",
    durationSeconds:1,actionsPerSecond:2,minimumRateRatio:0.5
  },actors);
  assert.equal(result.passed,true);
  assert.equal(result.errors,0);
  assert.ok(result.dispatched>=1);
  assert.equal(result.command,undefined);
  assert.match(result.commandSha256,/^[a-f0-9]{64}$/);
  assert.deepEqual(new Set(calls.map(x=>x[1])),new Set(["/help"]));
  assert.ok(calls.some(x=>x[0]==="one"));
  assert.ok(calls.some(x=>x[0]==="two"));
});
test("synthetic load profile rejects unknown actors and unbounded dispatch budgets",async()=>{
  await assert.rejects(()=>runSyntheticLoadProfile({
    id:"missing-actor",players:1,actorIds:["ghost"],command:"/help",
    durationSeconds:1,actionsPerSecond:1
  },new Map()),/unavailable synthetic actor/);
  await assert.rejects(()=>runSyntheticLoadProfile({
    id:"unbounded",players:1,actorIds:["one"],command:"/help",
    durationSeconds:3600,actionsPerSecond:1000
  },new Map([["one",{connected:true,command:async()=>{}}]])),/100000 dispatch safety budget/);
});

test("optional missing providers are explicitly skipped while required providers block",()=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"msqa-providers-"));
  try {
    const optional=resolveSupportPlugins([{name:"OptionalClaims",jarPath:path.join(dir,"claims.jar"),required:false,sha256:"0".repeat(64)}]);
    assert.equal(optional.all[0].available,false);
    assert.deepEqual(optional.active,[]);
    assert.throws(()=>resolveSupportPlugins([{name:"RequiredVault",jarPath:path.join(dir,"vault.jar"),required:true,sha256:"0".repeat(64)}]),/Required support plugin JAR missing/);
  } finally { fs.rmSync(dir,{recursive:true,force:true}); }
});
test("support providers are only installed after exact SHA-256 verification",()=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"msqa-providers-hash-"));
  try {
    const jar=path.join(dir,"provider.jar");
    fs.writeFileSync(jar,"synthetic provider artifact");
    assert.throws(()=>resolveSupportPlugins([{name:"Vault",jarPath:jar,required:true,sha256:"0".repeat(64)}]),/SHA-256 mismatch/);
  } finally { fs.rmSync(dir,{recursive:true,force:true}); }
});

test("runtime manifest reports unusable synthetic actor IDs without throwing",()=>{
  const actors=[...baseActors,{id:"___---",role:"player",permissions:[]}];
  const result=validateRuntimeManifest({artifact,plugin:{name:"Test"},platforms,execution:{...baseExecution,actors},scenarios,performance});
  assert.ok(result.some(error=>error.includes("Invalid synthetic actor ID")));
});

test("load profile minimumRateRatio rejects impossible throughput requirements",async()=>{
  const actor={connected:true,command:async()=>{}};
  await assert.rejects(()=>runSyntheticLoadProfile({
    id:"too-fast",players:1,actorIds:["one"],command:"/help",
    durationSeconds:3600,actionsPerSecond:1000,minimumRateRatio:1
  },new Map([["one",actor]])),/100000 dispatch safety budget/);
});

test("synthetic load profile stops immediately after its abort signal fires",async()=>{
  const controller=new AbortController();
  let sent=0;
  const client={
    connected:true,
    command:async(_command,_wait,signal)=>{
      sent++;
      if(sent===2) controller.abort(new Error("load deadline"));
      if(signal?.aborted) throw signal.reason;
    }
  };
  await assert.rejects(()=>runSyntheticLoadProfile({
    id:"abort-load",players:1,actorIds:["one"],command:"/help",
    durationSeconds:10,actionsPerSecond:10,minimumRateRatio:0.5
  },new Map([["one",client]]),{signal:controller.signal}),/load deadline/);
  assert.equal(sent,2);
});
test("runtime rejects a load profile longer than the scenario timeout",()=>{
  const slow={...baseExecution,timeouts:{...baseExecution.timeouts,scenarioSeconds:10}};
  const result=validateRuntimeManifest({artifact,plugin:{name:"Test"},platforms,execution:slow,scenarios,performance:{
    ...performance,loadProfiles:[{id:"too-long",players:1,actorIds:["actor1"],command:"/help",durationSeconds:20,actionsPerSecond:1}]
  }});
  assert.ok(result.some(error=>error.includes("cannot exceed execution.timeouts.scenarioSeconds")));
});

test("required runtime scenarios must cover every platform declared required by the plugin",()=>{
  const result=validateRuntimeManifest({
    plugin:{name:"Test"},platforms,execution:baseExecution,
    scenarios:[{...scenarios[0],platforms:["Paper"]}],performance
  });
  assert.ok(result.some(error=>error.includes("omits required runtime platform Spigot")));
});
test("required scenarios can target only the platforms the plugin actually supports",()=>{
  const result=validateRuntimeManifest({
    artifact,plugin:{name:"Test"},platforms:platforms.slice(0,1),execution:baseExecution,
    scenarios:[{...scenarios[0],platforms:["Paper"]}],performance
  });
  assert.deepEqual(result,[]);
});


test("Poka-Yoke coverage requires executable evidence for every declared risk dimension",()=>{
  const manifest={
    pokaYoke:{requiredDimensions:["invalid-input","persistence-failure"],negativeCasePolicy:"fail-closed"},
    scenarios:[{id:"input-fuzz",required:true,covers:["invalid-input"]}]
  };
  const coverage=assessPokaYokeCoverage(manifest);
  assert.equal(coverage.passed,false);
  assert.deepEqual(coverage.missing,["persistence-failure"]);
  assert.ok(coverage.errors.some(error=>error.includes("persistence-failure")));
});

test("Poka-Yoke coverage accepts a documented non-applicability exception",()=>{
  const manifest={
    pokaYoke:{
      requiredDimensions:["invalid-input","persistence-failure"],
      negativeCasePolicy:"fail-closed",
      notApplicableDimensions:[{
        dimension:"persistence-failure",
        justification:"This plugin has no persistent state or database layer."
      }]
    },
    scenarios:[{id:"input-fuzz",required:true,covers:["invalid-input"]}]
  };
  const coverage=assessPokaYokeCoverage(manifest);
  assert.equal(coverage.passed,true);
  assert.deepEqual(coverage.covered,["invalid-input"]);
  assert.deepEqual(coverage.exempted,["persistence-failure"]);
});

test("Poka-Yoke coverage rejects weak exemptions and optional-only tests",()=>{
  const manifest={
    pokaYoke:{
      requiredDimensions:["replay"],
      negativeCasePolicy:"fail-closed",
      notApplicableDimensions:[{dimension:"replay",justification:"not needed"}]
    },
    scenarios:[{id:"optional-replay",required:false,covers:["replay"]}]
  };
  const coverage=assessPokaYokeCoverage(manifest);
  assert.equal(coverage.passed,false);
  assert.ok(coverage.errors.some(error=>error.includes("at least 20 characters")));
  assert.deepEqual(coverage.missing,[]);
});

test("runtime manifest blocks untested Poka-Yoke dimensions",()=>{
  const manifest={
    plugin:{name:"Test"},platforms,execution:baseExecution,scenarios,
    performance,
    pokaYoke:{requiredDimensions:["invalid-input","persistence-failure"],negativeCasePolicy:"fail-closed"}
  };
  const result=validateRuntimeManifest(manifest);
  assert.ok(result.some(error=>error.includes("Poka-Yoke dimension has no required executable scenario")));
});


test("additional resource budgets block excessive GC churn and CPU p95",()=>{
  const baseline={gcCollectionCount:10,processCpuLoadP95:0.20};
  const current={gcCollectionCount:15,processCpuLoadP95:0.99};
  const result=evaluateAdditionalResourceBudgets(baseline,current,{
    maxGcCollectionsDelta:3,maxProcessCpuLoadP95:0.95
  });
  assert.equal(result.passed,false);
  assert.equal(result.gcDelta,5);
  assert.equal(result.errors.length,2);
});

test("additional resource budgets pass within declared limits",()=>{
  const result=evaluateAdditionalResourceBudgets(
    {gcCollectionCount:10,processCpuLoadP95:0.20},
    {gcCollectionCount:12,processCpuLoadP95:0.70},
    {maxGcCollectionsDelta:3,maxProcessCpuLoadP95:0.95}
  );
  assert.equal(result.passed,true);
});


test("runtime manifest requires persistence lock scenarios to release their lock",()=>{
  const scenario={
    id:"database-lock",required:true,stateChanges:true,
    steps:[{id:"lock",actor:"console",action:"persistence-lock",lockId:"test-lock",databasePath:"plugins/TestPlugin/data.db"}],
    assertions:["console-log-contains:lock test"],
    cleanup:[]
  };
  const result=validateRuntimeManifest({artifact,plugin:{name:"Test"},platforms,execution:baseExecution,
    scenarios:[scenario],performance});
  assert.ok(result.some(error=>error.includes("matching persistence-unlock cleanup")));
});

test("runtime manifest rejects SQLite fault paths with traversal segments",()=>{
  const scenario={
    id:"database-lock",required:true,stateChanges:true,
    steps:[{id:"lock",actor:"console",action:"persistence-lock",lockId:"test-lock",databasePath:"plugins/../outside.db"}],
    assertions:["scenario-precondition:console"],
    cleanup:["persistence-unlock:test-lock"]
  };
  const result=validateRuntimeManifest({artifact,plugin:{name:"Test"},platforms,execution:baseExecution,
    scenarios:[scenario],performance});
  assert.ok(result.some(error=>error.includes("existing database path inside plugins")));
});


test("runtime manifest accepts bounded loopback protocol fuzz scenarios",()=>{
  const scenario={
    id:"protocol-negative",required:true,stateChanges:false,
    steps:[{id:"malformed-handshake-corpus",actor:"console",action:"protocol-fuzz",maxCases:6,timeoutMs:1000,intervalMs:100}],
    assertions:["scenario-precondition:console"]
  };
  const result=validateRuntimeManifest({artifact,plugin:{name:"Test"},platforms,execution:baseExecution,
    scenarios:[scenario],performance});
  assert.deepEqual(result,[]);
});

test("runtime manifest rejects protocol fuzzing from a player actor",()=>{
  const scenario={
    id:"protocol-negative",required:true,stateChanges:false,
    steps:[{id:"malformed-handshake-corpus",actor:"actor1",action:"protocol-fuzz"}],
    assertions:["scenario-precondition:actor1"]
  };
  const result=validateRuntimeManifest({artifact,plugin:{name:"Test"},platforms,execution:baseExecution,
    scenarios:[scenario],performance});
  assert.ok(result.some(error=>error.includes("protocol-fuzz must use the console actor")));
});


test("runtime manifest rejects an unpinned plugin artifact",()=>{
  const result=validateRuntimeManifest({artifact:{sha256:"bad"},plugin:{name:"Test"},platforms,execution:baseExecution,scenarios,performance});
  assert.ok(result.some(error=>error.includes("artifact.sha256")));
});

test("runtime actor count is bounded before provisioning synthetic players",()=>{
  const actors=Array.from({length:MAX_RUNTIME_ACTORS+1},(_,i)=>({
    id:"bounded-actor-"+i,role:i===0?"console":"player",permissions:[]
  }));
  const result=validateRuntimeManifest({
    artifact,plugin:{name:"Test"},platforms,
    execution:{...baseExecution,actors},scenarios,performance
  });
  assert.ok(result.some(error=>error.includes("at most "+MAX_RUNTIME_ACTORS+" total actors")));
});

test("synthetic client event retention has a global budget across actors",()=>{
  assert.equal(clientEventBufferLimit(1),20000);
  assert.equal(clientEventBufferLimit(2),10000);
  assert.equal(clientEventBufferLimit(64),312);
  assert.throws(()=>clientEventBufferLimit(0),/between 1 and/);
  assert.throws(()=>clientEventBufferLimit(65),/between 1 and/);
});
