import assert from "node:assert/strict";
import { execFile, spawn } from "node:child_process";
import { readFileSync } from "node:fs";
import { chmod, cp, mkdir, mkdtemp, readdir, readFile, rm, stat, writeFile } from "node:fs/promises";
import { tmpdir } from "node:os";
import { join, posix } from "node:path";
import { createInterface } from "node:readline";
import { Duplex, PassThrough } from "node:stream";
import { describe, it } from "node:test";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";

const execFileAsync = promisify(execFile);

import createOpenCodePlugin, { resolveArchitecture } from "../payload/index.mjs";
import { describeOpenCodeTool, OPENCODE_NATIVE_TOOLS, OpenCodeEvents } from "../payload/events.mjs";
import { nativeMessageId, promptPayload } from "../payload/items.mjs";
import { deferred, OpenCodeHttpError } from "../payload/transport.mjs";

const TEST_DIR = fileURLToPath(new URL(".", import.meta.url));
const ENGINE_ROOT = fileURLToPath(new URL("..", import.meta.url));
const REPO_ROOT = fileURLToPath(new URL("../../..", import.meta.url));
const PAYLOAD_SRC_DIR = join(ENGINE_ROOT, "payload");

class HostNativeSessionMissing extends Error {
  constructor() {
    super("Referenced native session is missing");
    this.name = "NativeSessionMissing";
  }
}

class HostNativeSessionRebuildRequired extends Error {
  constructor(reason) {
    super(`Referenced native session requires rebuild (${reason})`);
    this.name = "NativeSessionRebuildRequired";
    this.reason = reason;
  }
}

function hostSortToolDeclarations(tools) {
  return [...tools].sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
}

/** Matches OntoPlato's `ExternalHarnessPluginContext` in `packages/agent-runtime/src/adapters/contract.ts`. */
function makeHostContext(overrides = {}) {
  return {
    apiVersion: 1,
    hostDir: PAYLOAD_SRC_DIR,
    sandboxDir: "/opt/ontoplato-engine",
    errors: {
      NativeSessionMissing: HostNativeSessionMissing,
      NativeSessionRebuildRequired: HostNativeSessionRebuildRequired,
    },
    helpers: {
      sortToolDeclarations: hostSortToolDeclarations,
      toolSurfaceSignature: (tools, engineTools) => JSON.stringify({ engineTools, tools }),
    },
    ...overrides,
  };
}

async function withProcessArch(arch, fn) {
  const original = Object.getOwnPropertyDescriptor(process, "arch");
  Object.defineProperty(process, "arch", {
    value: arch,
    configurable: true,
    enumerable: true,
    writable: false,
  });
  try {
    return await fn();
  } finally {
    if (original) {
      Object.defineProperty(process, "arch", original);
    }
  }
}

function loadFixture(name) {
  return readFileSync(join(TEST_DIR, "fixtures", name), "utf8")
    .trim()
    .split("\n")
    .map((line) => JSON.parse(line));
}

function makeInput(id, content, context = null) {
  return {
    id,
    context,
    message: { role: "user", content, timestamp: 1 },
  };
}

function createChannelPair() {
  const toHost = new PassThrough();
  const fromHost = new PassThrough();
  const hostSide = Duplex.from({ writable: fromHost, readable: toHost });
  return {
    hostSide,
    sendToHost(frame) {
      toHost.write(JSON.stringify(frame) + "\n");
    },
    onHostFrame(handler) {
      createInterface({ input: fromHost }).on("line", (line) => {
        if (!line.trim()) return;
        handler(JSON.parse(line));
      });
    },
    close() {
      toHost.end();
      fromHost.end();
    },
  };
}

function createMockHarness(plugin, onHttp, onToolReply) {
  const pair = createChannelPair();
  const done = deferred();
  const httpCalls = [];
  const initFrames = [];
  const spawnCalls = [];
  let killCount = 0;

  const proc = {
    stdin: new PassThrough(),
    stdout: new PassThrough(),
    stderr: new PassThrough(),
    channel: pair.hostSide,
    exited: done.promise,
    kill() {
      killCount += 1;
      pair.close();
      done.resolve(null);
    },
  };

  pair.onHostFrame((frame) => {
    if (frame.type === "init") {
      initFrames.push(frame.data);
      pair.sendToHost({ type: "ready", version: "2.5.1", workspace: "/workspace" });
      return;
    }
    if (frame.type === "http") {
      const call = {
        id: frame.id,
        method: frame.method,
        path: frame.path,
        body: frame.body,
      };
      httpCalls.push(call);
      onHttp(
        call,
        (status, body = null) => pair.sendToHost({ type: "http_result", id: call.id, status, body }),
        pair.sendToHost,
      );
      return;
    }
    onToolReply?.(frame);
  });

  function open(engineRef = null, overrides = {}) {
    return plugin.open({
      sessionId: "session",
      domainId: "domain",
      engineRef,
      previousContext: null,
      sandbox: {
        spawn(command, args, env) {
          spawnCalls.push({ command, args: [...args], env });
          return proc;
        },
      },
      model: {
        model: "conformance-lease",
        baseUrl: "http://127.0.0.1:9999/v1",
        contextWindow: 128000,
        maxOutputTokens: 4096,
        token: "lease-token",
      },
      directories: { workspace: "/workspace", state: "/native", skills: [] },
      prompt: { system: "Platform fixture instructions." },
      engineTools: false,
      language: "en",
      tools: [
        {
          name: "z_tool",
          description: "Second sorted tool.",
          parameters: { type: "object", properties: {}, additionalProperties: false },
        },
        {
          name: "platform_probe",
          description: "Read a fixture value.",
          parameters: {
            type: "object",
            properties: { value: { type: "string" } },
            required: ["value"],
            additionalProperties: false,
          },
        },
      ],
      limits: {
        timeoutSeconds: 60,
        cpuSeconds: 60,
        memoryBytes: 512 * 1024 * 1024,
        fileBytes: 64 * 1024 * 1024,
        processCount: 64,
      },
      signal: new AbortController().signal,
      ...overrides,
    });
  }

  return {
    open,
    httpCalls,
    initFrames,
    spawnCalls,
    sendToHost: pair.sendToHost,
    killCount: () => killCount,
  };
}

