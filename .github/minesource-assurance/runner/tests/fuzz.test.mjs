import test from "node:test";
import assert from "node:assert/strict";
import { generateFuzzInputs } from "../adapters/minecraft/fuzz.mjs";
import { createMinecraftScenarioAdapter } from "../adapters/minecraft/scenario-adapter.mjs";

test("fuzz corpus is deterministic and includes edge-case families",()=>{
  const first=generateFuzzInputs({iterations:8,seed:"warp-seed",maxPayloadLength:64});
  const second=generateFuzzInputs({iterations:8,seed:"warp-seed",maxPayloadLength:64});
  assert.deepEqual(first,second);
  assert.ok(first.some(value=>value.includes("../")));
  assert.ok(first.some(value=>value.includes("NaN")));
  assert.ok(first.some(value=>value.includes("😀")));
  assert.ok(first.every(value=>value.length<=64));
});
test("fuzz corpus rejects invalid iteration and payload budgets",()=>{
  assert.throws(()=>generateFuzzInputs({iterations:0}),/between 1 and 1000/);
  assert.throws(()=>generateFuzzInputs({iterations:2,maxPayloadLength:221}),/between 1 and 220/);
});
test("fuzz-command sends bounded adversarial inputs through a synthetic player",async()=>{
  const sent=[];
  const client={connected:true,sequence:0,command:async command=>{sent.push(command);client.sequence++;return [];},snapshot:()=>[],getWindow:()=>null};
  const server={process:null,logText:"",logFile:null,command:async()=>""};
  const manifest={execution:{actors:[{id:"attacker",role:"admin",permissions:["*"]}]},messagePolicies:[]};
  const adapter=createMinecraftScenarioAdapter({server,actors:new Map([["attacker",client]]),manifest});
  await adapter.prepare({id:"fuzz-case"},{});
  const result=await adapter.execute({actor:"attacker",action:"fuzz-command",template:"/warp {input}",iterations:3,seed:"test",maxPayloadLength:50,waitMs:0});
  assert.equal(result.passed,true);
  assert.equal(result.sent,sent.length);
  assert.ok(sent.length>3);
  assert.ok(sent.every(command=>command.startsWith("/warp ")));
  assert.ok(sent.every(command=>command.length<=256));
  assert.equal(result.templateSha256.length,64);
  assert.equal(result.payloadCorpusSha256.length,64);
});
test("fuzz-command rejects templates without exactly one placeholder",async()=>{
  const client={connected:true,sequence:0,command:async()=>[],snapshot:()=>[],getWindow:()=>null};
  const server={process:null,logText:"",logFile:null,command:async()=>""};
  const manifest={execution:{actors:[{id:"attacker",role:"admin",permissions:["*"]}]},messagePolicies:[]};
  const adapter=createMinecraftScenarioAdapter({server,actors:new Map([["attacker",client]]),manifest});
  await assert.rejects(()=>adapter.execute({actor:"attacker",action:"fuzz-command",template:"/warp value",iterations:1}),/exactly one/);
});

test("fuzz payload budget counts UTF-16 code units, not Unicode code points",()=>{
  const values=generateFuzzInputs({iterations:40,seed:"unicode-budget",maxPayloadLength:17});
  assert.ok(values.every(value=>value.length<=17));
});

test("fuzz-command stops before sending more payloads when its scenario is aborted",async()=>{
  const controller=new AbortController();
  let sent=0;
  const client={
    connected:true,sequence:0,eventsDropped:0,
    command:async(_command,_wait,signal)=>{
      sent++;
      if(sent===2) controller.abort(new Error("fuzz deadline"));
      if(signal?.aborted) throw signal.reason;
    },
    snapshot:()=>[],
    getWindow:()=>null
  };
  const server={process:null,logText:"",logFile:null,command:async()=>""};
  const manifest={execution:{actors:[{id:"attacker",role:"admin",permissions:["*"]}]},messagePolicies:[]};
  const adapter=createMinecraftScenarioAdapter({server,actors:new Map([["attacker",client]]),manifest});
  await adapter.prepare({id:"fuzz-abort"},{});
  const result=await adapter.execute({
    actor:"attacker",action:"fuzz-command",template:"/warp {input}",
    iterations:5,seed:"abort-seed",maxPayloadLength:30,waitMs:0
  },{signal:controller.signal});
  assert.equal(result.passed,false);
  assert.equal(result.failed,1);
  assert.equal(sent,2);
});

test("privacy assertions fail closed when the synthetic event buffer dropped messages",async()=>{
  const client={
    connected:true,sequence:5,eventsDropped:0,
    snapshot:()=>[{sequence:5,channel:"chat",text:"private confirmation"}],
    getWindow:()=>null
  };
  const server={process:null,logText:"",logFile:null,command:async()=>""};
  const manifest={
    execution:{actors:[{id:"issuer",role:"issuer",permissions:[]}]},
    messagePolicies:[{
      id:"private-confirmation",visibility:"private-player",contentPattern:"private confirmation",
      channels:["chat"],allowedRecipients:["issuer"],requiredRecipients:["issuer"],
      forbiddenRecipients:["target","bystander","online-player"],tests:["privacy"]
    }]
  };
  const adapter=createMinecraftScenarioAdapter({server,actors:new Map([["issuer",client]]),manifest});
  const scenario={id:"privacy"};
  await adapter.prepare(scenario,{});
  client.eventsDropped=1;
  await assert.rejects(()=>adapter.assert("message-policy:private-confirmation",scenario),/event buffer overflowed/);
});
