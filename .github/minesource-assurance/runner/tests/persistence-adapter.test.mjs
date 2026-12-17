import test from "node:test";
import assert from "node:assert/strict";
import { createMinecraftScenarioAdapter } from "../adapters/minecraft/scenario-adapter.mjs";

test("persistence lock action acquires a sandbox SQLite lock through the console", async () => {
  const commands = [];
  const server = {
    logText: "",
    command: async command => {
      commands.push(command);
      return "MSQA|DB_LOCK|qa-lock|ACQUIRED";
    }
  };
  const adapter = createMinecraftScenarioAdapter({
    server, actors: new Map(), manifest: { execution: { actors: [] }, messagePolicies: [] }
  });
  const result = await adapter.execute({
    actor: "console", action: "persistence-lock", lockId: "qa-lock",
    databasePath: "plugins/TestPlugin/data.db"
  });
  assert.deepEqual(result, { locked: true, lockId: "qa-lock" });
  assert.deepEqual(commands, ["msqa db-lock qa-lock plugins/TestPlugin/data.db"]);
});

test("persistence cleanup must release the lock and fails closed when release is not confirmed", async () => {
  const server = { logText: "", command: async () => "MSQA|DB_UNLOCK|qa-lock|false" };
  const adapter = createMinecraftScenarioAdapter({
    server, actors: new Map(), manifest: { execution: { actors: [] }, messagePolicies: [] }
  });
  await assert.rejects(
    () => adapter.cleanup("persistence-unlock:qa-lock", { id: "db-lock" }, {}),
    /SQLite lock cleanup failed/
  );
});