async function listMjsFiles(dir) {
  const results = [];
  for (const entry of await readdir(dir, { withFileTypes: true })) {
    const full = join(dir, entry.name);
    if (entry.isDirectory()) {
      results.push(...(await listMjsFiles(full)));
    } else if (entry.isFile() && entry.name.endsWith(".mjs")) {
      results.push(full);
    }
  }
  return results;
}

describe("OpenCode external execution engine adapter", () => {
  it("has zero third-party npm imports in payload ESM sources", async () => {
    const mjsFiles = await listMjsFiles(PAYLOAD_SRC_DIR);
    assert.ok(mjsFiles.length >= 6);
    const importRe = /^\s*import\s+(?:[\s\S]*?\s+from\s+)?["']([^"']+)["']/gmu;
    for (const file of mjsFiles) {
      const source = await readFile(file, "utf8");
      for (const match of source.matchAll(importRe)) {
        const specifier = match[1];
        assert.ok(
          specifier.startsWith("node:") || specifier.startsWith("./") || specifier.startsWith("../"),
          `Disallowed external import "${specifier}" in ${file}`,
        );
      }
    }
  });

  it("keeps adapter.json, sources.lock, licenses, and market assembly declarations consistent", async () => {
    const adapter = JSON.parse(await readFile(join(PAYLOAD_SRC_DIR, "adapter.json"), "utf8"));
    assert.deepEqual(adapter, {
      apiVersion: 1,
      engineId: "opencode",
      displayName: "OpenCode",
      architectures: ["amd64", "arm64"],
    });

    const assemblies = JSON.parse(await readFile(join(REPO_ROOT, "market/assemblies.json"), "utf8"));
    const entry = assemblies.packages.find((item) => item.id === "ontoplato:execution-engine-adapter:opencode");
    assert.ok(entry, "Expected opencode entry in market/assemblies.json");
    assert.equal(entry.version, "2.5.1");
    assert.equal(entry.assembleScript, "engines/opencode/assemble.sh");

    const marketJson = JSON.parse(await readFile(join(REPO_ROOT, entry.marketJson), "utf8"));
    assert.equal(marketJson.id, "ontoplato:execution-engine-adapter:opencode");
    assert.equal(marketJson.kind, "execution-engine-adapter");
    assert.equal(marketJson.version, "2.5.1");
    assert.equal(marketJson.platformRange, "^5.0.0");
    assert.deepEqual(marketJson.provides, ["opencode"]);
    assert.deepEqual(marketJson.inputs, []);
    assert.equal("sourceLevel" in marketJson, false);
    assert.equal("checksum" in marketJson, false);

    const sourcesLock = await readFile(join(ENGINE_ROOT, "sources.lock"), "utf8");
    const lockedArches = sourcesLock
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter((line) => line && !line.startsWith("#"))
      .map((line) => line.split(/\s+/));
    assert.deepEqual(
      lockedArches.map(([arch, version]) => ({ arch, version })),
      [
        { arch: "amd64", version: "2.5.1" },
        { arch: "arm64", version: "2.5.1" },
      ],
    );
    for (const [, , sha, url] of lockedArches) {
      assert.match(sha, /^[a-f0-9]{64}$/u);
      assert.match(url, /^https:\/\/github\.com\/anomalyco\/opencode\/releases\/download\/v2\.5\.1\/opencode-linux-/u);
    }

    for (const requiredFile of ["UPSTREAM-LICENSE", "UPSTREAM-BUN-LICENSE", "THIRD-PARTY-NOTICES.txt"]) {
      const info = await stat(join(PAYLOAD_SRC_DIR, requiredFile));
      assert.ok(info.isFile() && info.size > 0, `Missing ${requiredFile}`);
    }
    const licenseFiles = await readdir(join(PAYLOAD_SRC_DIR, "licenses"));
    assert.equal(licenseFiles.length, 14);
  });

  it("maps Node/OS/market architecture labels to dual-arch binary directories", () => {
    assert.equal(resolveArchitecture("amd64"), "amd64");
    assert.equal(resolveArchitecture("x64"), "amd64");
    assert.equal(resolveArchitecture("  X64 "), "amd64");
    assert.equal(resolveArchitecture("arm64"), "arm64");
    assert.equal(resolveArchitecture("aarch64"), "arm64");
    assert.equal(resolveArchitecture("riscv64"), null);
    assert.equal(resolveArchitecture(""), null);
    assert.equal(resolveArchitecture(null), null);
    assert.equal(resolveArchitecture(undefined), null);
  });

  it("validates factory context strictly against ExternalHarnessPluginContext", () => {
    const context = makeHostContext();
    assert.deepEqual(Object.keys(context).sort(), ["apiVersion", "errors", "helpers", "hostDir", "sandboxDir"]);

    assert.throws(() => createOpenCodePlugin(null), TypeError);
    assert.throws(() => createOpenCodePlugin(makeHostContext({ apiVersion: 2 })), /apiVersion/i);
    assert.throws(() => createOpenCodePlugin(makeHostContext({ hostDir: "" })), TypeError);
    assert.throws(() => createOpenCodePlugin(makeHostContext({ sandboxDir: "" })), TypeError);
    assert.throws(() => createOpenCodePlugin(makeHostContext({ errors: {} })), TypeError);
    assert.throws(() => createOpenCodePlugin(makeHostContext({ helpers: {} })), TypeError);

    const plugin = createOpenCodePlugin(context);
    assert.equal(plugin.id, "opencode");
    assert.equal(plugin.displayName, "OpenCode");
    assert.equal(plugin.importsHistory, false);
    assert.deepEqual(plugin.nativeTools, ["read", "write", "edit", "patch", "glob", "grep", "shell"]);
    assert.equal(Object.isFrozen(plugin.nativeTools), true);
  });

  it("returns strict booleans from installed() across amd64, arm64, missing, non-executable, and unsupported arch", async () => {
    const tempDir = await mkdtemp(join(tmpdir(), "opencode-installed-test-"));
    try {
      const amd64Bin = join(tempDir, "bin/linux-amd64/opencode");
      const arm64Bin = join(tempDir, "bin/linux-arm64/opencode");

      await withProcessArch("x64", async () => {
        const amd64Plugin = createOpenCodePlugin(makeHostContext({ hostDir: tempDir }));
        assert.strictEqual(await amd64Plugin.installed(), false);

        // Non-executable regular file must return strict false.
        await mkdir(join(tempDir, "bin/linux-amd64"), { recursive: true });
        await writeFile(amd64Bin, "#!/bin/sh\necho ok\n", { mode: 0o644 });
        await chmod(amd64Bin, 0o644);
        assert.strictEqual(await amd64Plugin.installed(), false);

        // Executable regular file returns strict true for amd64, still false for arm64.
        await chmod(amd64Bin, 0o755);
        assert.strictEqual(await amd64Plugin.installed(), true);
      });

      await withProcessArch("arm64", async () => {
        const arm64Plugin = createOpenCodePlugin(makeHostContext({ hostDir: tempDir }));
        assert.strictEqual(await arm64Plugin.installed(), false);

        // Directory at binary path must return strict false.
        await mkdir(arm64Bin, { recursive: true });
        assert.strictEqual(await arm64Plugin.installed(), false);
        await rm(arm64Bin, { recursive: true });

        await writeFile(arm64Bin, "#!/bin/sh\necho arm64\n", { mode: 0o755 });
        await chmod(arm64Bin, 0o755);
        assert.strictEqual(await arm64Plugin.installed(), true);
      });

      // Unsupported runtime architecture returns strict false and rejects open().
      await withProcessArch("riscv64", async () => {
        const unsupported = createOpenCodePlugin(makeHostContext({ hostDir: tempDir }));
        assert.strictEqual(await unsupported.installed(), false);
        await assert.rejects(
          () =>
            unsupported.open({
              signal: new AbortController().signal,
            }),
          /Unsupported OpenCode runtime architecture/i,
        );
      });

      // Default host process.arch uses strictly contract-shaped factory context.
      const defaultArchPlugin = createOpenCodePlugin(makeHostContext({ hostDir: tempDir }));
      const expectedArch = resolveArchitecture(process.arch);
      assert.strictEqual(await defaultArchPlugin.installed(), expectedArch !== null);
    } finally {
      await rm(tempDir, { recursive: true, force: true });
    }
  });

  it("resolves /opt/ontoplato-engine sandbox paths per architecture and sorts tools with host helper", async () => {
    for (const [nodeArch, arch] of [
      ["x64", "amd64"],
      ["arm64", "arm64"],
    ]) {
      await withProcessArch(nodeArch, async () => {
        let sortCalls = 0;
        const plugin = createOpenCodePlugin(
          makeHostContext({
            helpers: {
              sortToolDeclarations(tools) {
                sortCalls += 1;
                return hostSortToolDeclarations(tools);
              },
              toolSurfaceSignature: () => "sig",
            },
          }),
        );
        const harness = createMockHarness(plugin, (call, reply) => {
          if (call.method === "POST" && call.path === "/api/session") {
            reply(200, { data: { id: `ses_${arch}` } });
            return;
          }
          reply(404, { message: "not found" });
        });

        const session = await harness.open(null);
        try {
          assert.equal(session.engineRef, `ses_${arch}`);
          assert.equal(session.steer, undefined);
          assert.equal(sortCalls, 1);
          assert.deepEqual(harness.spawnCalls, [
            {
              command: "/usr/local/bin/node",
              args: ["/opt/ontoplato-engine/launch.mjs"],
              env: {},
            },
          ]);
          assert.equal(harness.initFrames.length, 1);
          assert.equal(harness.initFrames[0].binary, `/opt/ontoplato-engine/bin/linux-${arch}/opencode`);
          assert.equal(harness.initFrames[0].pluginDirectory, "/opt/ontoplato-engine/bridge-plugin");
          assert.deepEqual(
            harness.initFrames[0].tools.map((t) => t.name),
            ["platform_probe", "z_tool"],
          );
        } finally {
          await session.close();
        }
      });
    }
  });

  it("throws host-injected NativeSessionMissing on 404 resume, propagates non-404 errors, and switches model when changed", async () => {
    const plugin = createOpenCodePlugin(makeHostContext());

    // 404 -> instanceof HostNativeSessionMissing
    const missingHarness = createMockHarness(plugin, (_call, reply) => reply(404, { message: "gone" }));
    await assert.rejects(
      () => missingHarness.open("ses_missing"),
      (err) => err instanceof HostNativeSessionMissing,
    );

    // 500 -> OpenCodeHttpError (not NativeSessionMissing)
    const errorHarness = createMockHarness(plugin, (_call, reply) => reply(500, { message: "db error" }));
    await assert.rejects(
      () => errorHarness.open("ses_error"),
      (err) => err instanceof OpenCodeHttpError && err.status === 500 && !(err instanceof HostNativeSessionMissing),
    );

    // Model switch on resume
    const resumeHarness = createMockHarness(plugin, (call, reply) => {
      if (call.method === "GET" && call.path === "/api/session/ses_resume") {
        reply(200, { data: { id: "ses_resume", model: { providerID: "ontomato", id: "old-model" } } });
        return;
      }
      if (call.method === "POST" && call.path === "/api/session/ses_resume/model") {
        reply(200, { ok: true });
        return;
      }
      reply(404, { message: "unexpected" });
    });
    const session = await resumeHarness.open("ses_resume");
    try {
      assert.equal(session.engineRef, "ses_resume");
      const modelSwitch = resumeHarness.httpCalls.find((c) => c.path === "/api/session/ses_resume/model");
      assert.ok(modelSwitch);
      assert.deepEqual(modelSwitch.body, { model: { providerID: "ontomato", id: "conformance-lease" } });
    } finally {
      await session.close();
    }
  });

  it("replays recorded plain-answer fixture with reasoning, text, model_call boundaries, and per-call usage", async () => {
    const fixture = loadFixture("plain-answer.jsonl");
    const sessionId = fixture.find((e) => e.data?.sessionID)?.data.sessionID;
    const inboxId = fixture.find((e) => e.type === "session.inbox.delivered")?.data.inboxID;
    const facts = [];
    const events = new OpenCodeEvents(async (fact) => {
      facts.push(fact);
    }, sessionId);
    events.registerInput(inboxId, "opening-input");

    let terminal = null;
    for (const frame of fixture) {
      const result = await events.event(frame);
      if (result) terminal = result;
    }

    assert.deepEqual(terminal, { stopReason: "stop", errorMessage: null });
    assert.equal(facts.some((f) => f.type === "input_consumed" && f.inputId === "opening-input"), true);
    assert.equal(facts.some((f) => f.type === "model_call_start"), true);
    assert.equal(facts.some((f) => f.type === "thinking_end"), true);
    assert.equal(facts.some((f) => f.type === "text_end"), true);
    assert.equal(facts.some((f) => f.type === "model_call_end" && f.meta.stopReason === "stop"), true);

    const usages = facts.filter((f) => f.type === "usage");
    assert.ok(usages.length >= 1);
    for (const entry of usages) {
      assert.equal(entry.usage.total, null);
      const { input, output, cacheRead, cacheWrite, reasoning, totalTokens } = entry.usage.last;
      assert.equal(totalTokens, input + output + cacheRead + cacheWrite + reasoning);
    }
  });

  it("handles platform tool calls, partial updates, deferred flushing, and suppresses empty extra model_call_end", async () => {
    const plugin = createOpenCodePlugin(makeHostContext());
    const toolReplies = [];
    let sendSse;
    const harness = createMockHarness(
      plugin,
      (call, reply, send) => {
        sendSse = send;
        if (call.method === "POST" && call.path === "/api/session") {
          reply(200, { data: { id: "ses_tool" } });
          return;
        }
        if (call.method === "POST" && call.path === "/api/session/ses_tool/prompt") {
          reply(200, { ok: true });
          const inboxID = call.body.id;
          queueMicrotask(() => {
            send({ type: "sse", event: { type: "session.inbox.delivered", data: { sessionID: "ses_tool", inboxID } } });
            send({ type: "sse", event: { type: "session.step.started", data: { sessionID: "ses_tool", assistantMessageID: "msg_a1" } } });
            send({ type: "sse", event: { type: "session.tool.called", data: { sessionID: "ses_tool", id: "call_1", name: "platform_probe", input: { value: "42" } } } });
            // Tool starts before session.step.streamed -> must be deferred until streamed!
            send({ type: "tool_invoke", id: 7, callId: "call_1", toolName: "platform_probe", args: { value: "42" } });
          });
          return;
        }
        if (call.method === "GET" && call.path.startsWith("/api/experimental/job")) {
          reply(200, { data: [] });
          return;
        }
        reply(404, { message: "unexpected" });
      },
      (frame) => {
        toolReplies.push(frame);
        if (frame.type === "tool_result") {
          sendSse({ type: "sse", event: { type: "session.step.streamed", data: { sessionID: "ses_tool", assistantMessageID: "msg_a1" } } });
          sendSse({ type: "sse", event: { type: "session.tool.success", data: { sessionID: "ses_tool", id: "call_1", content: [{ type: "text", text: "ignored-raw" }] } } });
          sendSse({
            type: "sse",
            event: {
              type: "session.step.ended",
              data: { sessionID: "ses_tool", assistantMessageID: "msg_a1", finish: "tool-calls", tokens: { input: 10, output: 5 } },
            },
          });
          sendSse({ type: "sse", event: { type: "session.step.started", data: { sessionID: "ses_tool", assistantMessageID: "msg_a2" } } });
          sendSse({ type: "sse", event: { type: "session.text.delta", data: { sessionID: "ses_tool", assistantMessageID: "msg_a2", ordinal: 0, delta: "Done!" } } });
          sendSse({ type: "sse", event: { type: "session.text.ended", data: { sessionID: "ses_tool", assistantMessageID: "msg_a2", ordinal: 0, text: "Done!" } } });
          sendSse({ type: "sse", event: { type: "session.step.streamed", data: { sessionID: "ses_tool", assistantMessageID: "msg_a2" } } });
          sendSse({
            type: "sse",
            event: {
              type: "session.step.ended",
              data: { sessionID: "ses_tool", assistantMessageID: "msg_a2", finish: "stop", tokens: { input: 20, output: 8 } },
            },
          });
          sendSse({ type: "sse", event: { type: "session.execution.succeeded", data: { sessionID: "ses_tool" } } });
        }
      },
    );

    const session = await harness.open(null);
    try {
      const facts = [];
      const result = await session.startTurn({
        runId: "run-1",
        input: makeInput("in-1", "Run probe"),
        context: "Host context",
        host: {
          async emit(fact) {
            facts.push(fact);
          },
          async invokeTool(call) {
            assert.equal(call.toolName, "platform_probe");
            assert.deepEqual(call.args, { value: "42" });
            call.onUpdate({ text: "working..." });
            return {
              isError: false,
              result: {
                content: [{ type: "text", text: "authoritative-42" }],
                details: { data: { ok: true } },
              },
            };
          },
        },
      });

      assert.deepEqual(result, { stopReason: "stop", errorMessage: null });
      assert.ok(toolReplies.some((r) => r.type === "tool_progress" && r.id === 7));
      assert.ok(toolReplies.some((r) => r.type === "tool_result" && r.id === 7 && r.isError === false));

      const types = facts.map((f) => f.type);
      const startIdx = types.indexOf("tool_start");
      const updateIdx = types.indexOf("tool_update");
      const endIdx = types.indexOf("tool_end");
      assert.ok(startIdx >= 0 && updateIdx > startIdx && endIdx > updateIdx);

      // Step 1 had tool_start -> no model_call_end for step 1; step 2 has the sole model_call_end.
      assert.equal(facts.filter((f) => f.type === "model_call_end").length, 1);
      const toolEnd = facts[endIdx];
      assert.deepEqual(toolEnd.result.content, [{ type: "text", text: "authoritative-42" }]);
    } finally {
      await session.close();
    }
  });

  it("interrupts cleanly via POST /interrupt?resume=false, cancels background jobs, and leaves interrupted tools open", async () => {
    const plugin = createOpenCodePlugin(makeHostContext());
    const cancelledJobs = [];
    let toolStartedResolve;
    const toolStarted = new Promise((r) => {
      toolStartedResolve = r;
    });
    let sendSse;
    const harness = createMockHarness(plugin, (call, reply, send) => {
      sendSse = send;
      if (call.method === "POST" && call.path === "/api/session") {
        reply(200, { data: { id: "ses_cancel" } });
        return;
      }
      if (call.method === "POST" && call.path === "/api/session/ses_cancel/prompt") {
        reply(200, { ok: true });
        queueMicrotask(() => {
          send({ type: "sse", event: { type: "session.inbox.delivered", data: { sessionID: "ses_cancel", inboxID: call.body.id } } });
          send({ type: "sse", event: { type: "session.step.started", data: { sessionID: "ses_cancel", assistantMessageID: "msg_c1" } } });
          send({ type: "sse", event: { type: "session.tool.called", data: { sessionID: "ses_cancel", id: "call_c1", name: "platform_probe", input: { value: "slow" } } } });
          send({ type: "sse", event: { type: "session.step.streamed", data: { sessionID: "ses_cancel", assistantMessageID: "msg_c1" } } });
          send({ type: "tool_invoke", id: 1, callId: "call_c1", toolName: "platform_probe", args: { value: "slow" } });
        });
        return;
      }
      if (call.method === "POST" && call.path === "/api/session/ses_cancel/interrupt?resume=false") {
        reply(200, { interrupted: true });
        queueMicrotask(() => {
          send({
            type: "sse",
            event: {
              type: "session.tool.failed",
              data: { sessionID: "ses_cancel", id: "call_c1", error: { type: "aborted", message: "Aborted" } },
            },
          });
          send({ type: "sse", event: { type: "session.execution.interrupted", data: { sessionID: "ses_cancel", reason: "user" } } });
        });
        return;
      }
      if (call.method === "GET" && call.path === "/api/experimental/job?sessionID=ses_cancel&descendants=true") {
        reply(200, {
          data: [
            { id: "job_run", status: "running" },
            { id: "job_done", status: "completed" },
          ],
        });
        return;
      }
      if (call.method === "POST" && call.path === "/api/experimental/job/job_run/cancel") {
        cancelledJobs.push("job_run");
        reply(200, { ok: true });
        return;
      }
      reply(404, { message: `unexpected ${call.method} ${call.path}` });
    });

    const session = await harness.open(null);
    try {
      const facts = [];
      const turnPromise = session.startTurn({
        runId: "run-cancel",
        input: makeInput("in-cancel", "Slow tool"),
        context: null,
        host: {
          async emit(fact) {
            facts.push(fact);
          },
          invokeTool({ signal }) {
            toolStartedResolve();
            return new Promise((_resolve, reject) => {
              signal.addEventListener("abort", () => reject(new Error("aborted")), { once: true });
            });
          },
        },
      });

      await toolStarted;
      await session.interrupt();
      const result = await turnPromise;

      assert.deepEqual(result, { stopReason: "aborted", errorMessage: null });
      assert.equal(facts.filter((f) => f.type === "tool_start").length, 1);
      assert.equal(facts.filter((f) => f.type === "tool_end").length, 0);
      assert.deepEqual(cancelledJobs, ["job_run"]);
      assert.equal(harness.killCount(), 0);
      assert.ok(sendSse);
    } finally {
      await session.close();
    }
  });

  it("handles tool descriptions, prompt payloads, compaction details, backgrounded shells, and strict validation", async () => {
    assert.deepEqual(describeOpenCodeTool("shell", { command: "ls -la" }), { kind: "command", command: "ls -la" });
    assert.deepEqual(describeOpenCodeTool("write", { path: "a.txt" }), { kind: "file_change", paths: ["a.txt"] });
    assert.deepEqual(describeOpenCodeTool("edit", { filePath: "b.txt" }), { kind: "file_change", paths: ["b.txt"] });
    assert.deepEqual(
      describeOpenCodeTool("patch", {
        patchText: "*** Begin Patch\n*** Add File: one.ts\n*** Update File: two.ts\n*** Move to: three.ts\n*** End Patch",
      }),
      { kind: "file_change", paths: ["one.ts", "two.ts", "three.ts"] },
    );
    assert.deepEqual(describeOpenCodeTool("read", { path: "a.txt" }), { kind: "other" });
    assert.equal(OPENCODE_NATIVE_TOOLS.length, 7);

    assert.equal(nativeMessageId("in:1/2", 3), "msg_onto_3_in_1_2");
    assert.deepEqual(
      promptPayload(
        {
          id: "in-img",
          context: "Input ctx",
          message: {
            role: "user",
            timestamp: 1,
            content: [
              { type: "text", text: "See image" },
              { type: "image", mimeType: "image/png", data: "AAAA" },
            ],
          },
        },
        "Turn ctx",
      ),
      {
        text: "Turn ctx\n\nInput ctx\n\nSee image",
        files: [{ uri: "data:image/png;base64,AAAA", name: "image-1.png" }],
      },
    );

    const facts = [];
    const events = new OpenCodeEvents(async (fact) => {
      facts.push(fact);
    }, "ses_edge");

    // Backgrounded shell (status: "running") must not emit tool_end.
    await events.event({ type: "session.step.started", data: { sessionID: "ses_edge", assistantMessageID: "m1" } });
    await events.event({ type: "session.tool.called", data: { sessionID: "ses_edge", id: "sh1", name: "shell", input: { command: "sleep 60" } } });
    await events.event({ type: "session.step.streamed", data: { sessionID: "ses_edge", assistantMessageID: "m1" } });
    await events.event({ type: "session.tool.progress", data: { sessionID: "ses_edge", id: "sh1", metadata: { output: "running\n" } } });
    await events.event({ type: "session.tool.success", data: { sessionID: "ses_edge", id: "sh1", content: [{ type: "text", text: "bg" }], metadata: { status: "running" } } });
    assert.equal(facts.filter((f) => f.type === "tool_end").length, 0);

    // Compaction start/end share one key and report per-call usage with total: null.
    await events.event({ type: "session.compaction.started", data: { sessionID: "ses_edge", reason: "auto" } });
    await events.event({ type: "session.compaction.ended", data: { sessionID: "ses_edge", tokens: { input: 50, output: 10 } } });
    const compactionDetails = facts.filter((f) => f.type === "detail" && f.detail.category === "compaction");
    assert.equal(compactionDetails.length, 2);
    assert.equal(compactionDetails[0].detail.key, compactionDetails[1].detail.key);

    // Reject malformed tool input (non-object) and empty tool content strictly.
    await assert.rejects(
      () =>
        events.event({
          type: "session.tool.called",
          data: { sessionID: "ses_edge", id: "bad_args", name: "shell", input: "not-an-object" },
        }),
      TypeError,
    );
    await events.event({ type: "session.tool.called", data: { sessionID: "ses_edge", id: "bad_res", name: "read", input: { path: "x" } } });
    await events.event({ type: "session.tool.progress", data: { sessionID: "ses_edge", id: "bad_res", metadata: { ontomatoStarted: true } } });
    await assert.rejects(
      () =>
        events.event({
          type: "session.tool.success",
          data: { sessionID: "ses_edge", id: "bad_res", content: [] },
        }),
      TypeError,
    );
  });

  it("runs real launch.mjs with a read-only engine payload dir and a mock OpenCode binary over FD 3", async () => {
    const tempRoot = await mkdtemp(join(tmpdir(), "opencode-launch-e2e-"));
    const engineDir = join(tempRoot, "engine-readonly");
    const workspaceDir = join(tempRoot, "workspace");
    const stateDir = join(tempRoot, "native");
    const sandboxTmpDir = join(tempRoot, "sandbox-tmp");
    const arch = resolveArchitecture(process.arch) ?? "amd64";

    async function unlockTree(dir) {
      await chmod(dir, 0o755).catch(() => undefined);
      const entries = await readdir(dir, { withFileTypes: true }).catch(() => []);
      for (const entry of entries) {
        const full = join(dir, entry.name);
        if (entry.isDirectory()) {
          await unlockTree(full);
        } else {
          await chmod(full, 0o644).catch(() => undefined);
        }
      }
    }

    try {
      await mkdir(workspaceDir, { recursive: true });
      await mkdir(stateDir, { recursive: true });
      await mkdir(sandboxTmpDir, { recursive: true });
      await cp(PAYLOAD_SRC_DIR, engineDir, { recursive: true });

      const binDir = join(engineDir, "bin", `linux-${arch}`);
      const mockBinary = join(binDir, "opencode");
      await mkdir(binDir, { recursive: true });

      // Mock OpenCode binary speaking the real serve --stdio HTTP/SSE/bridge protocol.
      const mockBinarySource = `#!${process.execPath}
const { createServer } = require("node:http");
const { readFile, unlink } = require("node:fs/promises");

(async () => {
  const config = JSON.parse(await readFile(process.env.OPENCODE_CONFIG, "utf8"));
  const bridgePluginEntry = config.plugins.find((p) => p && typeof p === "object" && p.options?.bridgeUrl);
  if (!bridgePluginEntry) throw new Error("Missing ontomato.bridge plugin entry in opencode.json");
  if (process.env.OPENCODE_DISABLE_PROJECT_CONFIG !== "1") throw new Error("OPENCODE_DISABLE_PROJECT_CONFIG missing");
  if (process.env.ONTOMATO_OPENCODE_GATEWAY_TOKEN !== "lease-secret") throw new Error("Gateway token mismatch");

  const bridgeUrl = bridgePluginEntry.options.bridgeUrl;
  const bridgeTokenFile = bridgePluginEntry.options.bridgeTokenFile;
  const bridgeToken = (await readFile(bridgeTokenFile, "utf8")).trim();
  await unlink(bridgeTokenFile);

  const expectedAuth = "Basic " + Buffer.from("opencode:" + process.env.OPENCODE_PASSWORD, "utf8").toString("base64");
  let sseRes = null;
  const sendSse = (event) => {
    if (sseRes && !sseRes.writableEnded) {
      sseRes.write("data: " + JSON.stringify(event) + "\\n\\n");
    }
  };

  const server = createServer(async (req, res) => {
    if (req.headers.authorization !== expectedAuth) {
      res.writeHead(401).end();
      return;
    }
    const url = new URL(req.url, "http://127.0.0.1");
    const chunks = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : null;

    if (req.method === "GET" && url.pathname === "/api/event") {
      res.writeHead(200, { "Content-Type": "text/event-stream" });
      sseRes = res;
      sendSse({ type: "server.connected", data: {} });
      return;
    }
    if (req.method === "GET" && url.pathname === "/api/plugin") {
      res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({
        data: [
          { id: "ontomato.bridge", state: "active" },
          { id: "opencode.config.provider", state: "active" },
          { id: "opencode.config.policy", state: "active" },
        ],
      }));
      return;
    }
    if (req.method === "GET" && url.pathname === "/api/model") {
      res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({
        data: [{ providerID: "ontomato", id: "lease-model" }],
      }));
      return;
    }
    if (req.method === "GET" && url.pathname === "/api/info") {
      res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ version: "2.5.1" }));
      return;
    }
    if (req.method === "POST" && url.pathname === "/api/session") {
      res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ data: { id: "ses_live" } }));
      return;
    }
    if (req.method === "GET" && url.pathname === "/api/experimental/job") {
      res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ data: [] }));
      return;
    }
    if (req.method === "POST" && url.pathname === "/api/session/ses_live/prompt") {
      res.writeHead(200, { "Content-Type": "application/json" }).end(JSON.stringify({ ok: true }));
      void (async () => {
        sendSse({ type: "session.inbox.delivered", data: { sessionID: "ses_live", inboxID: body.id } });
        sendSse({ type: "session.step.started", data: { sessionID: "ses_live", assistantMessageID: "msg_1" } });
        sendSse({ type: "session.tool.called", data: { sessionID: "ses_live", id: "tc_1", name: "echo_tool", input: { msg: "hi" } } });
        sendSse({ type: "session.step.streamed", data: { sessionID: "ses_live", assistantMessageID: "msg_1" } });
        const bridgeReply = await fetch(bridgeUrl + "/tool", {
          method: "POST",
          headers: { Authorization: "Bearer " + bridgeToken, "Content-Type": "application/json" },
          body: JSON.stringify({ callId: "tc_1", toolName: "echo_tool", args: { msg: "hi" } }),
        });
        const lines = (await bridgeReply.text()).trim().split("\\n").map((l) => JSON.parse(l));
        const settled = lines.find((l) => l.type === "result");
        sendSse({
          type: "session.tool.success",
          data: { sessionID: "ses_live", id: "tc_1", content: settled.content },
        });
        sendSse({
          type: "session.step.ended",
          data: { sessionID: "ses_live", assistantMessageID: "msg_1", finish: "stop", tokens: { input: 12, output: 6 } },
        });
        sendSse({ type: "session.execution.succeeded", data: { sessionID: "ses_live" } });
      })();
      return;
    }
    res.writeHead(404).end(JSON.stringify({ message: "not found: " + url.pathname }));
  });

  server.listen(0, "127.0.0.1", () => {
    const { port } = server.address();
    process.stdout.write(JSON.stringify({ url: "http://127.0.0.1:" + port }) + "\\n");
  });
  process.stdin.resume();
  process.stdin.on("end", () => {
    sseRes?.end();
    server.closeAllConnections?.();
    server.close(() => process.exit(0));
  });
})().catch((err) => {
  process.stderr.write(String(err && err.stack ? err.stack : err) + "\\n");
  process.exit(1);
});
`;
      await writeFile(mockBinary, mockBinarySource, { encoding: "utf8", mode: 0o755 });
      await chmod(mockBinary, 0o755);

      // Lock the entire engine payload directory read-only to verify launch.mjs never writes to it.
      async function lockReadOnly(dir) {
        for (const entry of await readdir(dir, { withFileTypes: true })) {
          const full = join(dir, entry.name);
          if (entry.isDirectory()) {
            await lockReadOnly(full);
          } else {
            const info = await stat(full);
            await chmod(full, (info.mode & 0o111) !== 0 ? 0o555 : 0o444);
          }
        }
        await chmod(dir, 0o555);
      }
      await lockReadOnly(engineDir);

      // Use real sandbox path contract (`/opt/ontoplato-engine`) in plugin factory and map to temp engineDir in test sandbox.
      const plugin = createOpenCodePlugin(
        makeHostContext({
          hostDir: engineDir,
          sandboxDir: "/opt/ontoplato-engine",
        }),
      );
      assert.strictEqual(await plugin.installed(), true);

      const session = await plugin.open({
        sessionId: "live-session",
        domainId: "domain",
        engineRef: null,
        previousContext: null,
        sandbox: {
          spawn(command, args, env) {
            assert.equal(command, "/usr/local/bin/node");
            assert.deepEqual(args, ["/opt/ontoplato-engine/launch.mjs"]);
            const hostEntrypoint = join(engineDir, "launch.mjs");
            const child = spawn(process.execPath, [hostEntrypoint], {
              env: { ...process.env, ...env, TMPDIR: sandboxTmpDir },
              stdio: ["pipe", "pipe", "pipe", "pipe"],
            });
            const rawChannel = child.stdio[3];
            // Intercept the init frame only to translate the virtual /opt/ontoplato-engine mount path to host temp dir.
            const proxy = new Duplex({
              read() {},
              write(chunk, _encoding, callback) {
                const text = chunk.toString("utf8");
                const rewritten = text.replaceAll(posix.join("/opt/ontoplato-engine"), engineDir);
                rawChannel.write(rewritten, "utf8", callback);
              },
              final(callback) {
                rawChannel.end(callback);
              },
            });
            rawChannel.on("data", (chunk) => proxy.push(chunk));
            rawChannel.on("end", () => proxy.push(null));
            rawChannel.on("error", (err) => proxy.destroy(err));

            const exited = new Promise((resolve) => {
              child.once("close", (code) => resolve(code));
            });
            return {
              stdin: child.stdin,
              stdout: child.stdout,
              stderr: child.stderr,
              channel: proxy,
              exited,
              kill() {
                child.kill("SIGTERM");
              },
            };
          },
        },
        model: {
          model: "lease-model",
          baseUrl: "http://127.0.0.1:9999/v1",
          contextWindow: 128000,
          maxOutputTokens: 4096,
          token: "lease-secret",
        },
        directories: { workspace: workspaceDir, state: stateDir, skills: [] },
        prompt: { system: "Read-only sandbox verification prompt." },
        engineTools: false,
        language: "en",
        tools: [
          {
            name: "echo_tool",
            description: "Echo input",
            parameters: { type: "object", properties: { msg: { type: "string" } }, required: ["msg"] },
          },
        ],
        limits: {
          timeoutSeconds: 60,
          cpuSeconds: 60,
          memoryBytes: 512 * 1024 * 1024,
          fileBytes: 64 * 1024 * 1024,
          processCount: 64,
        },
        signal: new AbortController().signal,
      });

      const facts = [];
      let invokedToolArgs = null;
      try {
        const result = await session.startTurn({
          runId: "live-run",
          input: makeInput("in-live", "Say hello via echo_tool"),
          context: null,
          host: {
            async emit(fact) {
              facts.push(fact);
            },
            async invokeTool(call) {
              invokedToolArgs = call.args;
              return {
                isError: false,
                result: {
                  content: [{ type: "text", text: `echo:${call.args.msg}` }],
                  details: {},
                },
              };
            },
          },
        });
        assert.deepEqual(result, { stopReason: "stop", errorMessage: null });
        assert.deepEqual(invokedToolArgs, { msg: "hi" });
        const toolEnd = facts.find((f) => f.type === "tool_end");
        assert.ok(toolEnd);
        assert.deepEqual(toolEnd.result.content, [{ type: "text", text: "echo:hi" }]);
      } finally {
        await session.close();
      }

      // Ephemeral run dir must be cleaned up on close, and persistent state must only contain xdg-data.
      const remainingTmp = await readdir(sandboxTmpDir);
      assert.deepEqual(remainingTmp, []);
      const stateEntries = await readdir(stateDir);
      assert.deepEqual(stateEntries, ["xdg-data"]);
    } finally {
      await unlockTree(engineDir);
      await rm(tempRoot, { recursive: true, force: true });
    }
  });

  it("rejects assemble.sh when EXPECTED_VERSION or --expected-version does not match sources.lock", async () => {
    const tempRoot = await mkdtemp(join(tmpdir(), "opencode-assemble-ver-"));
    const dest = join(tempRoot, "payload");
    const assembleScript = join(ENGINE_ROOT, "assemble.sh");
    try {
      await assert.rejects(
        () => execFileAsync("bash", [assembleScript, "--expected-version", "2.5.2", dest]),
        (err) => {
          assert.notEqual(err.code, 0);
          assert.match(String(err.stderr), /Version mismatch in .*sources\.lock.*found 2\.5\.1, expected 2\.5\.2/u);
          return true;
        },
      );
      await assert.rejects(
        () =>
          execFileAsync("bash", [assembleScript, dest], {
            env: { ...process.env, EXPECTED_VERSION: "9.9.9" },
          }),
        (err) => {
          assert.notEqual(err.code, 0);
          assert.match(String(err.stderr), /Version mismatch in .*sources\.lock.*found 2\.5\.1, expected 9\.9\.9/u);
          return true;
        },
      );
    } finally {
      await rm(tempRoot, { recursive: true, force: true });
    }
  });
});
