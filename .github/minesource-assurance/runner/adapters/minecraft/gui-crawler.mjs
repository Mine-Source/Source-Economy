import crypto from "node:crypto";

function normalized(value) {
  return String(value ?? "").replace(/\s+/g, " ").trim().toLowerCase();
}

function boundedStableValue(value, depth = 0) {
  if (value === null || value === undefined || typeof value === "boolean" || typeof value === "number") return value ?? null;
  if (typeof value === "string") return value.slice(0, 2048);
  if (depth >= 8) return "[depth-limit]";
  if (Buffer.isBuffer(value) || ArrayBuffer.isView(value)) return Array.from(value).slice(0, 256);
  if (Array.isArray(value)) return value.slice(0, 128).map(entry => boundedStableValue(entry, depth + 1));
  if (typeof value === "object") {
    // A null-prototype map preserves hostile keys such as __proto__ as data.
    // Plain-object assignment would mutate the prototype and omit that key from JSON,
    // allowing distinct NBT payloads to collapse to the same GUI identity fingerprint.
    const result = Object.create(null);
    for (const key of Object.keys(value).sort().slice(0, 128)) result[key] = boundedStableValue(value[key], depth + 1);
    return result;
  }
  return String(value).slice(0, 256);
}

export function guiItemFingerprint(item) {
  if (!item) return null;
  const identity = {
    name: normalized(item.name),
    displayName: normalized(item.displayName || item.customName),
    type: Number.isFinite(Number(item.type)) ? Number(item.type) : null,
    metadata: Number.isFinite(Number(item.metadata)) ? Number(item.metadata) : null,
    nbt: item.nbt == null ? null : boundedStableValue(item.nbt)
  };
  return crypto.createHash("sha256").update(JSON.stringify(identity)).digest("hex");
}

export function guiStateFingerprint(window) {
  if (!window) return null;
  const stable = {
    title: normalized(window.title),
    type: normalized(window.type),
    slots: (window.slots || []).filter(Boolean).map(item => ({
      slot: Number(item.slot), identity: guiItemFingerprint(item)
    })).sort((a, b) => a.slot - b.slot)
  };
  return crypto.createHash("sha256").update(JSON.stringify(stable)).digest("hex");
}

function validateOptions(options) {
  const rootCommand = String(options.rootCommand || "");
  if (!/^\/[A-Za-z0-9_./ -]{1,120}$/.test(rootCommand) || /\s{2,}/.test(rootCommand))
    throw new Error("GUI crawler requires a safe, explicit rootCommand.");
  if (options.readOnlyNavigationOnly !== true) throw new Error("GUI crawler is disabled unless readOnlyNavigationOnly is explicitly true.");
  if (!Array.isArray(options.allowedItemNames) || options.allowedItemNames.length === 0)
    throw new Error("GUI crawler requires an explicit allowlist of navigation item names.");
  const allowed = new Set(options.allowedItemNames.map(normalized));
  for (const name of allowed) if (!/^[a-z0-9_]+$/.test(name)) throw new Error("Invalid allowed GUI item name: " + name);
  const maxStates = Number(options.maxStates ?? 80), maxDepth = Number(options.maxDepth ?? 5);
  const maxClicks = Number(options.maxClicks ?? 500), waitMs = Number(options.waitMs ?? 250);
  if (!Number.isInteger(maxStates) || maxStates < 1 || maxStates > 500) throw new Error("GUI maxStates must be between 1 and 500.");
  if (!Number.isInteger(maxDepth) || maxDepth < 0 || maxDepth > 10) throw new Error("GUI maxDepth must be between 0 and 10.");
  if (!Number.isInteger(maxClicks) || maxClicks < 1 || maxClicks > 2000) throw new Error("GUI maxClicks must be between 1 and 2000.");
  if (!Number.isInteger(waitMs) || waitMs < 50 || waitMs > 1500) throw new Error("GUI waitMs must be between 50 and 1500.");
  return { rootCommand, allowed, maxStates, maxDepth, maxClicks, waitMs };
}

