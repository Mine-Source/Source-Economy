import { domainProfile } from "./domain-profiles.mjs";

const REQUIRED_DIMENSIONS=[
  "invalid-input","missing-input","boundaries","permission-denial","duplicate","replay",
  "concurrency","stale-state","disconnect","persistence-failure","rollback","privacy-leak"
];
const VALID_PLATFORMS=new Set(["Paper","Spigot","Purpur","Velocity"]);
const riskForPermission=permission=>permission?.default==="op"?"high":"medium";
const unique=values=>[...new Set(values)];

export function scaffoldManifest({template,descriptor,pluginId,repository,domain,capabilities,platforms,minecraftVersion,artifactPath}) {
  if(!template||typeof template!=="object") throw new Error("A v3 manifest template is required.");
  if(!descriptor?.name||!descriptor?.descriptor) throw new Error("A parsed plugin descriptor is required.");
  if(!/^[a-z0-9][a-z0-9-]*$/.test(String(pluginId||""))) throw new Error("pluginId must be a lowercase slug.");
  if(!/^[A-Za-z0-9_.-]+\/[A-Za-z0-9_.-]+$/.test(String(repository||""))) throw new Error("repository must use owner/repository format.");
  if(!minecraftVersion) throw new Error("An explicit Minecraft version is required.");
  const profile=domainProfile(domain);
  const selected=unique(capabilities||[]);
  if(!selected.length) throw new Error("At least one explicit domain capability is required.");
  for(const capability of selected) if(!profile.capabilities[capability])
    throw new Error("Unknown "+domain+" capability: "+capability);
  const selectedPlatforms=unique(platforms||[]);
  if(!selectedPlatforms.length||selectedPlatforms.some(name=>!VALID_PLATFORMS.has(name)))
    throw new Error("Declare one or more supported platform names: Paper, Spigot, Purpur, Velocity.");
  const scenariosByCapability=new Map();
  for(const capability of selected) {
    const requirement=profile.capabilities[capability];
    scenariosByCapability.set(capability,requirement.scenarios);
  }
  const scenarios=new Map();
  for(const [capability,ids] of scenariosByCapability) for(const id of ids)
    if(!scenarios.has(id)) scenarios.set(id,{id,required:true,steps:[],assertions:[],covers:[]});
  const addScenario=(id,covers=[])=>{
    if(!scenarios.has(id)) scenarios.set(id,{id,required:true,steps:[],assertions:[],covers:[]});
    const scenario=scenarios.get(id);
    scenario.covers=unique([...scenario.covers,...covers]);
    return id;
  };
  const commandScenario=addScenario("command-inventory-smoke",["permission-denial","wrong-sender","invalid-input"]);
  const permissionScenario=addScenario("permission-boundaries",["permission-denial","privacy-leak"]);
  const integrationScenario=addScenario("integration-availability",["integration-absent","integration-incompatible"]);
  for(const [capability,ids] of scenariosByCapability) {
    const dimensions=profile.capabilities[capability].dimensions||[];
    const scenario=ids[0];
    if(scenario&&scenarios.has(scenario)) scenarios.get(scenario).covers=unique([...scenarios.get(scenario).covers,...dimensions]);
  }
  const requiredPlatformNames=selectedPlatforms.filter(name=>name==="Paper"||name==="Spigot");
  const platformEntries=selectedPlatforms.map(name=>({
    name,minecraftVersion,serverVersion:"REPLACE_WITH_PINNED_BUILD",javaVersion:21,
    required:name==="Paper"||name==="Spigot",
    ...(name==="Velocity"?{proxyModule:true,notes:"Proxy runtime adapter is not yet available; do not use as a required Bukkit target."}:
      name==="Purpur"?{notes:"Optional until the workflow can provision a pinned Purpur build automatically; require only with a pre-provisioned JAR."}:{
      serverJarPath:"artifacts/"+name.toLowerCase()+".jar",
      serverJarSha256:"0".repeat(64),javaExecutable:"java"
    })
  }));
  const manifest=structuredClone(template);
  manifest.plugin={...manifest.plugin,id:pluginId,name:descriptor.name,repository,domain,capabilities:selected};
  manifest.artifact={...manifest.artifact,path:artifactPath,descriptor:descriptor.descriptor,sha256:"0".repeat(64),sameArtifactAcrossPlatforms:true};
  manifest.platforms=platformEntries;
  manifest.inventory={
    commands:(descriptor.commands||[]).map(command=>({
      id:command.id,description:command.description||"Command discovered in the packaged plugin descriptor.",
      risk:"medium",tests:[commandScenario]
    })),
    permissions:(descriptor.permissions||[]).map(permission=>({
      id:permission.id,description:permission.description||"Permission discovered in the packaged plugin descriptor.",
      risk:riskForPermission(permission),tests:[permissionScenario]
    })),
    features:selected.map(capability=>({
      id:capability,description:"Declared domain capability; complete its scenario coverage before certification.",
      risk:"medium",tests:scenariosByCapability.get(capability)
    })),
    gui:[],integrations:(descriptor.dependencies||[]).map(dependency=>({
      id:dependency.name,description:"Dependency discovered in "+dependency.source+".",
      risk:dependency.required?"high":"medium",tests:[integrationScenario]
    })),
    events:[],publicApis:[],configuration:[],messageSources:[]
  };
  if(selected.includes("lifecycle")) manifest.inventory.events=[
    {id:"plugin-enable",description:"Plugin enable lifecycle.",risk:"high",tests:scenariosByCapability.get("lifecycle")},
    {id:"plugin-disable",description:"Plugin disable lifecycle.",risk:"high",tests:scenariosByCapability.get("lifecycle")}
  ];
  if(selected.includes("world-management")) manifest.inventory.events.push({
    id:"world-unload",description:"World unload and resource cleanup.",risk:"high",tests:scenariosByCapability.get("world-management")
  });
  if(selected.includes("public-api")) manifest.inventory.publicApis=[{
    id:"public-api",description:"Public API contract declared by the plugin.",risk:"high",tests:scenariosByCapability.get("public-api")
  }];
  if(selected.includes("items")) manifest.inventory.configuration=[{
    id:"item-limits",description:"Item and inventory boundary configuration.",risk:"medium",tests:scenariosByCapability.get("items")
  }];
  const requiredSurfaces=unique(selected.flatMap(capability=>profile.capabilities[capability].inventory));
  const surfaceFallbackScenario={
    commands:commandScenario,permissions:permissionScenario,integrations:integrationScenario
  };
  for(const surface of requiredSurfaces) {
    if(manifest.inventory[surface].length) continue;
    const linked=unique(selected.filter(capability=>profile.capabilities[capability].inventory.includes(surface))
      .flatMap(capability=>scenariosByCapability.get(capability)));
    const fallback=surfaceFallbackScenario[surface]||addScenario("inventory-"+surface+"-smoke");
    manifest.inventory[surface].push({
      id:"todo-"+surface,
      description:"TODO: replace this placeholder with the complete "+surface+" inventory from the plugin source and runtime.",
      risk:["gui","integrations","publicApis","messageSources"].includes(surface)?"high":"medium",
      tests:unique([...linked,fallback])
    });
  }
  manifest.scenarios=[...scenarios.values()].map(scenario=>({
    ...scenario,platforms:requiredPlatformNames.length?requiredPlatformNames:undefined
  }));
  manifest.pokaYoke={
    requiredDimensions:unique([...(manifest.pokaYoke?.requiredDimensions||REQUIRED_DIMENSIONS),
      ...selected.flatMap(capability=>profile.capabilities[capability].dimensions||[])]),
    negativeCasePolicy:"fail-closed"
  };
  if(manifest.performance?.loadProfiles?.[0])
    manifest.performance.loadProfiles[0].command=descriptor.commands?.[0]?.id?"/"+descriptor.commands[0].id:"/help";
  return manifest;
}
