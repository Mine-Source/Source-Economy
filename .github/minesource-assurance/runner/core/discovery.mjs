import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import YAML from "yaml";

export const MAX_PLUGIN_DESCRIPTOR_BYTES = 1024 * 1024;

function asArray(value) {
  if(value==null) return [];
  return Array.isArray(value)?value:[value];
}
function normalize(value) {
  return String(value??"").trim().toLowerCase();
}
function flattenPermissions(permissions) {
  if(!permissions||typeof permissions!=="object"||Array.isArray(permissions)) return [];
  const discovered=new Map();
  for(const [id,definition] of Object.entries(permissions)) {
    const children=typeof definition==="object"&&definition.children&&typeof definition.children==="object"
      ?Object.keys(definition.children):[];
    discovered.set(normalize(id),{
      id,default:typeof definition==="object"?definition.default??null:null,
      description:typeof definition==="object"?definition.description??"": "",
      children
    });
    for(const child of children) {
      const key=normalize(child);
      if(!discovered.has(key)) discovered.set(key,{id:child,default:null,description:"",children:[],inheritedFrom:id});
    }
  }
  return [...discovered.values()];
}

export function parsePluginDescriptor(source,descriptorName="plugin.yml") {
  const parsed=YAML.parse(String(source),{uniqueKeys:true});
  if(!parsed||typeof parsed!=="object"||Array.isArray(parsed))
    throw new Error(descriptorName+" must contain a YAML object.");
  const name=String(parsed.name??"").trim();
  const version=String(parsed.version??"").trim();
  const main=String(parsed.main??"").trim();
  if(!name||!version||(!main&&!parsed.bootstrapper&&!parsed.loader))
    throw new Error(descriptorName+" must identify a name, version and entrypoint.");
  const commands=[];
  if(parsed.commands&&typeof parsed.commands==="object") {
    for(const [id,definition] of Object.entries(parsed.commands)) {
      const config=typeof definition==="object"&&definition?definition:{};
      commands.push({
        id,
        aliases:asArray(config.aliases).flatMap(item=>String(item).split(",")).map(x=>x.trim()).filter(Boolean),
        permission:config.permission?String(config.permission):null,
        description:config.description?String(config.description):"",
        usage:config.usage?String(config.usage):""
      });
    }
  }
  const legacyDependencies=[
    ...asArray(parsed.depend).map(name=>({name:String(name),required:true,source:"depend"})),
    ...asArray(parsed.softdepend).map(name=>({name:String(name),required:false,source:"softdepend"})),
    ...asArray(parsed.loadbefore).map(name=>({name:String(name),required:false,source:"loadbefore"}))
  ];
  const paperDependencies=[];
  const paperServer=parsed.dependencies?.server;
  if(Array.isArray(paperServer)) {
    for(const dep of paperServer) {
      if(typeof dep==="string") paperDependencies.push({name:dep,required:true,source:"paper-plugin.yml"});
      else if(dep&&typeof dep==="object"&&dep.name)
        paperDependencies.push({name:String(dep.name),required:dep.required!==false,source:"paper-plugin.yml"});
    }
  } else if(paperServer&&typeof paperServer==="object") {
    for(const [name,dep] of Object.entries(paperServer)) {
      paperDependencies.push({
        name,
        required:typeof dep==="object"?dep.required!==false:true,
        source:"paper-plugin.yml"
      });
    }
  }
  return {
    descriptor:descriptorName,
    name,version,main:main||null,
    apiVersion:parsed["api-version"]??null,
    bootstrapper:parsed.bootstrapper??null,
    loader:parsed.loader??null,
    commands,
    permissions:flattenPermissions(parsed.permissions),
    dependencies:[...legacyDependencies,...paperDependencies],
    libraries:asArray(parsed.libraries).map(String)
  };
}

