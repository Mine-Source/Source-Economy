import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { MAX_PLUGIN_DESCRIPTOR_BYTES, parsePluginDescriptor, compareDescriptorToManifest, inspectPluginJar } from "../core/discovery.mjs";

const descriptor=`
name: SourceTest
version: 1.2.3
main: dev.minesource.test.SourceTest
api-version: '1.21'
depend: [Vault]
softdepend:
  - PlaceholderAPI
commands:
  warp:
    description: Teleport to a saved warp
    aliases: [w, go]
    permission: sourcetest.warp
permissions:
  sourcetest.warp:
    description: Allows warp use
    default: true
  sourcetest.admin:
    description: Admin actions
    default: op
    children:
      sourcetest.warp: true
`;

test("descriptor discovery extracts commands aliases permissions and dependencies",()=>{
  const result=parsePluginDescriptor(descriptor,"plugin.yml");
  assert.equal(result.name,"SourceTest");
  assert.equal(result.version,"1.2.3");
  assert.deepEqual(result.commands[0].aliases,["w","go"]);
  assert.equal(result.commands[0].permission,"sourcetest.warp");
  assert.deepEqual(result.dependencies.map(x=>[x.name,x.required]),[["Vault",true],["PlaceholderAPI",false]]);
  assert.equal(result.permissions.length,2);
  assert.deepEqual(result.permissions[1].children,["sourcetest.warp"]);
});
test("descriptor discovery rejects invalid YAML and missing entrypoint",()=>{
  assert.throws(()=>parsePluginDescriptor("name: [broken","plugin.yml"));
  assert.throws(()=>parsePluginDescriptor("name: MissingMain\nversion: 1.0.0\n","plugin.yml"),/entrypoint/);
});
test("inventory comparison detects undocumented commands permissions and dependencies",()=>{
  const parsed=parsePluginDescriptor(descriptor);
  const result=compareDescriptorToManifest(parsed,{
    inventory:{
      commands:[{id:"warp"}],
      permissions:[{id:"sourcetest.warp"}],
      integrations:[]
    }
  });
  assert.ok(result.findings.some(x=>x.id==="undocumented-permission:sourcetest.admin"));
  assert.ok(result.findings.some(x=>x.id==="undocumented-integration:vault"));
  assert.ok(result.findings.some(x=>x.id==="undocumented-integration:placeholderapi"));
});
test("inventory comparison detects manifest claims absent from the JAR descriptor",()=>{
  const parsed=parsePluginDescriptor(descriptor);
  const result=compareDescriptorToManifest(parsed,{
    inventory:{
      commands:[{id:"warp"},{id:"home"}],
      permissions:[{id:"sourcetest.warp"},{id:"sourcetest.home"}],
      integrations:[{id:"vault"}]
    }
  });
  assert.ok(result.findings.some(x=>x.id==="manifest-command-not-registered:home"));
  assert.ok(result.findings.some(x=>x.id==="manifest-permission-not-registered:sourcetest.home"));
});


test("JAR discovery rejects oversized root plugin descriptors before extraction",()=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"msqa-discovery-large-"));
  try {
    fs.writeFileSync(path.join(dir,"plugin.yml"),"name: SourceTest\\nversion: 1.2.3\\nmain: dev.minesource.test.SourceTest\\n"+"#".padEnd(MAX_PLUGIN_DESCRIPTOR_BYTES+1,"x"));
    const jar=spawnSync("jar",["cf","oversized-plugin.jar","plugin.yml"],{cwd:dir,encoding:"utf8"});
    if(jar.error||jar.status!==0) throw new Error("JDK jar command required for this integration test: "+String(jar.stderr||jar.error?.message));
    assert.throws(()=>inspectPluginJar(path.join(dir,"oversized-plugin.jar")),/descriptor limit/);
  } finally {
    fs.rmSync(dir,{recursive:true,force:true});
  }
});

test("JAR discovery extracts the real root plugin.yml and reconciles it",()=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"msqa-discovery-"));
  try {
    fs.writeFileSync(path.join(dir,"plugin.yml"),descriptor);
    const jar=spawnSync("jar",["cf","fixture-plugin.jar","plugin.yml"],{cwd:dir,encoding:"utf8"});
    if(jar.error||jar.status!==0) throw new Error("JDK jar command required for this integration test: "+String(jar.stderr||jar.error?.message));
    const discovered=inspectPluginJar(path.join(dir,"fixture-plugin.jar"));
    assert.equal(discovered.primary.name,"SourceTest");
    assert.equal(discovered.primary.commands[0].id,"warp");
  } finally {
    fs.rmSync(dir,{recursive:true,force:true});
  }
});
