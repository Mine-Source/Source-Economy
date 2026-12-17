import { setTimeout as delay } from "node:timers/promises";

export const MAX_CLIENT_EVENT_TEXT_BYTES=1024;
export const MAX_TOTAL_CLIENT_EVENTS=20000;

export class SyntheticMinecraftClient {
  constructor({host="127.0.0.1",port,username,version=false,role="player",maxEvents=20000}) {
    if(!port||!username) throw new Error("Synthetic client requires port and username.");
    if(!Number.isInteger(maxEvents)||maxEvents<100||maxEvents>100000)
      throw new Error("Synthetic event buffer must be between 100 and 100000 events.");
    this.options={host,port,username,version,role,maxEvents};
    this.bot=null;
    this.events=[];
    this.connected=false;
    this.sequence=0;
    this.eventsDropped=0;
    this.eventsTextTruncated=0;
  }

  recordEvent(channel,text,extra={}) {
    const originalText=String(text??"");
    const originalTextBytes=Buffer.byteLength(originalText,"utf8");
    let boundedText=originalText;
    const textTruncated=originalTextBytes>MAX_CLIENT_EVENT_TEXT_BYTES;
    if(textTruncated) {
      let bytes=0;
      boundedText="";
      for(const character of originalText) {
        const characterBytes=Buffer.byteLength(character,"utf8");
        if(bytes+characterBytes>MAX_CLIENT_EVENT_TEXT_BYTES) break;
        boundedText+=character;
        bytes+=characterBytes;
      }
      this.eventsTextTruncated++;
    }
    const safeExtra={};
    if(typeof extra?.action==="string") safeExtra.action=extra.action.slice(0,32);
    if(Number.isSafeInteger(extra?.entityId)) safeExtra.entityId=extra.entityId;
    const event={
      ...safeExtra,
      sequence:++this.sequence,
      at:Date.now(),
      actor:this.options.username,
      role:this.options.role,
      channel,
      text:boundedText,
      ...(textTruncated?{textTruncated:true,originalTextBytes}:{})
    };
    this.events.push(event);
    const overflow=this.events.length-this.options.maxEvents;
    if(overflow>0) {
      this.events.splice(0,overflow);
      this.eventsDropped+=overflow;
    }
    return event;
  }

  throwIfAborted(signal) {
    if(signal?.aborted) throw signal.reason||new Error("Synthetic client action was aborted.");
  }

  async connect(timeoutMs=45000,signal) {
    this.throwIfAborted(signal);
    if(this.connected) return this;
    const {default:mineflayer}=await import("mineflayer");
    this.throwIfAborted(signal);
    const bot=mineflayer.createBot({
      host:this.options.host,
      port:this.options.port,
      username:this.options.username,
      auth:"offline",
      version:this.options.version,
      hideErrors:false
    });
    this.bot=bot;
    const record=(channel,text,extra={})=>this.recordEvent(channel,text,extra);
    bot.on("messagestr",message=>record("chat",message));
    bot.on("actionBar",message=>record("actionbar",message?.toString?.()??message));
    bot.on("title",title=>record("title",title));
    bot.on("bossBarCreated",bar=>record("bossbar",bar?.title?.toString?.()??bar?.title??"",{
      action:"created",entityId:bar?.entityId??null
    }));
    bot.on("bossBarUpdated",bar=>record("bossbar",bar?.title?.toString?.()??bar?.title??"",{
      action:"updated",entityId:bar?.entityId??null
    }));
    bot.on("bossBarDeleted",bar=>record("bossbar",bar?.title?.toString?.()??bar?.title??"",{
      action:"deleted",entityId:bar?.entityId??null
    }));
    bot.on("kicked",reason=>record("kick",reason));
    bot.on("end",reason=>{
      this.connected=false;
      record("disconnect",reason);
    });
    bot.on("error",error=>record("client-error",error?.message||error));

    const timeoutController=new AbortController();
    let rejectSpawn=null;
    const outerAbort=()=>{
      const reason=signal?.reason||new Error("Synthetic player connection aborted.");
      timeoutController.abort();
      try { bot.quit("QA scenario aborted"); } catch {}
      rejectSpawn?.(reason);
    };
    signal?.addEventListener("abort",outerAbort,{once:true});
    try {
      return await Promise.race([
        new Promise((resolve,reject)=>{
          rejectSpawn=reject;
          bot.once("spawn",()=>{
            this.connected=true;
            record("lifecycle","spawn");
            resolve(this);
          });
          bot.once("kicked",reason=>reject(new Error(this.options.username+" kicked: "+String(reason))));
          bot.once("error",reject);
          if(signal?.aborted) outerAbort();
        }),
        delay(timeoutMs,undefined,{signal:timeoutController.signal}).then(()=>{
          try { bot.quit("spawn timeout"); } catch {}
          throw new Error(this.options.username+" spawn timeout");
        })
      ]);
    } catch(error) {
      this.connected=false;
      try { bot.quit("QA connection failed"); } catch {}
      if(this.bot===bot) this.bot=null;
      throw error;
    } finally {
      timeoutController.abort();
      signal?.removeEventListener("abort",outerAbort);
    }
  }

