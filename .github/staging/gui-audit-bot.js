const mineflayer = require("mineflayer");
const bot = mineflayer.createBot({ host: "127.0.0.1", port: 25566, username: "GuiAuditBot", version: false });
const roots = ["/eco", "/balance", "/baltop", "/shop", "/markets", "/ah", "/bazaar", "/trade", "/pshop", "/bank", "/stocks", "/company", "/treasury", "/ecostats", "/mailbox", "/vault", "/showcase"];
const queue = roots.map(root => ({ root, path: [] }));
const seen = new Set();
const seenScreens = new Set();
const clicked = new Set();
const report = { roots: [], menus: [], buttons: [], prompts: [], failures: [] };
let busy = false, done = false;

const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
function currentSignature() {
  const w = bot.currentWindow;
  if (!w) return null;
  const title = String(w.title || "");
  const items = (w.slots || []).slice(0, w.inventoryStart || 0).map((it, i) => it ? i + ":" + it.name + ":" + it.count : "").filter(Boolean).join("|");
  return title + "#" + items;
}
function waitAudit(timeout = 2500) {
  return new Promise(resolve => {
    const timer = setTimeout(() => { bot.removeListener("messagestr", handler); resolve(null); }, timeout);
    function handler(message) {
      const at = message.indexOf("STAGE_GUI_ACTIONS:");
      if (at < 0) return;
      clearTimeout(timer);
      bot.removeListener("messagestr", handler);
      const raw = message.slice(at + "STAGE_GUI_ACTIONS:".length).trim();
      if (raw === "NONE") return resolve({ title: "", slots: [], none: true });
      const split = raw.split("|");
      resolve({ title: split[0] || "", slots: (split[1] || "").split(",").filter(Boolean).map(Number), fingerprint: split[2] || "" });
    }
    bot.on("messagestr", handler);
  });
}
async function audit() {
  const promise = waitAudit();
  bot.chat("/stage audit");
  return await promise;
}
async function openRoot(root) {
  if (bot.currentWindow) bot.closeWindow(bot.currentWindow);
  await sleep(250);
  bot.chat(root);
  await sleep(900);
}
async function replay(root, path) {
  await openRoot(root);
  for (const slot of path) {
    if (!bot.currentWindow) return false;
    await bot.clickWindow(slot, 0, 0);
    await sleep(650);
  }
  return !!bot.currentWindow;
}
function fail(message) { report.failures.push(message); }

bot.on("messagestr", message => {
  const normalized = message.toLowerCase();
  if (/nombre del jugador|player name|nombre de la empresa|nombre.*ticker/.test(normalized)) {
    report.prompts.push({ prompt: message, response: "NoSuchPlayer" });
    setTimeout(() => bot.chat("NoSuchPlayer"), 150);
  } else if (/cantidad|amount|precio|price|porcentaje|percentage|número|number|escribe.*valor|enter.*value/.test(normalized)) {
    report.prompts.push({ prompt: message, response: "1" });
    setTimeout(() => bot.chat("1"), 150);
  }
});
bot.once("spawn", async () => {
  if (busy) return;
  busy = true;
  try {
    bot.chat("/op GuiAuditBot");
    await sleep(500);
    let processed = 0;
    while (queue.length && processed < 500) {
      const node = queue.shift();
      const pathKey = node.root + ":" + node.path.join(",");
      if (seen.has(pathKey)) continue;
      seen.add(pathKey);
      processed++;
      if (!(await replay(node.root, node.path))) continue;
      const state = await audit();
      if (!state || state.none) {
        if (node.path.length === 0) report.roots.push({ command: node.root, menu: false });
        continue;
      }
      const sig = state.title + "|" + state.slots.join(",") + "|" + state.fingerprint;
      if (seenScreens.has(sig)) continue;
      seenScreens.add(sig);
      report.menus.push({ command: node.root, path: node.path, title: state.title, actions: state.slots.length });
      if (node.path.length === 0) report.roots.push({ command: node.root, menu: true, title: state.title });
      for (const slot of state.slots) {
        const buttonKey = node.root + ":" + node.path.concat(slot).join(",");
        if (clicked.has(buttonKey)) continue;
        clicked.add(buttonKey);
        if (!(await replay(node.root, node.path))) { fail("Could not replay " + buttonKey); continue; }
        const before = currentSignature();
        if (!bot.currentWindow) { fail("Menu vanished before click " + buttonKey); continue; }
        try {
          await bot.clickWindow(slot, 0, 0);
          await sleep(700);
          report.buttons.push({ command: node.root, path: node.path, slot, before: before || sig, openedWindow: !!bot.currentWindow });
          if (bot.currentWindow) {
            const child = await audit();
            if (child && !child.none) {
              const childSig = child.title + "|" + child.slots.join(",") + "|" + child.fingerprint;
              if (childSig !== sig) queue.push({ root: node.root, path: node.path.concat(slot) });
            }
          }
        } catch (error) {
          fail("Click failed " + buttonKey + ": " + error.message);
        }
      }
    }
    if (queue.length) fail("Traversal safety limit reached; remaining paths=" + queue.length);
    console.log("STAGE_GUI_AUDIT_RESULT " + JSON.stringify(report));
    bot.chat("/say STAGE_GUI_AUDIT_RESULT " + report.buttons.length + " buttons tested; " + report.failures.length + " failures");
    await sleep(1000);
    bot.quit();
    done = true;
    process.exit(report.failures.length ? 1 : 0);
  } catch (error) {
    console.error("STAGE_GUI_AUDIT_FATAL", error);
    try { bot.quit(); } catch {}
    process.exit(1);
  }
});
bot.on("error", error => { if (!done) { console.error("STAGE_GUI_AUDIT_CONNECTION", error); process.exit(1); } });
setTimeout(() => { if (!done) { console.error("STAGE_GUI_AUDIT_TIMEOUT", JSON.stringify(report)); process.exit(1); } }, 240000);
