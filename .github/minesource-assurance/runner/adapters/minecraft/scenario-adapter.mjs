import { setTimeout as delay } from "node:timers/promises";
import fs from "node:fs";
import crypto from "node:crypto";
import { evaluateMessageDelivery } from "../../core/message-policy.mjs";
import { syntheticUsername } from "../../core/actors.mjs";
import { generateFuzzInputs } from "./fuzz.mjs";
import { crawlMinecraftGui } from "./gui-crawler.mjs";
import { runLocalProtocolFuzz } from "./protocol-fuzz.mjs";

function escapeLiteral(value) { return String(value??"").toLocaleLowerCase(); }
const actorUsername = syntheticUsername;
function bridgeValue(response,marker,username) {
  const lines=String(response||"").split(/\r?\n/);
  const line=lines.find(value=>value.includes("MSQA|"+marker+"|"+username+"|"));
  if(!line) throw new Error("Bukkit QA bridge did not return "+marker+" for "+username+": "+String(response));
  return line.trim().split("|").slice(3).join("|");
}

export function createMinecraftScenarioAdapter({server,actors,manifest}) {
  const profiles=new Map((manifest?.execution?.actors||[]).map(profile=>[profile.id,profile]));
  const actor=id=>{
    if(id==="console") return server;
    const value=actors.get(id);
    if(!value) throw new Error("Unknown scenario actor: "+id);
    return value;
  };
  const observations=new Map();
  const consoleEvents=[];
  let activeScenarioId=null;

  return {
    async prepare(scenario,context) {
      const starts=new Map();
      const droppedStarts=new Map();
      for(const [id,value] of actors) {
        starts.set(id,value.sequence||value.snapshot().at(-1)?.sequence||0);
        droppedStarts.set(id,value.eventsDropped||0);
      }
      const consoleOffset=server.logFile&&fs.existsSync(server.logFile)?fs.statSync(server.logFile).size:0;
      activeScenarioId=scenario.id;
      observations.set(scenario.id,{startedAt:Date.now(),starts,droppedStarts,
        consoleStart:String(server.logText||""),consoleOffset,consoleEventStart:consoleEvents.length});
      if(context?.beforeScenario) await context.beforeScenario(scenario);
    },
    async execute(step,context={}) {
      if(context.signal?.aborted) throw context.signal.reason||new Error("Scenario was cancelled.");
      const signal=context.signal;
      const target=actor(step.actor);
      switch(step.action) {
        case "console-command": { const response=String(await server.command(step.command)); consoleEvents.push({scenarioId:activeScenarioId,recipientId:"server-console",recipientRole:"console",channel:"console",text:response}); return response; }
        case "player-command": return await target.command(step.command,step.waitMs??500,signal);
        case "player-chat": return await target.chat(step.message,step.waitMs??350,signal);
        case "fuzz-command": {
          const template=String(step.template||"");
          if(!template.startsWith("/")||template.split("{input}").length!==2)
            throw new Error("fuzz-command requires exactly one {input} placeholder in a slash command.");
          const maxPayloadLength=Number(step.maxPayloadLength??180);
          if(template.length-7+maxPayloadLength>256)
            throw new Error("fuzz-command template plus payload exceeds Minecraft chat command length.");
          const payloads=generateFuzzInputs({
            iterations:step.iterations??32,seed:step.seed??"minesource-fuzz-v1",
            maxPayloadLength
          });
          const failures=[];
          let sent=0;
          const startSequence=target.sequence;
          for(let index=0;index<payloads.length;index++) {
            const command=template.replace("{input}",payloads[index]);
            try {
              await target.command(command,Math.max(0,Math.min(1000,Number(step.waitMs??40))),signal);
              sent++;
            } catch(error) {
              failures.push({index,error:String(error?.message||error)});
              break;
            }
            if(!target.connected) {
              failures.push({index,error:"Synthetic player disconnected during fuzz execution."});
              break;
            }
            const baseline=observations.get(activeScenarioId);
            let newLog="";
            if(server.logFile&&fs.existsSync(server.logFile)) {
              const bytes=fs.readFileSync(server.logFile);
              newLog=bytes.subarray(baseline?.consoleOffset??bytes.length).toString("utf8");
            } else newLog=String(server.logText||"").slice((baseline?.consoleStart||"").length);
            const errorLine=newLog.split(/\r?\n/).find(line=>/\bERROR\b|Exception in server tick loop|NoClassDefFoundError|OutOfMemoryError|StackOverflowError|Unhandled exception/i.test(line));
            if(errorLine) {
              failures.push({index,error:"Server emitted an error/exception during fuzz execution.",
                errorLineSha256:crypto.createHash("sha256").update(errorLine).digest("hex")});
              break;
            }
            if(server.process&&(server.process.exitCode!==null||server.process.signalCode!==null)) {
              failures.push({index,error:"Ephemeral Minecraft server exited during fuzz execution."});
              break;
            }
          }
          return {
            payloadCount:payloads.length,sent,failed:failures.length,
            seed:String(step.seed??"minesource-fuzz-v1"),
            templateSha256:crypto.createHash("sha256").update(template).digest("hex"),
            payloadCorpusSha256:crypto.createHash("sha256").update(JSON.stringify(payloads)).digest("hex"),
            eventCount:Math.max(0,target.sequence-startSequence),
            passed:failures.length===0&&sent===payloads.length,
            failures
          };
        }
        case "gui-crawl": return await crawlMinecraftGui(target,step,{signal});
        case "protocol-fuzz": return await runLocalProtocolFuzz(server,step,{signal});
        case "persistence-lock": {
          if(step.actor!=="console") throw new Error("persistence-lock is restricted to the server console.");
          const response=String(await server.command("msqa db-lock "+step.lockId+" "+step.databasePath));
          if(!response.includes("MSQA|DB_LOCK|"+step.lockId+"|ACQUIRED"))
            throw new Error("SQLite lock injection failed: "+response);
          return {locked:true,lockId:step.lockId};
        }
        case "click-slot": return await target.clickSlot(step.slot,step.button??0,step.mode??0,signal);
        case "close-window": return {closed:await target.closeWindow(signal)};
        case "wait":
          await delay(Math.max(0,Math.min(60000,Number(step.durationMs??250))),undefined,signal?{signal}:undefined);
          return {waitedMs:Number(step.durationMs??250)};
        case "disconnect":
          await target.disconnect();
          return {connected:false};
        case "reconnect":
          await target.connect(step.timeoutMs??45000,signal);
          return {connected:true};
        default: throw new Error("Unsupported scenario action: "+step.action);
      }
    },
    async assert(assertion,scenario) {
      const [kind,actorId,...args]=String(assertion).split(":");
      const baseline=observations.get(scenario.id);
      if(kind==="message-policy") {
        const policyId=[actorId,...args].join(":");
        const policy=(manifest?.messagePolicies||[]).find(x=>x.id===policyId);
        if(!policy) throw new Error("Unknown message policy: "+policyId);
        const scopeProfile=profiles.get(policy.scopeActor);
        let scopeWorld=null;
        if(policy.visibility==="public-world") {
          if(!scopeProfile) throw new Error(policy.id+" scopeActor does not exist.");
          const response=await server.command("msqa world "+actorUsername(scopeProfile.id));
          scopeWorld=bridgeValue(response,"WORLD",actorUsername(scopeProfile.id));
        }

        const events=[];
        for(const [id,client] of actors) {
          const droppedBefore=baseline?.droppedStarts.get(id)??0;
          if((client.eventsDropped||0)>droppedBefore)
            throw new Error("Synthetic client event buffer overflowed for actor "+id+"; message routing cannot be proven.");
          const profile=profiles.get(id);
          if(!profile||!client.connected) continue;
          const start=baseline?.starts.get(id)??0;
          let recipientRole=profile.role;
          if(policy.visibility==="public-global") recipientRole="online-player";
          else if(policy.visibility==="public-world") {
            const response=await server.command("msqa world "+actorUsername(id));
            const actualWorld=bridgeValue(response,"WORLD",actorUsername(id));
            recipientRole=actualWorld===scopeWorld?"same-world":"other-world";
          } else if(policy.visibility==="public-permission") {
            const response=await server.command("msqa check "+actorUsername(id)+" "+policy.permission);
            const granted=bridgeValue(response,"CHECK",actorUsername(id)).split("|").at(-1).toLowerCase();
            if(granted!=="true"&&granted!=="false") throw new Error("Invalid permission bridge response for "+id+": "+granted);
            recipientRole=granted==="true"?"permission-holder":"bystander";
          }
          for(const item of client.snapshot().filter(e=>e.sequence>start))
            events.push({...item,recipientId:id,recipientRole});
        }
        let freshLog="";
        if(server.logFile&&fs.existsSync(server.logFile)) {
          const bytes=fs.readFileSync(server.logFile);
          freshLog=bytes.subarray(baseline?.consoleOffset??bytes.length).toString("utf8");
        } else {
          const startLog=baseline?.consoleStart||"";
          freshLog=String(server.logText||"").slice(startLog.length);
        }
        for(const event of consoleEvents.slice(baseline?.consoleEventStart??consoleEvents.length)) {
          if(event.scenarioId===scenario.id) events.push(event);
        }
        for(const line of freshLog.split(/\r?\n/)) if(line)
          events.push({recipientId:"server-process-log",recipientRole:"console",channel:"log",text:line});
        return evaluateMessageDelivery(policy,events);
      }
      if(kind==="message-received"||kind==="message-not-received") {
        const target=actor(actorId);
        if(target===server) throw new Error("Message assertions target player actors; use console-log assertions for console output.");
        const droppedBefore=baseline?.droppedStarts.get(actorId)??0;
        if((target.eventsDropped||0)>droppedBefore)
          throw new Error("Synthetic client event buffer overflowed for actor "+actorId+"; message delivery cannot be proven.");
        const needle=escapeLiteral(args.join(":"));
        const start=baseline?.starts.get(actorId)??0;
        const matched=target.snapshot().some(e=>e.sequence>start&&escapeLiteral(e.text).includes(needle));
        return kind==="message-received"?matched:!matched;
      }
      if(kind==="console-log-contains"||kind==="console-log-not-contains") {
        const needle=escapeLiteral([actorId,...args].join(":"));
        let freshLog="";
        if(server.logFile&&fs.existsSync(server.logFile)) {
          const bytes=fs.readFileSync(server.logFile);
          freshLog=bytes.subarray(baseline?.consoleOffset??bytes.length).toString("utf8");
        } else freshLog=String(server.logText||"").slice((baseline?.consoleStart||"").length);
        const matched=escapeLiteral(freshLog).includes(needle);
        return kind==="console-log-contains"?matched:!matched;
      }
      if(kind==="window-title-contains") {
        const target=actor(actorId);
        return escapeLiteral(target.getWindow()?.title).includes(escapeLiteral(args.join(":")));
      }
      if(kind==="window-open") return actor(actorId).getWindow()!==null;
      if(kind==="window-closed") return actor(actorId).getWindow()===null;
      if(kind==="window-slot-empty") {
        const target=actor(actorId);
        const window=target.getWindow();
        if(!window) return false;
        const slot=Number(args[0]);
        const item=window.slots?.find(value=>value.slot===slot);
        return !item;
      }
      if(kind==="window-slot-item") {
        const target=actor(actorId);
        const slot=Number(args[0]);
        const expected=escapeLiteral(args.slice(1).join(":"));
        const item=target.getWindow()?.slots?.find(value=>value.slot===slot);
        return Boolean(item&&escapeLiteral(item.name)===expected);
      }
      if(kind==="window-slot-name-contains") {
        const target=actor(actorId);
        const slot=Number(args[0]);
        const expected=escapeLiteral(args.slice(1).join(":"));
        const item=target.getWindow()?.slots?.find(value=>value.slot===slot);
        return Boolean(item&&escapeLiteral(item.displayName||item.customName||"").includes(expected));
      }
      if(kind==="window-slot-count") {
        const target=actor(actorId);
        const slot=Number(args[0]);
        const expected=Number(args[1]);
        const item=target.getWindow()?.slots?.find(value=>value.slot===slot);
        return item?.count===expected;
      }
      if(kind==="actor-connected") return actor(actorId).connected===true;
      if(kind==="actor-disconnected") return actor(actorId).connected===false;
      if(kind==="scenario-precondition") return true;
      throw new Error("Unsupported assertion type: "+kind+" for "+scenario.id);
    },
    async cleanup(action,scenario,context) {
      const [kind,value]=String(action).split(":");
      if(kind==="disconnect-actor") await actor(value).disconnect();
      else if(kind==="console-command") await server.command(value);
      else if(kind==="persistence-unlock") {
        if(!/^[A-Za-z0-9_-]{1,48}$/.test(value)) throw new Error("Invalid persistence lock ID in cleanup.");
        const response=String(await server.command("msqa db-unlock "+value));
        if(!response.includes("MSQA|DB_UNLOCK|"+value+"|true"))
          throw new Error("SQLite lock cleanup failed: "+response);
      }
      else if(kind==="callback"&&context?.cleanup) await context.cleanup(value,scenario);
      else throw new Error("Unsupported cleanup action: "+action);
    }
  };
}