  snapshot() {
    return this.events.slice();
  }

  async command(command,waitMs=500,signal) {
    this.throwIfAborted(signal);
    if(!this.connected||!this.bot) throw new Error("Actor "+this.options.username+" is disconnected.");
    const before=this.sequence;
    this.bot.chat(String(command).startsWith("/")?String(command):"/"+String(command));
    if(waitMs>0) await delay(Math.max(0,waitMs),undefined,signal?{signal}:undefined);
    this.throwIfAborted(signal);
    return this.events.filter(event=>event.sequence>before);
  }

  async chat(message,waitMs=350,signal) {
    this.throwIfAborted(signal);
    if(!this.connected||!this.bot) throw new Error("Actor "+this.options.username+" is disconnected.");
    const before=this.sequence;
    this.bot.chat(String(message));
    if(waitMs>0) await delay(Math.max(0,waitMs),undefined,signal?{signal}:undefined);
    this.throwIfAborted(signal);
    return this.events.filter(event=>event.sequence>before);
  }

  getWindow() {
    if(!this.bot?.currentWindow) return null;
    const window=this.bot.currentWindow;
    return {
      id:window.id,
      title:String(window.title||""),
      type:window.type,
      slots:(window.slots||[]).map((item,slot)=>item?{
        slot,name:item.name,count:item.count,type:item.type,metadata:item.metadata,displayName:item.displayName,customName:item.customName,nbt:item.nbt??null
      }:null)
    };
  }

  async clickSlot(slot,button=0,mode=0,signal) {
    this.throwIfAborted(signal);
    if(!this.connected||!this.bot?.currentWindow)
      throw new Error("No active inventory window for "+this.options.username);
    const before=this.sequence;
    await this.bot.clickWindow(Number(slot),Number(button),Number(mode));
    this.throwIfAborted(signal);
    if(!signal?.aborted) await delay(300,undefined,signal?{signal}:undefined);
    this.throwIfAborted(signal);
    return {events:this.events.filter(event=>event.sequence>before),window:this.getWindow()};
  }

  async closeWindow(signal) {
    this.throwIfAborted(signal);
    if(!this.connected||!this.bot?.currentWindow) return false;
    this.bot.closeWindow(this.bot.currentWindow);
    await delay(150,undefined,signal?{signal}:undefined);
    this.throwIfAborted(signal);
    return this.bot.currentWindow===null;
  }

  async disconnect(reason="QA scenario disconnect") {
    if(!this.bot) return;
    try { this.bot.quit(reason); } catch {}
    await delay(200);
    this.connected=false;
    this.bot=null;
  }
}