export function compareDescriptorToManifest(descriptor,manifest) {
  const findings=[];
  const manifestCommands=new Map((manifest.inventory?.commands||[]).map(item=>[normalize(item.id),item]));
  const manifestPermissions=new Map((manifest.inventory?.permissions||[]).map(item=>[normalize(item.id),item]));
  const manifestIntegrations=new Map();
  for(const item of manifest.inventory?.integrations||[]) {
    manifestIntegrations.set(normalize(item.id),item);
    for(const alias of asArray(item.aliases)) manifestIntegrations.set(normalize(alias),item);
  }
  const actualCommands=new Map();
  if(normalize(descriptor.name)!==normalize(manifest.plugin?.name)) findings.push({
    id:"plugin-name-mismatch",severity:"high",
    message:"JAR descriptor name "+descriptor.name+" does not match manifest plugin.name "+String(manifest.plugin?.name||"(missing)")+"."
  });
  for(const command of descriptor.commands) {
    actualCommands.set(normalize(command.id),command);
    for(const alias of command.aliases) actualCommands.set(normalize(alias),command);
  }
  for(const command of descriptor.commands) {
    if(!manifestCommands.has(normalize(command.id))) findings.push({
      id:"undocumented-command:"+normalize(command.id),severity:"high",
      message:"JAR descriptor registers command /"+command.id+" but manifest inventory.commands does not declare it."
    });
    if(command.permission&&!manifestPermissions.has(normalize(command.permission))) findings.push({
      id:"undocumented-permission:"+normalize(command.permission),severity:"high",
      message:"Command /"+command.id+" uses permission "+command.permission+" which is absent from inventory.permissions."
    });
  }
  for(const item of manifestCommands.values()) {
    if(!actualCommands.has(normalize(item.id))) findings.push({
      id:"manifest-command-not-registered:"+normalize(item.id),severity:"medium",
      message:"Manifest declares command "+item.id+" but it is absent from static descriptor declarations; it may be registered dynamically and must be asserted by a runtime scenario."
    });
  }
  for(const permission of descriptor.permissions) {
    if(!manifestPermissions.has(normalize(permission.id))) findings.push({
      id:"undocumented-permission:"+normalize(permission.id),severity:"high",
      message:"JAR descriptor declares permission "+permission.id+" but manifest inventory.permissions does not declare it."
    });
  }
  for(const item of manifestPermissions.values()) {
    if(!descriptor.permissions.some(permission=>normalize(permission.id)===normalize(item.id))) findings.push({
      id:"manifest-permission-not-registered:"+normalize(item.id),severity:"medium",
      message:"Manifest declares permission "+item.id+" but it is absent from the descriptor permission section. It may be registered dynamically; verify this at runtime."
    });
  }
  for(const dep of descriptor.dependencies) {
    if(!manifestIntegrations.has(normalize(dep.name))) findings.push({
      id:"undocumented-integration:"+normalize(dep.name),severity:dep.required?"high":"medium",
      message:(dep.required?"Required":"Optional")+" dependency "+dep.name+" is absent from inventory.integrations."
    });
  }
  return {
    plugin:{name:descriptor.name,version:descriptor.version,main:descriptor.main,apiVersion:descriptor.apiVersion},
    counts:{commands:descriptor.commands.length,permissions:descriptor.permissions.length,dependencies:descriptor.dependencies.length},
    findings
  };
}

export function inspectPluginJar(jarPath,options={}) {
  const absolute=path.resolve(jarPath);
  if(!fs.existsSync(absolute)||!fs.statSync(absolute).isFile()) throw new Error("Plugin JAR does not exist: "+absolute);
  const jarCommand=options.jarCommand||"jar";
  const listing=spawnSync(jarCommand,["tvf",absolute],{encoding:"utf8",timeout:30000,maxBuffer:8*1024*1024});
  if(listing.error) throw new Error("Cannot inspect JAR; JDK jar command unavailable: "+listing.error.message);
  if(listing.status!==0) throw new Error("JAR listing failed: "+String(listing.stderr||listing.stdout));
  const descriptorSizes=new Map();
  for(const line of String(listing.stdout||"").split(/\r?\n/)) {
    const match=line.match(/^\s*(\d+)\s+.*?\s+(paper-plugin\.yml|plugin\.yml)$/);
    if(match) descriptorSizes.set(match[2],Number(match[1]));
  }
  const descriptorNames=["paper-plugin.yml","plugin.yml"].filter(name=>descriptorSizes.has(name));
  for(const name of descriptorNames) {
    const size=descriptorSizes.get(name);
    if(!Number.isSafeInteger(size)||size<0||size>MAX_PLUGIN_DESCRIPTOR_BYTES)
      throw new Error(name+" exceeds the "+MAX_PLUGIN_DESCRIPTOR_BYTES+" byte descriptor limit.");
  }
  if(descriptorNames.length===0) throw new Error("JAR contains neither root plugin.yml nor root paper-plugin.yml.");
  const temp=fs.mkdtempSync(path.join(os.tmpdir(),"minesource-descriptor-"));
  try {
    const descriptors=[];
    for(const name of descriptorNames) {
      const extract=spawnSync(jarCommand,["xf",absolute,name],{cwd:temp,encoding:"utf8",timeout:30000,maxBuffer:2*1024*1024});
      if(extract.error||extract.status!==0) throw new Error("Unable to extract "+name+": "+String(extract.stderr||extract.error?.message||"unknown error"));
      const file=path.join(temp,name);
      if(!fs.existsSync(file)) throw new Error("Descriptor extraction did not create "+name);
      const stat=fs.statSync(file);
      if(!stat.isFile()||stat.size>MAX_PLUGIN_DESCRIPTOR_BYTES)
        throw new Error(name+" exceeds the "+MAX_PLUGIN_DESCRIPTOR_BYTES+" byte descriptor limit after extraction.");
      descriptors.push(parsePluginDescriptor(fs.readFileSync(file,"utf8"),name));
    }
    return {jarPath:absolute,descriptors,primary:descriptors[0]};
  } finally {
    fs.rmSync(temp,{recursive:true,force:true});
  }
}
