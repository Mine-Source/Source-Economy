import test from "node:test";
import assert from "node:assert/strict";
import net from "node:net";
import { MAX_CLIENT_EVENT_TEXT_BYTES, SyntheticMinecraftClient } from "../adapters/minecraft/client.mjs";

test("synthetic client event buffer stays bounded and records dropped evidence",()=>{
  const client=new SyntheticMinecraftClient({port:25565,username:"MSQguest",maxEvents:100});
  for(let i=0;i<150;i++) client.recordEvent("chat","message-"+i);
  assert.equal(client.sequence,150);
  assert.equal(client.eventsDropped,50);
  assert.equal(client.snapshot().length,100);
  assert.equal(client.snapshot()[0].text,"message-50");
});
test("synthetic client rejects buffers outside configured bounds",()=>{
  assert.throws(()=>new SyntheticMinecraftClient({port:1,username:"MSQguest",maxEvents:99}),/between 100 and 100000/);
  assert.throws(()=>new SyntheticMinecraftClient({port:1,username:"MSQguest",maxEvents:100001}),/between 100 and 100000/);
});
test("aborted player command stops before later commands can be sent",async()=>{
  const client=new SyntheticMinecraftClient({port:25565,username:"MSQguest"});
  let sends=0;
  client.connected=true;
  client.bot={chat:()=>{sends++;}};
  const controller=new AbortController();
  const pending=client.command("/help",1000,controller.signal);
  controller.abort(new Error("scenario timeout"));
  await assert.rejects(pending,/scenario timeout|aborted/i);
  await assert.rejects(()=>client.command("/help",0,controller.signal),/scenario timeout|aborted/i);
  assert.equal(sends,1);
});

test("failed synthetic player startup releases the Mineflayer bot reference",async()=>{
  const listener=net.createServer();
  const port=await new Promise((resolve,reject)=>{
    listener.once("error",reject);
    listener.listen(0,"127.0.0.1",()=>resolve(listener.address().port));
  });
  await new Promise(resolve=>listener.close(resolve));
  const client=new SyntheticMinecraftClient({host:"127.0.0.1",port,username:"MSQfail"});
  await assert.rejects(()=>client.connect(5000),/ECONNREFUSED|connect/i);
  assert.equal(client.connected,false);
  assert.equal(client.bot,null);
});

test("synthetic client event text is UTF-8 bounded and records truncation",()=>{
  const client=new SyntheticMinecraftClient({port:25565,username:"MSQguest",maxEvents:100});
  const original="😀".repeat(1000);
  const event=client.recordEvent("chat",original);
  assert.equal(event.textTruncated,true);
  assert.equal(event.originalTextBytes,Buffer.byteLength(original,"utf8"));
  assert.ok(Buffer.byteLength(event.text,"utf8")<=MAX_CLIENT_EVENT_TEXT_BYTES);
  assert.equal(client.eventsTextTruncated,1);
  assert.equal(client.snapshot()[0].text,event.text);
});

test("synthetic client event metadata cannot override bounded event fields",()=>{
  const client=new SyntheticMinecraftClient({port:25565,username:"MSQguest",maxEvents:100});
  const event=client.recordEvent("chat","safe",{text:"x".repeat(100000),sequence:999,action:"a".repeat(100),unexpected:"payload"});
  assert.equal(event.text,"safe");
  assert.equal(event.sequence,1);
  assert.equal(event.action,"a".repeat(32));
  assert.equal(Object.hasOwn(event,"unexpected"),false);
  assert.ok(Buffer.byteLength(JSON.stringify(event),"utf8")<MAX_CLIENT_EVENT_TEXT_BYTES*2);
});
