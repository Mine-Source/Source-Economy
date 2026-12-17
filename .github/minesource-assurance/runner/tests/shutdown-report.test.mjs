import test from "node:test";
import assert from "node:assert/strict";
import { EventEmitter } from "node:events";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { EphemeralMinecraftServer, fileSha256 } from "../adapters/minecraft/server.mjs";
import { writeJunit } from "../adapters/minecraft/runtime.mjs";

function fakeProcess() {
  const proc=new EventEmitter();
  proc.exitCode=null;
  proc.signalCode=null;
  proc.kill=(signal)=>{
    proc.signalCode=signal;
    queueMicrotask(()=>proc.emit("exit",null,signal));
    return true;
  };
  return proc;
}

test("server shutdown records a graceful exit as successful",async()=>{
  const server=new EphemeralMinecraftServer({platform:"Paper"});
  const proc=fakeProcess();
  server.process=proc;
  server.processSpawned=true;
  server.rcon={
    send:async command=>{
      assert.equal(command,"stop");
      proc.exitCode=0;
      proc.emit("exit",0,null);
      return "stopping";
    },
    end:async()=>{}
  };
  const result=await server.stop(25);
  assert.equal(result.graceful,true);
  assert.equal(result.forcedKill,false);
  assert.equal(result.alive,false);
});
test("server shutdown records a forced kill as non-graceful",async()=>{
  const server=new EphemeralMinecraftServer({platform:"Spigot"});
  server.process=fakeProcess();
  server.processSpawned=true;
  server.rcon={send:async()=>{throw new Error("RCON unavailable");},end:async()=>{}};
  const result=await server.stop(5);
  assert.equal(result.graceful,false);
  assert.equal(result.forcedKill,true);
  assert.equal(result.alive,false);
});
test("JUnit represents optional skipped scenarios as skipped, not failed",()=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"msqa-junit-"));
  try {
    const file=path.join(dir,"junit.xml");
    writeJunit({checks:[
      {id:"pass",status:"passed"},
      {id:"optional",status:"skipped",details:"Not applicable"},
      {id:"failure",status:"failed",details:"Assertion failed"}
    ]},file);
    const xml=fs.readFileSync(file,"utf8");
    assert.match(xml,/<skipped message="skipped">Not applicable<\/skipped>/);
    assert.match(xml,/<failure type="failure"/);
    assert.match(xml,/failures="1" skipped="1"/);
    assert.doesNotMatch(xml,/<failure type="failure" message="skipped"/);
  } finally { fs.rmSync(dir,{recursive:true,force:true}); }
});

test("concurrent stop callers share one shutdown operation",async()=>{
  const server=new EphemeralMinecraftServer({platform:"Paper"});
  const proc=fakeProcess();
  server.process=proc;
  server.processSpawned=true;
  let stopCommands=0;
  server.rcon={
    send:async command=>{
      assert.equal(command,"stop");
      stopCommands++;
      await new Promise(resolve=>setTimeout(resolve,20));
      proc.exitCode=0;
      proc.emit("exit",0,null);
      return "stopping";
    },
    end:async()=>{}
  };
  const first=server.stop(25);
  const second=server.stop(25);
  assert.strictEqual(first,second);
  const [a,b]=await Promise.all([first,second]);
  assert.strictEqual(a,b);
  assert.equal(stopCommands,1);
  assert.equal(a.graceful,true);
});

test("failed startup removes its partially provisioned workspace",async()=>{
  const root=os.tmpdir();
  const before=new Set(fs.readdirSync(root).filter(name=>name.startsWith("minesource-paper-")));
  const dir=fs.mkdtempSync(path.join(root,"msqa-startup-cleanup-"));
  const serverJar=path.join(dir,"paper.jar");
  const pluginJar=path.join(dir,"plugin.jar");
  fs.writeFileSync(serverJar,"synthetic server artifact");
  fs.writeFileSync(pluginJar,"synthetic plugin artifact");
  const missingSupportJar=path.join(dir,"missing-provider.jar");
  const server=new EphemeralMinecraftServer({
    platform:"Paper",serverJar,pluginJar,pluginName:"Fixture",
    serverJarSha256:fileSha256(serverJar),
    supportPluginJars:[missingSupportJar]
  });
  try {
    await assert.rejects(()=>server.start(),/Support plugin JAR missing/);
    assert.equal(server.directory,null);
    const after=fs.readdirSync(root).filter(name=>name.startsWith("minesource-paper-"));
    assert.deepEqual(after.filter(name=>!before.has(name)),[]);
  } finally {
    fs.rmSync(dir,{recursive:true,force:true});
  }
});


test("ephemeral runtime pins its advertised fuzz target to loopback",async()=>{
  const server=new EphemeralMinecraftServer({
    platform:"Paper",serverJar:"/missing/server.jar",pluginJar:"/missing/plugin.jar",
    host:"0.0.0.0"
  });
  await assert.rejects(()=>server.start(),/server JAR missing/);
  assert.equal(server.options.host,"127.0.0.1");
});


test("failed Java spawn does not hang or leak the temporary server workspace",async()=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"msqa-spawn-failure-"));
  const serverJar=path.join(dir,"paper.jar");
  const pluginJar=path.join(dir,"plugin.jar");
  fs.writeFileSync(serverJar,"synthetic server artifact");
  fs.writeFileSync(pluginJar,"synthetic plugin artifact");
  const server=new EphemeralMinecraftServer({
    platform:"Paper",serverJar,pluginJar,pluginName:"Fixture",
    serverJarSha256:fileSha256(serverJar),
    java:path.join(dir,"missing-java-binary")
  });
  try {
    await assert.rejects(()=>server.start(),/process failed to start/);
    assert.equal(server.processSpawned,false);
    assert.equal(server.directory,null);
    assert.equal(fs.existsSync(path.join(dir,"missing-java-binary")),false);
  } finally {
    await server.cleanup().catch(()=>{});
    fs.rmSync(dir,{recursive:true,force:true});
  }
});
