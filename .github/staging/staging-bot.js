const mineflayer = require("mineflayer");

const mode = process.argv[2];
const expected = Number(process.argv[3]);
if (!["crash", "commit", "recover-uncommitted", "recover-committed"].includes(mode) || !Number.isInteger(expected)) {
  console.error("Usage: node staging-bot.js <mode> <expected-diamonds>");
  process.exit(2);
}

let commandSent = false;
let observedCount = 0;
let finished = false;
let poll;
const bot = mineflayer.createBot({
  host: "127.0.0.1",
  port: 25565,
  username: "StageBotA",
  version: false
});

function fail(message) {
  if (finished) return;
  finished = true;
  clearInterval(poll);
  clearTimeout(deadline);
  console.error("STAGING_BOT_FAIL: " + message + " (last inventory count=" + observedCount + ")");
  try { bot.quit(); } catch {}
  process.exit(1);
}

function success(message) {
  if (finished) return;
  finished = true;
  clearInterval(poll);
  clearTimeout(deadline);
  console.log("STAGING_BOT_PASS: " + message);
  if (mode === "crash" || mode === "commit") {
    // The server is expected to terminate immediately after the command.
    return;
  }
  try { bot.quit(); } catch {}
  setTimeout(() => process.exit(0), 500);
}

function diamondCount() {
  return bot.inventory.items()
    .filter(item => item.name === "diamond")
    .reduce((sum, item) => sum + item.count, 0);
}

bot.once("spawn", () => {
  poll = setInterval(() => {
    const count = diamondCount();
    observedCount = count;
    if (mode === "crash" || mode === "commit") {
      if (count > expected) return fail("unexpected diamond count before crash: " + count);
      if (count === expected && !commandSent) {
        setTimeout(() => {
          if (finished) return;
          commandSent = true;
          finished = true;
          clearInterval(poll);
          clearTimeout(deadline);
          bot.chat(mode === "crash" ? "/stage crash" : "/stage commit-crash");
          setTimeout(() => process.exit(1), 30000);
        }, 1500);
      }
      return;
    }

    if (count > expected) return fail("duplicate item recovery; expected " + expected + " diamonds but found " + count);
    if (count === expected) return success(mode + " recovered exactly " + expected + " diamonds");
  }, 200);
});

bot.on("end", () => {
  if (finished && (mode === "crash" || mode === "commit") && commandSent) {
    process.exit(0);
  }
  if (!finished) fail("connection ended before expected inventory state");
});

bot.on("error", error => {
  if (finished && (mode === "crash" || mode === "commit") && commandSent) {
    // ECONNRESET is the expected client-side symptom when the test deliberately halts the server.
    process.exit(0);
  }
  if (!finished) fail(error.message);
});

const deadline = setTimeout(() => fail("timed out waiting for inventory state " + expected), 90000);
