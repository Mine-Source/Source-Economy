import { syntheticUsername } from "../core/actors.mjs";
import test from "node:test";
import assert from "node:assert/strict";
import { evaluateMessageDelivery } from "../core/message-policy.mjs";
import { executeScenario } from "../core/scenario-engine.mjs";

test("private message rejects broadcast leakage", () => {
  const result=evaluateMessageDelivery({
    id:"pm-privacy",visibility:"private-player",contentPattern:"secret hello",
    allowedRecipients:["issuer"],requiredRecipients:["issuer"],
    forbiddenRecipients:["bystander","same-world","other-world","online-player"]
  },[{recipientRole:"issuer",text:"secret hello"},{recipientRole:"bystander",text:"secret hello"}]);
  assert.equal(result.passed,false);
  assert.match(result.failures.join(" "),/forbidden recipient|Private message/);
});
test("console-only output rejects player delivery", () => {
  const result=evaluateMessageDelivery({
    id:"console-debug",visibility:"console-only",contentPattern:"database migration",
    allowedRecipients:["console"],requiredRecipients:["console"],forbiddenRecipients:["issuer","target","bystander"]
  },[{recipientRole:"console",text:"database migration complete"},{recipientRole:"issuer",text:"database migration complete"}]);
  assert.equal(result.passed,false);
});
test("sensitive message requires redacted audit when console receives it", () => {
  const result=evaluateMessageDelivery({
    id:"private-token",visibility:"private-player",contentPattern:"token=abc",sensitive:true,
    consoleMayReceiveRedactedAudit:true,allowedRecipients:["issuer","console"],requiredRecipients:["issuer"],
    forbiddenRecipients:["bystander","online-player"]
  },[{recipientRole:"issuer",text:"token=abc"},{recipientRole:"console",text:"token=abc",redacted:false}]);
  assert.equal(result.passed,false);
  assert.match(result.failures.join(" "),/Sensitive message/);
});
test("state-changing scenario without cleanup is blocked before execution",async()=>{
  let executed=false;
  const result=await executeScenario({id:"no-cleanup",domain:"functional",assertions:["state-changed"],stateChanges:true,
    steps:[{id:"mutate",action:"mutate",actor:"admin"}]},
    {execute:async()=>{executed=true;},assert:async()=>true},{});
  assert.equal(result.status,"failed"); assert.equal(executed,false);
});
test("cleanup runs after a failed scenario step",async()=>{
  let cleaned=false;
  const result=await executeScenario({id:"cleanup-on-failure",domain:"functional",assertions:["persisted"],stateChanges:true,
    cleanup:["restore-fixture"],steps:[{id:"break",action:"break",actor:"admin"}]},
    {prepare:async()=>{},execute:async()=>{throw new Error("synthetic failure");},assert:async()=>true,
      cleanup:async()=>{cleaned=true;}},{});
  assert.equal(cleaned,true); assert.equal(result.status,"failed");
});
test("cleanup failure is fatal",async()=>{
  const result=await executeScenario({id:"cleanup-failure",domain:"functional",assertions:["x"],stateChanges:true,
    cleanup:["restore"],steps:[{id:"noop",action:"noop",actor:"admin"}]},
    {execute:async()=>true,assert:async()=>true,cleanup:async()=>{throw new Error("restore failed");}},{});
  assert.equal(result.status,"failed"); assert.match(result.errors.join(" "),/Cleanup failed/);
});
test("synthetic Minecraft usernames are valid, deterministic and bounded",()=>{
  assert.equal(syntheticUsername("admin"),"MSQadmin");
  assert.equal(syntheticUsername("a very long actor id"),"MSQaverylongacto");
  assert.match(syntheticUsername("actor-123"),/^[A-Za-z0-9_]{3,16}$/);
});
test("synthetic actor IDs that normalize to nothing are rejected",()=>{
  assert.throws(()=>syntheticUsername("___---"),/at least one ASCII letter or digit/);
});

