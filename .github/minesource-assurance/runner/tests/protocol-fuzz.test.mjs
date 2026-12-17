import test from "node:test";
import assert from "node:assert/strict";
import net from "node:net";
import { runLocalProtocolFuzz } from "../adapters/minecraft/protocol-fuzz.mjs";

async function fixture({ onData, keepOpen = false } = {}) {
  const server = net.createServer(socket => {
    socket.on("data", data => {
      onData?.(data);
      if (!keepOpen) socket.end();
    });
  });
  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", resolve);
  });
  const port = server.address().port;
  return {
    listener: server,
    runtime: {
      options: { host: "127.0.0.1", port },
      process: { exitCode: null, signalCode: null },
      logText: ""
    }
  };
}

async function close(listener) {
  await new Promise(resolve => listener.close(resolve));
}

test("protocol fuzzer exercises expanded malformed handshake corpus on loopback", async () => {
  let received = 0;
  const { listener, runtime } = await fixture({ onData: () => received++ });
  try {
    const result = await runLocalProtocolFuzz(runtime, {
      maxCases: 19, timeoutMs: 500, intervalMs: 50, maxPayloadBytes: 4096
    });
    assert.equal(result.passed, true);
    assert.equal(result.cases, 19);
    assert.equal(result.attempted, 19);
    assert.equal(result.caseIds.length, 19);
    assert.equal(new Set(result.caseIds).size, 19);
    assert.equal(received, 19);
    assert.ok(result.bytesSent > 18);
    assert.equal(result.loopbackOnly, true);
    assert.equal(result.bounded, true);
    assert.ok(result.elapsedMs < 30000);
    assert.match(result.corpusSha256, /^[a-f0-9]{64}$/);
  } finally {
    await close(listener);
  }
});

test("protocol fuzzer refuses remote, unspecified and non-loopback targets", async () => {
  const { listener, runtime } = await fixture();
  try {
    await assert.rejects(
      () => runLocalProtocolFuzz({ ...runtime, options: { ...runtime.options, host: "example.com" } }),
      /loopback/
    );
    await assert.rejects(
      () => runLocalProtocolFuzz({ ...runtime, options: { port: runtime.options.port } }),
      /loopback/
    );
    await assert.rejects(
      () => runLocalProtocolFuzz(runtime, { maxCases: 10000 }),
      /unique corpus cases/
    );
  } finally {
    await close(listener);
  }
});

test("protocol fuzzer validates byte and total duration budgets", async () => {
  const { listener, runtime } = await fixture();
  try {
    await assert.rejects(
      () => runLocalProtocolFuzz(runtime, { maxPayloadBytes: 8 }),
      /larger than maxPayloadBytes/
    );
    await assert.rejects(
      () => runLocalProtocolFuzz(runtime, { maxPayloadBytes: 16385 }),
      /between 1 and 16384/
    );
    await assert.rejects(
      () => runLocalProtocolFuzz(runtime, { maxDurationMs: 999 }),
      /between 1000 and 60000/
    );
  } finally {
    await close(listener);
  }
});

test("protocol fuzzer stops when the sandbox process has exited", async () => {
  const { listener, runtime } = await fixture();
  try {
    runtime.process.exitCode = 1;
    await assert.rejects(() => runLocalProtocolFuzz(runtime), /running ephemeral Minecraft process/);
  } finally {
    await close(listener);
  }
});

test("protocol fuzzer refuses case counts beyond its unique corpus", async () => {
  const { listener, runtime } = await fixture();
  try {
    await assert.rejects(() => runLocalProtocolFuzz(runtime, { maxCases: 20 }), /unique corpus cases/);
  } finally {
    await close(listener);
  }
});

test("protocol fuzzer detects fatal server log entries after malformed input", async () => {
  const { listener, runtime } = await fixture({
    onData: () => { runtime.logText += "\nException in server tick loop: fixture failure"; }
  });
  try {
    const result = await runLocalProtocolFuzz(runtime, { maxCases: 1, intervalMs: 50 });
    assert.equal(result.passed, false);
    assert.equal(result.errors[0].id, "server-health");
    assert.match(result.errors[0].errorSha256, /^[a-f0-9]{64}$/);
  } finally {
    await close(listener);
  }
});

test("protocol fuzzer aborts before opening a socket when its signal is already cancelled", async () => {
  const controller = new AbortController();
  controller.abort(new Error("test cancellation"));
  let received = 0;
  const { listener, runtime } = await fixture({ onData: () => received++ });
  try {
    await assert.rejects(
      () => runLocalProtocolFuzz(runtime, { maxCases: 3, intervalMs: 50 }, { signal: controller.signal }),
      /test cancellation/
    );
    assert.equal(received, 0);
  } finally {
    await close(listener);
  }
});

test("protocol fuzzer treats a peer reset after malformed input as a parser outcome", async () => {
  const { listener, runtime } = await fixture();
  await close(listener);
  const resetServer = net.createServer(socket => socket.on("data", () => socket.destroy()));
  await new Promise((resolve, reject) => {
    resetServer.once("error", reject);
    resetServer.listen(runtime.options.port, "127.0.0.1", resolve);
  });
  try {
    const result = await runLocalProtocolFuzz(runtime, { maxCases: 1, intervalMs: 50 });
    assert.equal(result.passed, true);
    assert.equal(result.cases, 1);
    assert.equal(result.errors.length, 0);
  } finally {
    await close(resetServer);
  }
});

test("protocol fuzzer fails closed when the loopback listener refuses the connection", async () => {
  const { listener, runtime } = await fixture();
  await close(listener);
  const result = await runLocalProtocolFuzz(runtime, { maxCases: 1, intervalMs: 50 });
  assert.equal(result.passed, false);
  assert.equal(result.cases, 0);
  assert.equal(result.errors.length, 1);
  assert.match(result.errors[0].error, /ECONNREFUSED|connect/i);
});