export async function crawlMinecraftGui(client, options = {}, context = {}) {
  if (!client?.connected || typeof client.command !== "function" || typeof client.getWindow !== "function" || typeof client.clickSlot !== "function")
    throw new Error("GUI crawler requires a connected synthetic Minecraft client.");
  const config = validateOptions(options), signal = context.signal;
  const queue = [{ path: [] }], visited = new Set(), states = [], transitions = [], errors = [];
  let clicks = 0, truncated = false;
  const abort = () => { if (signal?.aborted) throw signal.reason || new Error("GUI crawl aborted."); };
  const currentItem = (window, slot) => (window?.slots || []).find(item => item?.slot === slot);
  async function clickTracked(slot) {
    abort();
    if (clicks >= config.maxClicks) {
      truncated = true;
      throw new Error("GUI crawler reached its total click budget.");
    }
    clicks++;
    await client.clickSlot(slot, 0, 0, signal);
  }

  async function openPath(path) {
    abort();
    if (client.getWindow()) await client.closeWindow?.(signal);
    await client.command(config.rootCommand, config.waitMs, signal);
    let window = client.getWindow();
    if (!window) throw new Error("Root GUI did not open for command " + config.rootCommand);
    for (const entry of path) {
      abort();
      const item = currentItem(window, entry.slot);
      if (!item || normalized(item.name) !== entry.itemName ||
          (entry.itemFingerprint && guiItemFingerprint(item) !== entry.itemFingerprint))
        throw new Error("GUI path became stale at slot " + entry.slot + "; navigation item identity changed.");
      await clickTracked(entry.slot);
      window = client.getWindow();
      if (!window) throw new Error("GUI path closed unexpectedly at slot " + entry.slot);
    }
    return window;
  }

  while (queue.length) {
    abort();
    const current = queue.shift();
    let window;
    try { window = await openPath(current.path); }
    catch (error) { errors.push({ path: current.path.map(x => x.slot), message: String(error?.message || error) }); continue; }
    const fingerprint = guiStateFingerprint(window);
    if (!fingerprint || visited.has(fingerprint)) continue;
    visited.add(fingerprint);
    const candidates = (window.slots || []).filter(item => item && config.allowed.has(normalized(item.name)))
      .sort((a, b) => Number(a.slot) - Number(b.slot));
    states.push({ fingerprint, title: String(window.title || ""), type: String(window.type || ""),
      depth: current.path.length, path: current.path.map(entry => entry.slot),
      slotCount: (window.slots || []).length, allowlistedNavigationSlots: candidates.map(item => Number(item.slot)) });
    if (current.path.length >= config.maxDepth) { if (candidates.length) truncated = true; continue; }

    for (const candidate of candidates) {
      abort();
      // Once all state slots are occupied, do not click more controls just to
      // discover pages that cannot be recorded within the configured budget.
      if (states.length + queue.length >= config.maxStates) { truncated = true; break; }
      if (clicks >= config.maxClicks) { truncated = true; break; }
      const slot = Number(candidate.slot), itemName = normalized(candidate.name);
      const itemFingerprint = guiItemFingerprint(candidate);
      try {
        const sourceWindow = await openPath(current.path);
        const currentCandidate = currentItem(sourceWindow, slot);
        if (!currentCandidate || normalized(currentCandidate.name) !== itemName ||
            guiItemFingerprint(currentCandidate) !== itemFingerprint) {
          errors.push({ path: [...current.path.map(x => x.slot), slot], message: "Allowlisted navigation item identity changed before click." });
          continue;
        }
        await clickTracked(slot);
        const childWindow = client.getWindow();
        const nextPath = [...current.path, { slot, itemName, itemFingerprint }];
        if (!childWindow) { transitions.push({ from: fingerprint, slot, itemName, terminal: true }); continue; }
        const childFingerprint = guiStateFingerprint(childWindow);
        transitions.push({ from: fingerprint, to: childFingerprint, slot, itemName, terminal: false });
        if (!visited.has(childFingerprint)) {
          if (states.length + queue.length >= config.maxStates) truncated = true;
          else queue.push({ path: nextPath });
        }
      } catch (error) {
        errors.push({ path: [...current.path.map(x => x.slot), slot], message: String(error?.message || error) });
      }
    }
  }
  return { rootCommand: config.rootCommand, states, transitions, errors, clicks,
    limits: { maxStates: config.maxStates, maxDepth: config.maxDepth, maxClicks: config.maxClicks },
    truncated, passed: states.length > 0 && errors.length === 0 && !truncated };
}
