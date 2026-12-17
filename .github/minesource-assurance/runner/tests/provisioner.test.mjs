import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { provisionPaper, provisionSpigot, requestJson, run, writeServerLock } from "../tools/provision-servers.mjs";

test("Paper provisioning requires explicit version and identifying User-Agent",async()=>{
  await assert.rejects(()=>provisionPaper({minecraftVersion:"latest",outputDir:"/tmp/qa",userAgent:"curl"}),/explicit Minecraft version/);
  await assert.rejects(()=>provisionPaper({minecraftVersion:"1.21.11",outputDir:"/tmp/qa",userAgent:"generic"}),/User-Agent/);
});
test("Spigot provisioning refuses an unpinned BuildTools JAR",async()=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"qa-buildtools-test-"));
  try {
    const jar=path.join(dir,"BuildTools.jar"); fs.writeFileSync(jar,"synthetic");
    await assert.rejects(()=>provisionSpigot({minecraftVersion:"1.21.11",outputDir:dir,buildToolsJarPath:jar,buildToolsSha256:""}),/pinned SHA-256/);
    const wrong="0".repeat(64);
    await assert.rejects(()=>provisionSpigot({minecraftVersion:"1.21.11",outputDir:dir,buildToolsJarPath:jar,buildToolsSha256:wrong}),/mismatch/);
  } finally { fs.rmSync(dir,{recursive:true,force:true}); }
});
test("artifact SHA-256 is represented by exact bytes",()=>{
  const digest=createHash("sha256").update("test").digest("hex");
  assert.match(digest,/^[a-f0-9]{64}$/);
});
test("Paper artifact downloads reject untrusted hosts and redirects before writing",async()=>{
  const { downloadVerified }=await import("../tools/provision-servers.mjs");
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"qa-paper-download-"));
  const destination=path.join(dir,"server.jar");
  const checksum=createHash("sha256").update("safe").digest("hex");
  let requests=0;
  try {
    await assert.rejects(()=>downloadVerified("https://evil.example/server.jar",destination,checksum,{},async()=>{requests++;}),/official HTTPS artifact host/);
    await assert.rejects(()=>downloadVerified("https://fill-data.papermc.io/server.jar",destination,checksum,{},async()=>new Response(null,{status:302,headers:{location:"https://evil.example/payload"}})),/official HTTPS artifact host/);
    assert.equal(requests,0);
    assert.equal(fs.existsSync(destination),false);
  } finally { fs.rmSync(dir,{recursive:true,force:true}); }
});
test("Paper artifact downloads enforce checksum and create files without overwrite",async()=>{
  const { downloadVerified }=await import("../tools/provision-servers.mjs");
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"qa-paper-download-"));
  const destination=path.join(dir,"server.jar");
  const bytes=Buffer.from("verified artifact");
  const checksum=createHash("sha256").update(bytes).digest("hex");
  const fakeFetch=async()=>new Response(bytes,{status:200,headers:{"content-length":String(bytes.length)}});
  try {
    await assert.rejects(()=>downloadVerified("https://fill-data.papermc.io/server.jar",destination,"0".repeat(64),{},fakeFetch),/SHA-256 mismatch/);
    assert.equal(fs.existsSync(destination),false);
    const result=await downloadVerified("https://fill-data.papermc.io/server.jar",destination,checksum,{},fakeFetch);
    assert.equal(result.sha256,checksum);
    assert.equal(fs.readFileSync(destination).toString(),bytes.toString());
    assert.equal(fs.statSync(destination).mode&0o777,0o600);
    await assert.rejects(()=>downloadVerified("https://fill-data.papermc.io/server.jar",destination,checksum,{},fakeFetch),error=>error.code==="EEXIST");
  } finally { fs.rmSync(dir,{recursive:true,force:true}); }
});

test("Paper artifact downloads reject oversized declared bodies and redirect chains",async()=>{
  const { downloadVerified }=await import("../tools/provision-servers.mjs");
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"qa-paper-bounds-"));
  const destination=path.join(dir,"server.jar");
  const checksum="a".repeat(64);
  let calls=0;
  try {
    await assert.rejects(()=>downloadVerified("https://fill-data.papermc.io/server.jar",destination,checksum,{},async()=>new Response(null,{status:200,headers:{"content-length":String(512*1024*1024+1)}})),/maximum permitted download size/);
    await assert.rejects(()=>downloadVerified("https://fill-data.papermc.io/server.jar",destination,checksum,{},async()=>{calls++;return new Response(null,{status:302,headers:{location:"/next"}})}),/redirect limit exceeded/);
    assert.equal(calls,4);
    assert.equal(fs.existsSync(destination),false);
  } finally { fs.rmSync(dir,{recursive:true,force:true}); }
});

test("Paper metadata API rejects untrusted hosts and cross-host redirects",async()=>{
  let calls=0;
  await assert.rejects(()=>requestJson("https://evil.example/api",{},async()=>{calls++;}),/official HTTPS API host/);
  await assert.rejects(()=>requestJson("https://fill.papermc.io/v3/test",{},async()=>new Response(null,{status:302,headers:{location:"https://evil.example/metadata"}})),/official HTTPS API host/);
  assert.equal(calls,0);
});
test("Paper metadata API bounds response size and parses valid JSON",async()=>{
  await assert.rejects(()=>requestJson("https://fill.papermc.io/v3/test",{},async()=>new Response(null,{status:200,headers:{"content-length":String(4*1024*1024+1)}})),/maximum permitted response size/);
  const data=await requestJson("https://fill.papermc.io/v3/test",{},async()=>new Response(JSON.stringify([{id:7,channel:"STABLE"}]),{status:200}));
  assert.deepEqual(data,[{id:7,channel:"STABLE"}]);
});

