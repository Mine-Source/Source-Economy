import test from "node:test";
import assert from "node:assert/strict";
import { crawlMinecraftGui, guiStateFingerprint } from "../adapters/minecraft/gui-crawler.mjs";

function fixture() {
  let current = null;
  const pages = {
    main: { title: "Main", type: "chest", slots: [
      { slot: 0, name: "compass", displayName: "Warps" },
      { slot: 1, name: "stone", displayName: "Decoration" }
    ] },
    warps: { title: "Warps", type: "chest", slots: [
      { slot: 4, name: "arrow", displayName: "Back" },
      { slot: 8, name: "barrier", displayName: "Close" }
    ] }
  };
  const client = {
    connected: true,
    command: async command => {
      assert.equal(command, "/menu");
      current = structuredClone(pages.main);
    },
    getWindow: () => current,
    closeWindow: async () => { current = null; return true; },
    clickSlot: async slot => {
      if (current?.title === "Main" && slot === 0) current = structuredClone(pages.warps);
      else if (current?.title === "Warps" && slot === 4) current = structuredClone(pages.main);
      else if (current?.title === "Warps" && slot === 8) current = null;
      else throw new Error("unexpected click " + slot);
    }
  };
  return client;
}

test("GUI crawler discovers allowlisted navigation and terminal buttons", async () => {
  const result = await crawlMinecraftGui(fixture(), {
    rootCommand: "/menu",
    readOnlyNavigationOnly: true,
    allowedItemNames: ["compass", "arrow", "barrier"],
    maxStates: 10,
    maxDepth: 5,
    maxClicks: 20,
    waitMs: 50
  });
  assert.equal(result.passed, true);
  assert.equal(result.states.length, 2);
  assert.equal(result.transitions.length, 3);
  assert.equal(result.errors.length, 0);
  assert.equal(result.truncated, false);
});

test("GUI crawler refuses to click without explicit read-only acknowledgement", async () => {
  await assert.rejects(() => crawlMinecraftGui(fixture(), {
    rootCommand: "/menu", allowedItemNames: ["compass"]
  }), /readOnlyNavigationOnly/);
});

test("GUI crawler refuses to operate without an item allowlist", async () => {
  await assert.rejects(() => crawlMinecraftGui(fixture(), {
    rootCommand: "/menu", readOnlyNavigationOnly: true
  }), /allowlist/);
});

test("GUI crawler flags incomplete traversal when the depth cap is reached", async () => {
  const result = await crawlMinecraftGui(fixture(), {
    rootCommand: "/menu",
    readOnlyNavigationOnly: true,
    allowedItemNames: ["compass", "arrow"],
    maxStates: 10,
    maxDepth: 0,
    maxClicks: 10,
    waitMs: 50
  });
  assert.equal(result.passed, false);
  assert.equal(result.truncated, true);
});

test("GUI state fingerprint ignores volatile item counts", () => {
  const one = guiStateFingerprint({ title: "Menu", slots: [{ slot: 1, name: "paper", count: 1 }] });
  const two = guiStateFingerprint({ title: " MENU ", slots: [{ slot: 1, name: "PAPER", count: 64 }] });
  assert.equal(one, two);
});

test("GUI state fingerprint detects changed item type and action NBT", () => {
  const original = { slot: 1, name: "paper", type: 339, metadata: 0,
    nbt: { value: { display: { value: { Name: { value: "Open" } } } } } };
  const changedType = { ...original, type: 340 };
  const changedAction = { ...original, nbt: { value: { display: { value: { Name: { value: "Delete" } } } } } };
  assert.notEqual(guiStateFingerprint({ title: "Menu", slots: [original] }),
    guiStateFingerprint({ title: "Menu", slots: [changedType] }));
  assert.notEqual(guiStateFingerprint({ title: "Menu", slots: [original] }),
    guiStateFingerprint({ title: "Menu", slots: [changedAction] }));
});

