import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import net from "node:net";
import crypto from "node:crypto";
import { spawn } from "node:child_process";
import { setTimeout as delay } from "node:timers/promises";

function sha256(file) { return crypto.createHash("sha256").update(fs.readFileSync(file)).digest("hex"); }
const MAX_SERVER_LOG_BYTES=64*1024*1024;
export function appendServerLog(server,chunk,maxBytes=MAX_SERVER_LOG_BYTES) {
  const bytes=Buffer.isBuffer(chunk)?chunk:Buffer.from(String(chunk));
  server.logText=(server.logText+bytes.toString("utf8")).slice(-8*1024*1024);
  if(!server.logStream||server.logWriteError||server.logBytes>=maxBytes) {
    if(server.logBytes>=maxBytes) server.logTruncated=true;
    return;
  }
  const bounded=bytes.subarray(0,Math.max(0,maxBytes-server.logBytes));
  if(bounded.length) {
    try {
      server.logStream.write(bounded);
      server.logBytes+=bounded.length;
    } catch(error) {
      server.logWriteError=String(error?.message||error);
    }
  }
  if(bounded.length<bytes.length) server.logTruncated=true;
}
export async function reserveLocalPorts(count=2) {
  if(!Number.isInteger(count)||count<1||count>16) throw new Error("Port reservation count must be between 1 and 16.");
  const servers=[];
  try {
    for(let index=0;index<count;index++) {
      const server=net.createServer();
      await new Promise((resolve,reject)=>{
        server.once("error",reject);
        server.listen(0,"127.0.0.1",resolve);
      });
      servers.push(server);
    }
    const ports=servers.map(server=>server.address().port);
    if(new Set(ports).size!==ports.length) throw new Error("OS returned a duplicate ephemeral port.");
    return ports;
  } finally {
    await Promise.all(servers.map(server=>new Promise(resolve=>{
      if(!server.listening) return resolve();
      server.close(()=>resolve());
    })));
  }
}

function waitFor(predicate,timeoutMs,description,pollMs=250) {
  return (async()=>{
    const end=Date.now()+timeoutMs;
    while(Date.now()<end) {
      const value=await predicate();
      if(value) return value;
      await delay(pollMs);
    }
    throw new Error("Timed out waiting for "+description);
  })();
}

export class EphemeralMinecraftServer {
  constructor(options) {
    this.options=options; this.process=null; this.rcon=null; this.logFile=null;
    this.logStream=null; this.logText=""; this.directory=null; this.stopping=false; this.processError=null;
    this.processSpawned=false; this.processClosed=false;
    this.logBytes=0; this.logTruncated=false; this.logWriteError=null;
  }

  async start() {
    try {
      return await this.startInternal();
    } catch(error) {
      try {
        await this.cleanup();
      } catch(cleanupError) {
        error.message=String(error.message||error)+"; startup cleanup failed: "+String(cleanupError?.message||cleanupError);
      }
      throw error;
    }
  }

  async startInternal() {
    const {platform,serverJar,pluginJar,pluginName,java="java",startupTimeoutSeconds=180,javaArgs=[],supportPluginJars=[],supportPluginNames=[]}=this.options;
    // The runtime binds server.properties to loopback only; expose the same
    // verified target to protocol fuzzing and other local-only adapters.
    this.options.host="127.0.0.1";
    if(!["Paper","Spigot","Purpur"].includes(platform)) throw new Error("Unsupported Bukkit server platform: "+platform);
    if(!fs.existsSync(serverJar)) throw new Error(platform+" server JAR missing: "+serverJar);
    if(!fs.existsSync(pluginJar)) throw new Error("Plugin JAR missing: "+pluginJar);
    const expected=String(this.options.serverJarSha256||"").toLowerCase();
    const actual=sha256(serverJar);
    if(!/^[a-f0-9]{64}$/.test(expected)) throw new Error(platform+" server SHA-256 must be pinned.");
    if(expected!==actual) throw new Error(platform+" server SHA-256 mismatch: expected "+expected+", got "+actual);

    this.directory=fs.mkdtempSync(path.join(os.tmpdir(),"minesource-"+platform.toLowerCase()+"-"));
    const pluginsDir=path.join(this.directory,"plugins");
    fs.mkdirSync(pluginsDir,{recursive:true});
    const serverName=platform.toLowerCase()+".jar";
    fs.copyFileSync(serverJar,path.join(this.directory,serverName));
    fs.copyFileSync(pluginJar,path.join(pluginsDir,path.basename(pluginJar)));
    const seenNames=new Set([path.basename(pluginJar).toLowerCase()]);
    for(const supportJar of supportPluginJars) {
      if(!fs.existsSync(supportJar)) throw new Error("Support plugin JAR missing: "+supportJar);
      const name=path.basename(supportJar);
      if(seenNames.has(name.toLowerCase())) throw new Error("Duplicate plugin filename in isolated server: "+name);
      seenNames.add(name.toLowerCase());
      fs.copyFileSync(supportJar,path.join(pluginsDir,name));
    }
    const [port,rconPort]=await reserveLocalPorts(2);
    this.options.port=port; this.options.rconPort=rconPort;
    this.options.rconPassword=crypto.randomBytes(24).toString("hex");
    fs.writeFileSync(path.join(this.directory,"eula.txt"),"eula=true\n");
    fs.writeFileSync(path.join(this.directory,"server.properties"),[
      "server-ip=127.0.0.1","server-port="+port,"online-mode=false","max-players="+Math.max(20,Number(this.options.maxPlayers||64)),
      "view-distance=4","simulation-distance=4","spawn-protection=0","difficulty=peaceful",
      "gamemode=creative","level-type=minecraft:flat","generate-structures=false",
      "enable-rcon=true","rcon.port="+rconPort,"rcon.ip=127.0.0.1",
      "rcon.password="+this.options.rconPassword,"broadcast-rcon-to-ops=false","sync-chunk-writes=true",""
    ].join("\n"));
    this.logFile=path.join(this.directory,"server.log");
    this.logStream=fs.createWriteStream(this.logFile,{flags:"a"});
    this.logStream.on("error",error=>{ this.logWriteError=String(error?.message||error); });
    const args=[...javaArgs,"-Xms512M","-Xmx2G","-XX:+UseG1GC",
      "-XX:StartFlightRecording=filename="+path.join(this.directory,"server.jfr")+",settings=profile,dumponexit=true,maxsize=128m",
      "-jar",serverName,"--nogui"];
    this.process=spawn(java,args,{cwd:this.directory,stdio:["ignore","pipe","pipe"],windowsHide:true});
    const append=chunk=>appendServerLog(this,chunk);
    this.process.stdout.on("data",append);
    this.process.stderr.on("data",append);
    this.process.once("spawn",()=>{ this.processSpawned=true; });
    this.process.once("close",()=>{ this.processClosed=true; });
    this.process.on("error",error=>{ this.processError=error; append("\nQA_PROCESS_ERROR "+(error.stack||error)+"\n"); });
    await waitFor(()=>{
      if(this.processError) throw new Error(platform+" process failed to start: "+this.processError.message);
      if(this.process.exitCode!==null||this.process.signalCode!==null) throw new Error(platform+" exited during startup.\n"+this.logText.slice(-12000));
      const names=[pluginName,...supportPluginNames].filter(Boolean).map(name=>"enabling "+String(name).toLowerCase());
      const lowerLog=this.logText.toLowerCase();
      return this.logText.includes("Done (")&&names.every(name=>lowerLog.includes(name));
    },startupTimeoutSeconds*1000,platform+" server and "+pluginName+" enable");
    if(/Error occurred while enabling|Could not load.*plugin|NoClassDefFoundError|Exception in server tick loop|OutOfMemoryError/i.test(this.logText))
      throw new Error(platform+" startup log contains fatal errors.\n"+this.logText.slice(-12000));
    await waitFor(async()=>{try { await this.connectRcon(); return true; } catch { return false; }},
      30000,platform+" RCON");
    return {platform,directory:this.directory,port,rconPort,serverJarSha256:actual,pluginJarSha256:sha256(pluginJar)};
  }

