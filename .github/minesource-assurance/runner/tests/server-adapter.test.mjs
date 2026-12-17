import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { appendServerLog, fileSha256, reserveLocalPorts } from "../adapters/minecraft/server.mjs";

test("artifact hashing returns SHA-256 hex",()=>{
  const dir=fs.mkdtempSync(path.join(os.tmpdir(),"ms-qa-test-"));
  try {
    const file=path.join(dir,"artifact.jar");
    fs.writeFileSync(file,"synthetic test artifact");
    assert.match(fileSha256(file),/^[a-f0-9]{64}$/);
  } finally { fs.rmSync(dir,{recursive:true,force:true}); }
});
test("ephemeral server and RCON ports are reserved as distinct local ports",async()=>{
  const ports=await reserveLocalPorts(2);
  assert.equal(ports.length,2);
  assert.equal(new Set(ports).size,2);
  assert.ok(ports.every(port=>Number.isInteger(port)&&port>0&&port<=65535));
});
test("port reservation rejects invalid resource counts",async()=>{
  await assert.rejects(()=>reserveLocalPorts(0),/between 1 and 16/);
  await assert.rejects(()=>reserveLocalPorts(17),/between 1 and 16/);
});

test("ephemeral server log capture enforces a byte cap and records truncation",()=>{
  const chunks=[];
  const server={logText:"",logStream:{write:value=>{chunks.push(Buffer.from(value));return true;}},
    logBytes:0,logTruncated:false,logWriteError:null};
  appendServerLog(server,Buffer.from("12345678"),10);
  appendServerLog(server,Buffer.from("abcdefgh"),10);
  assert.equal(Buffer.concat(chunks).toString(),"12345678ab");
  assert.equal(server.logBytes,10);
  assert.equal(server.logTruncated,true);
  assert.equal(server.logText,"12345678abcdefgh");
  const before=chunks.length;
  appendServerLog(server,"ignored",10);
  assert.equal(chunks.length,before);
});
test("ephemeral server log capture contains write failures without throwing",()=>{
  const server={logText:"",logStream:{write(){throw new Error("disk full");}},
    logBytes:0,logTruncated:false,logWriteError:null};
  assert.doesNotThrow(()=>appendServerLog(server,"diagnostic",100));
  assert.equal(server.logWriteError,"disk full");
  assert.equal(server.logBytes,0);
});