test("GUI item fingerprint is stable across NBT key order and ignores stack count", () => {
  const one = { slot: 1, name: "paper", type: 339, count: 1, nbt: { a: 1, b: { c: 2 } } };
  const two = { slot: 1, name: "PAPER", type: 339, count: 64, nbt: { b: { c: 2 }, a: 1 } };
  assert.equal(guiStateFingerprint({ title: "Menu", slots: [one] }),
    guiStateFingerprint({ title: " MENU ", slots: [two] }));
});

test("GUI item fingerprint preserves prototype-like NBT keys", () => {
  const first = { slot: 1, name: "paper", nbt: JSON.parse('{"__proto__":{"action":"open"}}') };
  const second = { slot: 1, name: "paper", nbt: JSON.parse('{"__proto__":{"action":"delete"}}') };
  assert.notEqual(guiStateFingerprint({ title: "Menu", slots: [first] }),
    guiStateFingerprint({ title: "Menu", slots: [second] }));
});

test("GUI crawler applies maxClicks to path replay clicks as well as discovery clicks", async () => {
  let calls = 0;
  const client = fixture();
  const original = client.clickSlot;
  client.clickSlot = async (...args) => { calls++; return original(...args); };
  const result = await crawlMinecraftGui(client, {
    rootCommand: "/menu", readOnlyNavigationOnly: true,
    allowedItemNames: ["compass", "arrow", "barrier"],
    maxStates: 10, maxDepth: 5, maxClicks: 2, waitMs: 50
  });
  assert.ok(calls <= 2, "all physical clickSlot calls must share the configured budget");
  assert.equal(result.clicks, calls);
  assert.equal(result.truncated, true);
  assert.equal(result.passed, false);
});

test("GUI crawler never exceeds maxStates when a page exposes many navigation entries", async () => {
  let current = null;
  const client = {
    connected: true,
    command: async () => { current = { title: "Root", type: "chest", slots: [
      { slot: 0, name: "compass" }, { slot: 1, name: "compass" },
      { slot: 2, name: "compass" }, { slot: 3, name: "compass" }
    ] }; },
    getWindow: () => current,
    closeWindow: async () => { current = null; },
    clickSlot: async slot => { current = { title: "Page-" + slot, type: "chest", slots: [] }; }
  };
  const result = await crawlMinecraftGui(client, {
    rootCommand: "/menu", readOnlyNavigationOnly: true, allowedItemNames: ["compass"],
    maxStates: 2, maxDepth: 3, maxClicks: 20, waitMs: 50
  });
  assert.ok(result.states.length <= 2);
  assert.ok(result.clicks <= 2, "state budget must stop additional exploratory clicks");
  assert.equal(result.truncated, true);
  assert.equal(result.passed, false);
});

test("GUI crawler refuses a navigation item whose identity changes before click", async () => {
  let opens = 0, clicks = 0, current = null;
  const client = {
    connected: true,
    command: async () => {
      opens++;
      current = { title: "Main", type: "chest", slots: [{ slot: 0, name: opens === 1 ? "compass" : "barrier" }] };
    },
    getWindow: () => current,
    closeWindow: async () => { current = null; },
    clickSlot: async () => { clicks++; }
  };
  const result = await crawlMinecraftGui(client, {
    rootCommand: "/menu", readOnlyNavigationOnly: true, allowedItemNames: ["compass"],
    maxStates: 5, maxDepth: 3, maxClicks: 10, waitMs: 50
  });
  assert.equal(clicks, 0);
  assert.equal(result.errors.length, 1);
  assert.match(result.errors[0].message, /identity changed before click/);
  assert.equal(result.passed, false);
});

test("GUI crawler honors cancellation before issuing the root command", async () => {
  const controller = new AbortController();
  controller.abort(new Error("crawl cancelled"));
  let commands = 0;
  const client = fixture();
  const original = client.command;
  client.command = async (...args) => { commands++; return original(...args); };
  await assert.rejects(
    () => crawlMinecraftGui(client, {
      rootCommand: "/menu", readOnlyNavigationOnly: true, allowedItemNames: ["compass"],
      maxStates: 5, maxDepth: 3, maxClicks: 10, waitMs: 50
    }, { signal: controller.signal }),
    /crawl cancelled/
  );
  assert.equal(commands, 0);
});
