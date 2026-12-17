import { inspectDomainCoverage } from "./domain-profiles.mjs";
import { syntheticUsername } from "./actors.mjs";
export function inspectManifest(manifest) {
  const errors=[];
  const need=(condition,message)=>{if(!condition) errors.push(message);};
  // Bound attacker-controlled arrays before deeper validation loops.
  const inspectArrays=(value,path="")=>{
    if(!value||typeof value!=="object") return;
    if(Array.isArray(value)) {
      const parts=path.split(".");
      let cap=500;
      if(path==="execution.actors") cap=65;
      else if(path==="execution.supportPlugins") cap=64;
      else if(parts[0]==="execution"&&parts[1]==="actors"&&parts.length===4&&["permissions","deniedPermissions"].includes(parts[3])) cap=256;
      else if(path==="performance.loadProfiles") cap=64;
      else if(parts[0]==="performance"&&parts[1]==="loadProfiles"&&parts.length===4&&parts[3]==="actorIds") cap=64;
      else if(path==="scenarios") cap=500;
      else if(parts[0]==="scenarios"&&parts.length===3&&["steps","assertions","cleanup","preconditions"].includes(parts[2])) cap=200;
      else if(path==="messagePolicies") cap=500;
      else if(parts[0]==="messagePolicies"&&parts.length===3&&["tests","allowedRecipients","requiredRecipients","forbiddenRecipients"].includes(parts[2])) cap=200;
      else if(parts[0]==="messagePolicies"&&parts.length===3&&parts[2]==="channels") cap=16;
      else if(parts[0]==="inventory"&&parts.length===2) cap=500;
      need(value.length<=cap,"Resource limit exceeded: "+path+" has "+value.length+" entries; maximum is "+cap);
      for(let i=0;i<value.length;i++) inspectArrays(value[i],path+"."+i);
      return;
    }
    for(const [key,child] of Object.entries(value)) inspectArrays(child,path?path+"."+key:key);
  };
  inspectArrays(manifest);
  need(manifest.runnerContract===3,"runnerContract must be 3");
  need(manifest.schemaVersion===1,"schemaVersion must be 1");
  need(Boolean(manifest.plugin?.id&&manifest.plugin?.repository&&manifest.plugin?.domain),"plugin identity, repository and domain are required");
  if(manifest.plugin?.domain) {
    try {
      const domainResult=inspectDomainCoverage(manifest);
      errors.push(...domainResult.errors);
    } catch(error) {
      errors.push("Plugin domain profile could not be loaded: "+String(error?.message||error));
    }
  }
  need(/^[a-f0-9]{64}$/i.test(String(manifest.artifact?.sha256||"")),"artifact.sha256 must pin the exact plugin JAR bytes");
  const platforms=manifest.platforms||[];
  const supportedRuntimePlatforms=new Set(["Paper","Spigot","Purpur"]);
  const requiredPlatformEntries=platforms.filter(p=>p.required===true);
  need(requiredPlatformEntries.length>0,"At least one required Bukkit runtime platform must be declared");
  const platformNames=new Set();
  for(const p of platforms) {
    need(!platformNames.has(p.name),"Duplicate platform entry: "+p.name);
    platformNames.add(p.name);
    if(p.required===true) {
      need(supportedRuntimePlatforms.has(p.name),"Required platform is not supported by the Minecraft runtime adapter: "+p.name);
      need(Boolean(p.minecraftVersion&&p.serverVersion),"Platform "+p.name+" must pin Minecraft and server versions");
      need(Boolean(p.serverJarPath),"Platform "+p.name+" must declare serverJarPath");
      need(/^[a-f0-9]{64}$/i.test(String(p.serverJarSha256||"")),"Platform "+p.name+" must pin serverJarSha256");
    }
  }
  const inventory=manifest.inventory||{};
  const kinds=["commands","permissions","features","gui","integrations","events","publicApis","configuration","messageSources"];
  for(const kind of kinds) {
    need(Array.isArray(inventory[kind]),"inventory."+kind+" must be an array");
    for(const item of inventory[kind]||[]) {
      need(Boolean(item.id&&item.description&&item.risk),kind+" entry requires id, description and risk");
      need(Array.isArray(item.tests)&&item.tests.length>0,kind+"/"+item.id+" has no linked tests");
    }
  }

  const scenarioIds=new Set();
  const scenarios=manifest.scenarios||[];
  for(const scenario of scenarios) {
    need(Boolean(scenario.id),"scenario id is required");
    need(!scenarioIds.has(scenario.id),"duplicate scenario: "+scenario.id);
    scenarioIds.add(scenario.id);
    need(Array.isArray(scenario.steps)&&scenario.steps.length>0,scenario.id+" has no steps");
    need(Array.isArray(scenario.assertions)&&scenario.assertions.length>0,scenario.id+" has no assertions");
    if(scenario.required!==false&&scenario.stateChanges===true)
      need(Array.isArray(scenario.cleanup)&&scenario.cleanup.length>0,scenario.id+" changes state but has no cleanup");
  }
  need(scenarioIds.size>0&&scenarios.some(s=>s.required!==false),"at least one required executable scenario is needed");

  const messageIds=new Set();
  const policies=manifest.messagePolicies||[];
  for(const policy of policies) {
    need(Boolean(policy.id&&policy.trigger&&policy.visibility),"message policy requires id, trigger and visibility");
    need(!messageIds.has(policy.id),"duplicate message policy: "+policy.id);
    messageIds.add(policy.id);
    need(typeof policy.contentPattern==="string"&&policy.contentPattern.length>0&&policy.contentPattern.length<=200,
      policy.id+" requires a literal content selector of 1-200 characters");
    need(Array.isArray(policy.channels)&&policy.channels.length>0,
      policy.id+" must declare every expected delivery channel.");
    const allow=new Set(policy.allowedRecipients||[]);
    for(const role of policy.forbiddenRecipients||[]) need(!allow.has(role),policy.id+" both allows and forbids "+role);
    for(const role of policy.requiredRecipients||[]) need(allow.has(role),policy.id+" requires but does not allow "+role);
    if(policy.visibility==="console-only") need(allow.has("console"),policy.id+" console-only must allow console");
    if(policy.visibility==="private-player") need((policy.forbiddenRecipients||[]).includes("target"),policy.id+" private-player must explicitly forbid target");
    if(policy.visibility==="private-target") need((policy.forbiddenRecipients||[]).includes("issuer"),policy.id+" private-target must explicitly forbid issuer");
    if(["private-player","private-target","actionbar-private","title-private","bossbar-private"].includes(policy.visibility))
      need((policy.forbiddenRecipients||[]).some(role=>["bystander","same-world","other-world","permission-holder","online-player"].includes(role)),
        policy.id+" private policy must explicitly forbid unrelated audiences");
    if(policy.visibility==="public-global") {
      need(allow.has("online-player")&&(policy.requiredRecipients||[]).includes("online-player"),
        policy.id+" public-global must require online-player delivery");
      need(Number(policy.minimumRecipients)>=3,policy.id+" public-global must assert delivery to at least three synthetic players");
    }
    if(policy.visibility==="public-world") {
      need(allow.has("same-world")&&(policy.forbiddenRecipients||[]).includes("other-world"),
        policy.id+" public-world must allow same-world and forbid other-world");
      need(Boolean(policy.scopeActor),policy.id+" public-world must define scopeActor");
      need(Number(policy.minimumSameWorldRecipients)>=1&&Number(policy.minimumOtherWorldRecipients)>=1,
        policy.id+" public-world must assert both same-world and other-world audiences");
    }
    if(policy.visibility==="public-permission") {
      need(allow.has("permission-holder")&&(policy.forbiddenRecipients||[]).includes("bystander"),
        policy.id+" public-permission must allow permission-holder and forbid bystanders");
      need(Boolean(policy.permission),policy.id+" public-permission must define a permission node");
      need(Number(policy.minimumPermissionHolders)>=1&&Number(policy.minimumBystanders)>=1,
        policy.id+" public-permission must assert permission-holder and bystander audiences");
    }
    if(policy.sensitive===true) need(policy.consoleMayReceiveRedactedAudit!==undefined,
      policy.id+" sensitive policy must explicitly decide redacted console audit");
    need(Array.isArray(policy.tests)&&policy.tests.length>0,policy.id+" must link at least one message-policy scenario");
    for(const scenarioId of policy.tests) {
      const target=scenarios.find(s=>s.id===scenarioId);
      need(Boolean(target),policy.id+" references unknown scenario "+scenarioId);
      need(target?.required!==false,policy.id+" message-routing scenario "+scenarioId+" must be required.");
      need(Boolean(target?.assertions?.includes("message-policy:"+policy.id)),
        policy.id+" requires scenario "+scenarioId+" to assert message-policy:"+policy.id);
    }
  }
  const sourceIds=new Set((inventory.messageSources||[]).map(x=>x.id));
  for(const id of sourceIds) need(policies.some(p=>p.trigger===id),"message source has no delivery policy: "+id);
  for(const policy of policies) need(sourceIds.has(policy.trigger),"message policy references unknown source: "+policy.trigger);
  for(const kind of kinds) for(const item of inventory[kind]||[])
    for(const id of item.tests||[]) {
      const target=scenarios.find(s=>s.id===id);
      need(Boolean(target),kind+"/"+item.id+" references unknown test scenario: "+id);
      need(target?.required!==false,kind+"/"+item.id+" must link required scenario "+id);
    }

  const controls=new Set(manifest.pokaYoke?.requiredDimensions||[]);
  const mandatory=["invalid-input","missing-input","boundaries","permission-denial","duplicate","replay","concurrency","stale-state","disconnect","persistence-failure","rollback","privacy-leak"];
  for(const c of mandatory) need(controls.has(c),"Poka-Yoke dimension missing: "+c);
  const covered=new Set(scenarios.filter(s=>s.required!==false).flatMap(s=>s.covers||[]));
  for(const c of controls) need(covered.has(c),"Poka-Yoke dimension has no linked scenario coverage: "+c);
  need(manifest.pokaYoke?.negativeCasePolicy==="fail-closed","Poka-Yoke policy must fail closed");

  need(Boolean(manifest.execution?.permissionBridgeJarPath),"A test-only Bukkit permission bridge JAR path is required.");
  need(/^[a-f0-9]{64}$/i.test(String(manifest.execution?.permissionBridgeSha256||"")),"The Bukkit permission bridge JAR must be SHA-256 pinned.");
  need(Boolean(manifest.execution?.permissionBridgeApiVersion),"The Bukkit permission bridge API version must be pinned.");
  const actors=manifest.execution?.actors||[];
  const actorRoles=new Set(actors.map(a=>a.role));
  for(const role of ["console","admin","issuer","target","bystander","player"])
    need(actorRoles.has(role),"Synthetic actor role missing: "+role);
  const actorIds=new Set();
  const actorNames=new Set();
  for(const a of actors) {
    need(Boolean(a.id)&&!actorIds.has(a.id),"Actor IDs must be present and unique: "+a.id);
    actorIds.add(a.id);
    try {
      const username=syntheticUsername(a.id);
      need(!actorNames.has(username),"Actor IDs collide after Minecraft username normalization: "+a.id);
      actorNames.add(username);
    } catch(error) {
      need(false,"Invalid synthetic actor ID "+a.id+": "+String(error?.message||error));
    }
  }
  need(manifest.security?.sandboxOnly===true,"adversarial tests must be sandbox-only");
  need(manifest.security?.secretScan===true,"secret scanning is mandatory");
  need((manifest.security?.staticAnalysis||[]).length>0,"at least one static analysis tool must be configured");
  need((manifest.security?.dependencyAudit||[]).length>0,"at least one dependency audit tool must be configured");
  need((manifest.security?.adversarialTests||[]).length>0,"adversarial test inventory must not be empty");
  need(manifest.performance?.baselineRequired===true,"performance baseline is mandatory");
  need((manifest.performance?.loadProfiles||[]).length>0,"at least one performance load profile is required");
  for(const key of ["json","junit","serverLogs","clientLogs","metrics","sha256","runnerVersion"])
    need(manifest.evidence?.[key]===true,"required evidence missing/disabled: "+key);
  return {valid:errors.length===0,errors};
}

export function makePlan(manifest) {
  const entries=Object.entries(manifest.inventory||{}).flatMap(([kind,items])=>(items||[]).map(item=>({
    id:item.id,kind,risk:item.risk,tests:item.tests
  })));
  return {
    format:"minesource-assurance-plan-v1",runnerContract:3,plugin:manifest.plugin,
    inventory:{surfaces:entries.length,entries},platforms:manifest.platforms,
    scenarioCount:(manifest.scenarios||[]).length,messagePolicyCount:(manifest.messagePolicies||[]).length,
    pokaYokeDimensions:manifest.pokaYoke?.requiredDimensions||[],
    coveredPokaYokeDimensions:[...new Set((manifest.scenarios||[]).flatMap(s=>s.covers||[]))],
    generatedAt:new Date().toISOString()
  };
}