import test from "node:test";
import assert from "node:assert/strict";
import { createMinecraftScenarioAdapter } from "../adapters/minecraft/scenario-adapter.mjs";

function setup(window) {
  const client={
    sequence:1,connected:true,
    snapshot:()=>[],
    getWindow:()=>window,
    clickSlot:async(slot,button,mode)=>({slot,button,mode}),
    closeWindow:async()=>{window=null;return true;}
  };
  const server={logText:"",command:async()=>""};
  const manifest={execution:{actors:[{id:"admin",role:"admin",permissions:[]}]},messagePolicies:[]};
  const adapter=createMinecraftScenarioAdapter({server,actors:new Map([["admin",client]]),manifest});
  return {adapter,client};
}

test("GUI assertions inspect the actual open inventory and item slot",async()=>{
  const {adapter}=setup({title:"Warp menu",slots:[{slot:4,name:"diamond_sword",count:1,displayName:"Arena"}]});
  const scenario={id:"gui-open"};
  await adapter.prepare(scenario,{});
  assert.equal(await adapter.assert("window-open:admin",scenario),true);
  assert.equal(await adapter.assert("window-title-contains:admin:warp menu",scenario),true);
  assert.equal(await adapter.assert("window-slot-item:admin:4:diamond_sword",scenario),true);
  assert.equal(await adapter.assert("window-slot-count:admin:4:1",scenario),true);
  assert.equal(await adapter.assert("window-slot-name-contains:admin:4:arena",scenario),true);
});
test("GUI assertions detect empty and stale windows",async()=>{
  const {adapter}=setup(null);
  const scenario={id:"gui-closed"};
  await adapter.prepare(scenario,{});
  assert.equal(await adapter.assert("window-closed:admin",scenario),true);
  assert.equal(await adapter.assert("window-slot-empty:admin:4",scenario),false);
  const {adapter:openAdapter}=setup({title:"Empty fixture",slots:[]});
  const openScenario={id:"gui-open-empty"};
  await openAdapter.prepare(openScenario,{});
  assert.equal(await openAdapter.assert("window-slot-empty:admin:4",openScenario),true);
});
test("GUI click scenarios preserve explicit click type and mode",async()=>{
  const {adapter}=setup({title:"Admin menu",slots:[]});
  const result=await adapter.execute({actor:"admin",action:"click-slot",slot:8,button:1,mode:2});
  assert.deepEqual(result,{slot:8,button:1,mode:2});
  const close=await adapter.execute({actor:"admin",action:"close-window"});
  assert.equal(close.closed,true);
});