import net from "node:net";
import crypto from "node:crypto";
import { setTimeout as delay } from "node:timers/promises";

function encodeVarInt(value) {
  let current = value >>> 0;
  const bytes = [];
  do {
    let part = current & 0x7f;
    current >>>= 7;
    if (current !== 0) part |= 0x80;
    bytes.push(part);
  } while (current !== 0);
  return Buffer.from(bytes);
}

function frame(packetId, body) {
  const payload = Buffer.concat([encodeVarInt(packetId), body]);
  return Buffer.concat([encodeVarInt(payload.length), payload]);
}

function handshake({ protocol = 765, host = "localhost", port = 25565, nextState = 1 } = {}) {
  const hostname = Buffer.from(host);
  const body = Buffer.concat([
    encodeVarInt(protocol),
    encodeVarInt(hostname.length),
    hostname,
    Buffer.from([(port >>> 8) & 0xff, port & 0xff]),
    encodeVarInt(nextState)
  ]);
  return frame(0, body);
}

const CORPUS = [
  { id: "empty-frame", bytes: Buffer.from([0x00]) },
  { id: "truncated-frame-length", bytes: Buffer.from([0x80]) },
  { id: "truncated-handshake", bytes: Buffer.from([0x02, 0x00]) },
  { id: "truncated-protocol-varint", bytes: Buffer.from([0x03, 0x00, 0x80, 0x80]) },
  { id: "overlong-frame-length", bytes: Buffer.from([0xff, 0xff, 0xff, 0xff, 0x7f]) },
  { id: "truncated-next-state", bytes: Buffer.from([0x05, 0x00, 0x01, 0x00, 0x01, 0x00]) },
  { id: "truncated-host-length", bytes: Buffer.from([0x06, 0x00, 0x01, 0x00, 0x7f, 0xff, 0x00]) },
  { id: "invalid-next-state", bytes: handshake({ nextState: 0 }) },
  { id: "negative-next-state-varint", bytes: handshake({ nextState: -1 }) },
  { id: "unknown-protocol-version", bytes: handshake({ protocol: 2147483647 }) },
  { id: "negative-protocol-version", bytes: handshake({ protocol: -1 }) },
  { id: "empty-hostname", bytes: handshake({ host: "" }) },
  { id: "oversized-hostname", bytes: handshake({ host: "h".repeat(1024) }) },
  { id: "invalid-utf8-hostname", bytes: frame(0, Buffer.concat([
    encodeVarInt(765), encodeVarInt(3), Buffer.from([0xc0, 0xaf, 0xff]),
    Buffer.from([0x63, 0xdd]), encodeVarInt(1)
  ])) },
  { id: "hostname-length-overrun", bytes: Buffer.from([0x08, 0x00, 0xed, 0x05, 0x68, 0x69]) },
  { id: "unterminated-protocol-varint", bytes: Buffer.from([0x06, 0x00, 0x80, 0x80, 0x80, 0x80]) },
  { id: "extra-trailing-handshake-data", bytes: Buffer.concat([handshake(), Buffer.from([0x00, 0x00, 0x00])]) },
  { id: "unknown-packet-id", bytes: frame(127, Buffer.from([0x01, 0x02, 0x03])) },
  { id: "oversized-frame-prefix", bytes: Buffer.from([0x80, 0x80, 0x80, 0x80, 0x08]) }
];

function abortIfNeeded(signal) {
  if (signal?.aborted) throw signal.reason || new Error("Protocol fuzz was cancelled.");
}

function processAlive(server) {
  return Boolean(server.process && server.process.exitCode === null && server.process.signalCode === null);
}

async function sendLocalPayload(port, payload, timeoutMs, signal) {
  abortIfNeeded(signal);
  return await new Promise((resolve, reject) => {
    const socket = net.createConnection({ host: "127.0.0.1", port });
    let settled = false;
    let connected = false;
    const finish = (error) => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      signal?.removeEventListener("abort", abort);
      socket.destroy();
      error ? reject(error) : resolve({ connected, closed: socket.destroyed });
    };
    const timer = setTimeout(() => finish(new Error("Local protocol fuzz socket timed out.")), timeoutMs);
    const abort = () => finish(signal.reason || new Error("Protocol fuzz was cancelled."));
    signal?.addEventListener("abort", abort, { once: true });
    if (signal?.aborted) {
      abort();
      return;
    }
    socket.once("connect", () => {
      connected = true;
      socket.write(payload);
      socket.end();
    });
    socket.once("close", () => finish());
    socket.once("error", error => {
      // A reset after sending malformed input is a valid parser outcome.
      // Server health and fatal logs are checked separately after the corpus.
      if (connected && ["ECONNRESET", "EPIPE"].includes(error.code)) finish();
      else finish(error);
    });
  });
}