  async connectRcon() {
    if(this.rcon) return this.rcon;
    const {Rcon}=await import("rcon-client");
    this.rcon=await Rcon.connect({host:"127.0.0.1",port:this.options.rconPort,password:this.options.rconPassword});
    return this.rcon;
  }
  async command(command) {
    if(!this.rcon) await this.connectRcon();
    return await this.rcon.send(String(command));
  }
  stop(timeoutMs=20000) {
    if(!this.stopPromise) this.stopPromise=this.stopInternal(timeoutMs);
    return this.stopPromise;
  }

  async stopInternal(timeoutMs=20000) {
    this.stopping=true;
    const proc=this.process;
    let forcedKill=false;
    let shutdownError=null;
    try {
      if(this.rcon && proc && proc.exitCode===null && proc.signalCode===null)
        await this.rcon.send("stop");
    } catch(error) {
      shutdownError=String(error?.message||error);
    }

    const alive=()=>Boolean(proc && this.processSpawned && !this.processClosed && proc.exitCode===null && proc.signalCode===null);
    const waitExit=async ms=>{
      if(!alive()) return;
      const controller=new AbortController();
      try {
        await Promise.race([
          new Promise(resolve=>{
            if(this.processClosed||proc.exitCode!==null||proc.signalCode!==null) return resolve();
            proc.once("exit",resolve);
            proc.once("close",resolve);
          }),
          delay(ms,undefined,{signal:controller.signal})
        ]);
      } catch {} finally { controller.abort(); }
    };

    if(alive()) {
      await waitExit(timeoutMs);
      if(alive()) {
        forcedKill=true;
        try { proc.kill("SIGTERM"); } catch(error) { shutdownError=shutdownError||String(error?.message||error); }
        await waitExit(5000);
      }
      if(alive()) {
        try { proc.kill("SIGKILL"); } catch(error) { shutdownError=shutdownError||String(error?.message||error); }
        await waitExit(3000);
      }
    }

    try { if(this.rcon) await this.rcon.end(); } catch(error) {
      shutdownError=shutdownError||String(error?.message||error);
    }
    this.rcon=null;
    if(this.logStream) await new Promise(resolve=>this.logStream.end(error=>{
      if(error) this.logWriteError=String(error?.message||error);
      resolve();
    }));

    this.stopResult={
      graceful:!forcedKill && !shutdownError && (!proc || proc.exitCode===0),
      forcedKill,
      alive:alive(),
      exitCode:proc?.exitCode??null,
      signal:proc?.signalCode??null,
      shutdownError,
      logFile:this.logFile,
      log:this.logText,
      logBytes:this.logBytes,
      logTruncated:this.logTruncated,
      logWriteError:this.logWriteError
    };
    if(this.stopResult.alive)
      throw new Error("Ephemeral "+this.options.platform+" server could not be terminated after SIGKILL.");
    return this.stopResult;
  }
  async cleanup() {
    const result=await this.stop();
    if(result?.alive) throw new Error("Refusing to remove an active server workspace: "+this.directory);
    if(this.directory) fs.rmSync(this.directory,{recursive:true,force:true});
    this.directory=null;
  }
}
export {sha256 as fileSha256};