test("scenario timeout aborts pending actor work before cleanup",async()=>{
  let cleanupCalled=false;
  let signalObserved=false;
  const result=await executeScenario({
    id:"timeout-abort",domain:"functional",stateChanges:true,required:true,
    steps:[{id:"long-action",actor:"player",action:"wait"}],
    assertions:["actor-connected:player"],
    cleanup:["restore"]
  },{
    prepare:async()=>{},
    execute:async(_step,context)=>new Promise((resolve,reject)=>{
      context.signal.addEventListener("abort",()=>{
        signalObserved=true;
        reject(context.signal.reason||new Error("aborted"));
      },{once:true});
    }),
    assert:async()=>true,
    cleanup:async()=>{cleanupCalled=true;}
  },{}, {stepTimeoutSeconds:1,scenarioTimeoutSeconds:2,cleanupTimeoutSeconds:1});
  assert.equal(signalObserved,true);
  assert.equal(cleanupCalled,true);
  assert.equal(result.status,"failed");
  assert.ok(result.errors.length>0);
});

test("explicit failed step observations block a scenario and still execute cleanup",async()=>{
  let cleaned=false;
  const result=await executeScenario({
    id:"failed-observation",domain:"security",stateChanges:true,required:true,
    steps:[{id:"fuzz",actor:"admin",action:"fuzz-command"}],
    assertions:["server-healthy"],
    cleanup:["restore"]
  },{
    execute:async()=>({passed:false,failures:[{error:"server error"}]}),
    assert:async()=>true,
    cleanup:async()=>{cleaned=true;}
  },{}, {stepTimeoutSeconds:1,cleanupTimeoutSeconds:1});
  assert.equal(result.status,"failed");
  assert.equal(result.steps[0].status,"failed");
  assert.equal(cleaned,true);
  assert.ok(result.errors.some(error=>error.includes("explicit failure")));
});


test("uncancelled adapter work blocks cleanup after cancellation grace",async()=>{
  let cleanupCalled=false;
  let operationSettled=false;
  const result=await executeScenario({
    id:"uncancelled-operation",domain:"functional",stateChanges:true,
    assertions:["state-restored"],cleanup:["restore-world"],
    steps:[{id:"mutate",action:"mutate",actor:"admin"}]
  },{
    execute:async()=>new Promise(resolve=>{
      setTimeout(()=>{operationSettled=true;resolve(true);},1200);
    }),
    assert:async()=>true,
    cleanup:async()=>{cleanupCalled=true;}
  },{}, {stepTimeoutSeconds:1,scenarioTimeoutSeconds:1,cleanupTimeoutSeconds:1,cancellationGraceSeconds:0.01});
  assert.equal(result.status,"failed");
  assert.equal(cleanupCalled,false);
  assert.equal(operationSettled,false);
  assert.equal(result.cleanup[0].status,"blocked");
  assert.equal(result.halted,true);
  assert.match(result.errors.join(" "),/cleanup was blocked/);
});

test("cleanup timeout aborts its operation and blocks later cleanup actions",async()=>{
  let cleanupAborted=false;
  let secondCleanupStarted=false;
  const result=await executeScenario({
    id:"cleanup-timeout",domain:"functional",stateChanges:true,
    assertions:["state-restored"],cleanup:["restore-world","release-lock"],
    steps:[{id:"mutate",action:"mutate",actor:"admin"}]
  },{
    execute:async()=>true,
    assert:async()=>true,
    cleanup:async(action,_scenario,context)=>{
      if(action==="restore-world") {
        await new Promise((resolve,reject)=>{
          context.signal.addEventListener("abort",()=>{
            cleanupAborted=true;
            reject(context.signal.reason||new Error("cleanup aborted"));
          },{once:true});
        });
      }
      if(action==="release-lock") secondCleanupStarted=true;
    }
  },{}, {stepTimeoutSeconds:1,cleanupTimeoutSeconds:1});
  assert.equal(result.status,"failed");
  assert.equal(cleanupAborted,true);
  assert.equal(secondCleanupStarted,false);
  assert.equal(result.cleanup.length,1);
  assert.equal(result.cleanup[0].status,"failed");
});