test("Paper metadata API rejects streamed bodies over its byte budget",async()=>{
  const oversized=new ReadableStream({
    start(controller) {
      controller.enqueue(new Uint8Array(3*1024*1024));
      controller.enqueue(new Uint8Array(2*1024*1024));
      controller.close();
    }
  });
  await assert.rejects(()=>requestJson("https://fill.papermc.io/v3/test",{},async()=>new Response(oversized,{status:200})),/maximum permitted response size/);
});
test("Paper metadata API rejects excessive redirects, credential URLs and malformed JSON",async()=>{
  let calls=0;
  await assert.rejects(()=>requestJson("https://user:pass@fill.papermc.io/v3/test",{},async()=>{calls++;}),/official HTTPS API host/);
  await assert.rejects(()=>requestJson("https://fill.papermc.io/v3/test",{},async()=>{calls++;return new Response(null,{status:302,headers:{location:"/next"}})}),/redirect limit exceeded/);
  await assert.rejects(()=>requestJson("https://fill.papermc.io/v3/test",{},async()=>new Response("{not-json",{status:200})),/invalid JSON/);
  assert.equal(calls,3);
});

test("server lock serializes only normalized verified metadata and never overwrites",()=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"qa-server-lock-"));
  const paperPath=path.join(dir,"paper.jar");
  const spigotPath=path.join(dir,"spigot.jar");
  fs.writeFileSync(paperPath,"paper artifact");
  fs.writeFileSync(spigotPath,"spigot artifact");
  const paper={
    platform:"Paper",minecraftVersion:"1.21.11",serverVersion:"42",channel:"STABLE",
    path:paperPath,sha256:createHash("sha256").update("paper artifact").digest("hex"),
    bytes:14,downloadUrl:"https://untrusted.example/should-not-be-persisted"
  };
  const spigot={
    platform:"Spigot",minecraftVersion:"1.21.11",serverVersion:"1.21.11",
    path:spigotPath,sha256:createHash("sha256").update("spigot artifact").digest("hex"),
    bytes:15,buildLog:"untrusted process output must not be persisted"
  };
  try {
    const lock=writeServerLock(dir,{minecraftVersion:"1.21.11",paper,spigot});
    const raw=fs.readFileSync(lock,"utf8");
    const data=JSON.parse(raw);
    assert.equal(fs.statSync(lock).mode&0o777,0o600);
    assert.equal(data.paper.serverVersion,"42");
    assert.equal(data.paper.path,paperPath);
    assert.equal(data.spigot.path,spigotPath);
    assert.equal("downloadUrl" in data.paper,false);
    assert.equal("buildLog" in data.spigot,false);
    assert.equal(raw.includes("untrusted.example"),false);
    assert.equal(raw.includes("untrusted process output"),false);
    assert.throws(()=>writeServerLock(dir,{minecraftVersion:"1.21.11",paper,spigot}),error=>error.code==="EEXIST");
  } finally { fs.rmSync(dir,{recursive:true,force:true}); }
});

test("server lock rejects artifacts outside its output directory and invalid hashes",()=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"qa-server-lock-reject-"));
  const outside=fs.mkdtempSync(path.join(os.tmpdir(),"qa-server-lock-outside-"));
  const artifactPath=path.join(outside,"paper.jar");
  fs.writeFileSync(artifactPath,"paper");
  const paper={platform:"Paper",minecraftVersion:"1.21.11",serverVersion:"3",channel:"STABLE",path:artifactPath,sha256:"a".repeat(64),bytes:5};
  try {
    assert.throws(()=>writeServerLock(dir,{minecraftVersion:"1.21.11",paper}),/inside the lock output directory/);
    paper.path=path.join(dir,"paper.jar");
    fs.writeFileSync(paper.path,"paper");
    paper.sha256="invalid";
    assert.throws(()=>writeServerLock(dir,{minecraftVersion:"1.21.11",paper}),/invalid artifact integrity metadata/);
    paper.sha256=createHash("sha256").update("different bytes").digest("hex");
    paper.bytes=5;
    assert.throws(()=>writeServerLock(dir,{minecraftVersion:"1.21.11",paper}),/do not match the supplied integrity metadata/);
    paper.sha256=createHash("sha256").update("paper").digest("hex");
    paper.bytes=4;
    assert.throws(()=>writeServerLock(dir,{minecraftVersion:"1.21.11",paper}),/do not match the supplied integrity metadata/);
    assert.equal(fs.existsSync(path.join(dir,"servers.lock.json")),false);
  } finally { fs.rmSync(dir,{recursive:true,force:true}); fs.rmSync(outside,{recursive:true,force:true}); }
});


test("provisioning command timeout terminates the process group and reports timeout",async()=>{
  await assert.rejects(
    ()=>run(process.execPath,["-e","setInterval(()=>{},1000)"],{timeoutMs:100,killGraceMs:100}),
    /timed out/
  );
});

test("provisioning command preserves bounded output on nonzero exit",async()=>{
  await assert.rejects(
    ()=>run(process.execPath,["-e","console.log('diagnostic');process.exit(7)"],{timeoutMs:5000}),
    error=>error.message.includes("exited with code 7")&&error.message.includes("diagnostic")
  );
});