export async function runLocalProtocolFuzz(server, options = {}, context = {}) {
  if (server?.options?.host !== "127.0.0.1")
    throw new Error("Protocol fuzz is restricted to the ephemeral loopback server at 127.0.0.1.");
  const port = Number(server?.options?.port);
  if (!Number.isInteger(port) || port < 1 || port > 65535)
    throw new Error("Protocol fuzz requires the ephemeral server's assigned local port.");
  if (!processAlive(server)) throw new Error("Protocol fuzz requires a running ephemeral Minecraft process.");

  const maxCases = Number(options.maxCases ?? CORPUS.length);
  const timeoutMs = Number(options.timeoutMs ?? 1500);
  const intervalMs = Number(options.intervalMs ?? 100);
  const maxPayloadBytes = Number(options.maxPayloadBytes ?? 4096);
  const maxDurationMs = Number(options.maxDurationMs ?? 30000);
  if (!Number.isInteger(maxCases) || maxCases < 1 || maxCases > CORPUS.length)
    throw new Error("Protocol fuzz maxCases must be between 1 and " + CORPUS.length + " unique corpus cases.");
  if (!Number.isInteger(timeoutMs) || timeoutMs < 100 || timeoutMs > 5000)
    throw new Error("Protocol fuzz timeoutMs must be between 100 and 5000.");
  if (!Number.isInteger(intervalMs) || intervalMs < 50 || intervalMs > 1000)
    throw new Error("Protocol fuzz intervalMs must be between 50 and 1000.");
  if (!Number.isInteger(maxPayloadBytes) || maxPayloadBytes < 1 || maxPayloadBytes > 16384)
    throw new Error("Protocol fuzz maxPayloadBytes must be between 1 and 16384.");
  if (!Number.isInteger(maxDurationMs) || maxDurationMs < 1000 || maxDurationMs > 60000)
    throw new Error("Protocol fuzz maxDurationMs must be between 1000 and 60000.");

  const selected = CORPUS.slice(0, maxCases);
  if (selected.some(entry => entry.bytes.length > maxPayloadBytes))
    throw new Error("Protocol fuzz corpus contains a payload larger than maxPayloadBytes.");
  const signal = context.signal;
  const startedAt = Date.now();
  const deadline = startedAt + maxDurationMs;
  const beforeLog = String(server.logText || "");
  const cases = [];
  const errors = [];
  let bytesSent = 0;

  for (const entry of selected) {
    abortIfNeeded(signal);
    if (!processAlive(server)) {
      errors.push({ id: entry.id, error: "Ephemeral server exited before completing protocol corpus." });
      break;
    }
    const remainingMs = deadline - Date.now();
    if (remainingMs < 100) {
      errors.push({ id: "duration-budget", error: "Protocol fuzz exceeded its total duration budget." });
      break;
    }
    try {
      const outcome = await sendLocalPayload(port, entry.bytes, Math.min(timeoutMs, remainingMs), signal);
      cases.push({ id: entry.id, bytes: entry.bytes.length, connected: outcome.connected, closed: outcome.closed });
      bytesSent += entry.bytes.length;
    } catch (error) {
      errors.push({ id: entry.id, error: String(error?.message || error) });
      break;
    }
    if (cases.length < selected.length) {
      abortIfNeeded(signal);
      const waitMs = Math.min(intervalMs, Math.max(0, deadline - Date.now()));
      if (waitMs > 0) await delay(waitMs, undefined, signal ? { signal } : undefined);
    }
  }

  const freshLog = String(server.logText || "").slice(beforeLog.length);
  const fatal = freshLog.split(/\r?\n/).find(line =>
    /Exception in server tick loop|NoClassDefFoundError|OutOfMemoryError|StackOverflowError|Unhandled exception|Watchdog.*(crash|timeout)/i.test(line)
  );
  if (fatal) errors.push({
    id: "server-health",
    error: "Server emitted a fatal error while parsing local malformed packets.",
    errorSha256: crypto.createHash("sha256").update(fatal).digest("hex")
  });
  if (!processAlive(server)) errors.push({ id: "server-health", error: "Ephemeral Minecraft server exited during protocol fuzz." });

  const corpusDigest = crypto.createHash("sha256")
    .update(JSON.stringify(selected.map(entry => ({ id: entry.id, hex: entry.bytes.toString("hex") }))))
    .digest("hex");
  return {
    cases: cases.length,
    caseIds: cases.map(entry => entry.id),
    attempted: selected.length,
    bytesSent,
    elapsedMs: Date.now() - startedAt,
    errors,
    corpusSha256: corpusDigest,
    loopbackOnly: true,
    bounded: true,
    limits: { maxCases, timeoutMs, intervalMs, maxPayloadBytes, maxDurationMs },
    passed: cases.length === selected.length && errors.length === 0
  };
}
