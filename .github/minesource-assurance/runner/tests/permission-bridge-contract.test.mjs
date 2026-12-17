import test from "node:test";
import assert from "node:assert/strict";
import fs from "node:fs";
import path from "node:path";
import { fileURLToPath } from "node:url";

const root=path.resolve(path.dirname(fileURLToPath(import.meta.url)),"../adapters/minecraft/permission-bridge");
test("QA bridge is isolated and has no network listener",()=>{
  const source=fs.readFileSync(path.join(root,"src/main/java/dev/minesource/qa/PermissionBridgePlugin.java"),"utf8");
  assert.match(source,/sender\.equals\(Bukkit\.getConsoleSender\(\)\)/);
  assert.doesNotMatch(source,/ServerSocket|HttpServer|SocketChannel/);
});
test("QA bridge can observe actual Bukkit permissions and worlds",()=>{
  const source=fs.readFileSync(path.join(root,"src/main/java/dev/minesource/qa/PermissionBridgePlugin.java"),"utf8");
  assert.match(source,/player\.hasPermission\(args\[2\]\)/);
  assert.match(source,/player\.getWorld\(\)/);
});
test("bridge plugin descriptor registers only the QA bridge command",()=>{
  const descriptor=fs.readFileSync(path.join(root,"src/main/resources/plugin.yml"),"utf8");
  assert.match(descriptor,/name: MineSourceQABridge/);
  assert.match(descriptor,/default: op/);
});
test("bridge preserves effective permission profiles across quit and rejoin",()=>{
  const source=fs.readFileSync(path.join(root,"src/main/java/dev/minesource/qa/PermissionBridgePlugin.java"),"utf8");
  assert.match(source,/implements Listener/);
  assert.match(source,/Map<UUID, Map<String, Boolean>> permissionProfiles/);
  assert.match(source,/onPlayerQuit\(PlayerQuitEvent event\)/);
  assert.match(source,/attachments\.remove\(id\)/);
  assert.match(source,/onPlayerJoin\(PlayerJoinEvent event\)/);
  assert.match(source,/permissionProfiles\.get\(id\)/);
  assert.match(source,/attachment\.setPermission\(entry\.getKey\(\), entry\.getValue\(\)\)/);
  assert.match(source,/permissionProfiles\.computeIfAbsent/);
});
test("bridge cancels its tick monitor and clears transient permission state on disable",()=>{
  const source=fs.readFileSync(path.join(root,"src/main/java/dev/minesource/qa/PermissionBridgePlugin.java"),"utf8");
  assert.match(source,/tickMonitor\.cancel\(\)/);
  assert.match(source,/attachments\.clear\(\)/);
  assert.match(source,/permissionProfiles\.clear\(\)/);
});
