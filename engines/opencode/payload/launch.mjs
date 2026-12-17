import { spawn } from "node:child_process";
import { createHash, randomBytes, timingSafeEqual } from "node:crypto";
import { createServer } from "node:http";
import { chmod, mkdir, mkdtemp, realpath, rm, writeFile } from "node:fs/promises";
import { Socket } from "node:net";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";

// Sandbox-side launcher: starts `opencode serve --stdio` on loopback, bridges HTTP + SSE and
// in-process platform tool calls to the runtime exclusively over FD 3, and shuts down cleanly.
const channel = new Socket({ fd: 3, readable: true, writable: true });
let shuttingDown = false;
let opencodeUrl = "";
let opencodeAuth = "";
let ephemeralRunDir = "";
let serverProcess;
let bridgeServer;
const sseAbort = new AbortController();
const pendingTools = new Map();
let nextToolRequestId = 0;

function send(frame) {
  if (!channel.destroyed && channel.writable) {
    channel.write(JSON.stringify(frame) + "\n");
  }
}

function secretEqual(actual, expected) {
  const a = createHash("sha256").update(actual).digest();
  const b = createHash("sha256").update(expected).digest();
  return timingSafeEqual(a, b);
}

async function shutdown(exitCode = 0) {
  if (shuttingDown) return;
  shuttingDown = true;
  sseAbort.abort();
  for (const entry of pendingTools.values()) {
    try {
      entry.res.end();
    } catch {
      /* ignore */
    }
  }
  pendingTools.clear();
  if (bridgeServer) {
    try {
      bridgeServer.close();
      bridgeServer.closeAllConnections?.();
    } catch {
      /* ignore */
    }
  }
  if (serverProcess && serverProcess.exitCode === null && serverProcess.signalCode === null) {
    try {
      serverProcess.stdin.end();
    } catch {
      /* ignore */
    }
    await Promise.race([
      new Promise((resolve) => serverProcess.once("exit", resolve)),
      new Promise((resolve) =>
        setTimeout(() => {
          try {
            serverProcess.kill("SIGTERM");
          } catch {
            /* ignore */
          }
          resolve();
        }, 2000),
      ),
    ]);
    if (serverProcess.exitCode === null && serverProcess.signalCode === null) {
      try {
        serverProcess.kill("SIGKILL");
      } catch {
        /* ignore */
      }
    }
  }
  if (ephemeralRunDir) {
    const dirToRemove = ephemeralRunDir;
    ephemeralRunDir = "";
    for (const subdir of ["home", "xdg-config", "config-dir"]) {
      await chmod(join(dirToRemove, subdir), 0o700).catch(() => undefined);
    }
    await rm(dirToRemove, { recursive: true, force: true }).catch(() => undefined);
  }
  process.exit(exitCode);
}

process.on("SIGTERM", () => { void shutdown(0); });
process.on("SIGINT", () => { void shutdown(0); });
channel.on("end", () => { void shutdown(0); });
channel.on("close", () => { void shutdown(0); });
channel.on("error", () => { void shutdown(1); });

async function startBridgeServer(bridgeToken) {
  const expectedHeader = `Bearer ${bridgeToken}`;
  const server = createServer(async (req, res) => {
    const authHeader = typeof req.headers.authorization === "string" ? req.headers.authorization : "";
    if (!authHeader || !secretEqual(authHeader, expectedHeader)) {
      res.writeHead(401).end();
      return;
    }
    if (req.method !== "POST" || req.url !== "/tool") {
      res.writeHead(404).end();
      return;
    }
    let bodyText;
    try {
      const chunks = [];
      for await (const chunk of req) chunks.push(chunk);
      bodyText = Buffer.concat(chunks).toString("utf8");
    } catch {
      res.writeHead(400).end();
      return;
    }
    let payload;
    try {
      payload = JSON.parse(bodyText);
    } catch {
      res.writeHead(400).end();
      return;
    }
    if (
      !payload ||
      typeof payload !== "object" ||
      Array.isArray(payload) ||
      typeof payload.callId !== "string" ||
      !payload.callId ||
      typeof payload.toolName !== "string" ||
      !payload.toolName ||
      !payload.args ||
      typeof payload.args !== "object" ||
      Array.isArray(payload.args)
    ) {
      res.writeHead(400).end();
      return;
    }
    const id = ++nextToolRequestId;
    res.writeHead(200, { "Content-Type": "application/x-ndjson" });
    res.flushHeaders?.();
    pendingTools.set(id, { res });
    req.on("close", () => {
      if (pendingTools.delete(id)) {
        send({ type: "tool_abort", id });
      }
    });
    send({
      type: "tool_invoke",
      id,
      callId: payload.callId,
      toolName: payload.toolName,
      args: payload.args,
    });
  });
  await new Promise((resolve, reject) => {
    server.once("error", reject);
    server.listen(0, "127.0.0.1", () => {
      server.off("error", reject);
      resolve();
    });
  });
  const address = server.address();
  if (!address || typeof address === "string") {
    throw new Error("Bridge server did not bind a TCP port");
  }
  bridgeServer = server;
  return `http://127.0.0.1:${address.port}`;
}

async function opencodeRequest(method, path, body) {
  const response = await fetch(`${opencodeUrl}${path}`, {
    method,
    headers: {
      Authorization: opencodeAuth,
      ...(body !== undefined ? { "Content-Type": "application/json" } : {}),
    },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  const text = await response.text();
  let parsed = null;
  if (text) {
    try {
      parsed = JSON.parse(text);
    } catch {
      parsed = text;
    }
  }
  return { status: response.status, body: parsed };
}

async function waitForActivation(workspace, modelId) {
  const locationQuery = `location[directory]=${encodeURIComponent(workspace)}`;
  const deadline = Date.now() + 20_000;
  let lastState = "";
  while (Date.now() < deadline && !shuttingDown) {
    const [plugins, models] = await Promise.all([
      opencodeRequest("GET", `/api/plugin?${locationQuery}`),
      opencodeRequest("GET", `/api/model?${locationQuery}`),
    ]);
    const pluginList = Array.isArray(plugins.body?.data) ? plugins.body.data : [];
    const modelList = Array.isArray(models.body?.data) ? models.body.data : [];
    const bridge = pluginList.find((entry) => entry.id === "ontomato.bridge");
    const bridgeStatus = typeof bridge?.state === "string" ? bridge.state : bridge?.state?.status;
    if (bridgeStatus === "error" || bridge?.state?.error || bridge?.error) {
      throw new Error(
        `OpenCode bridge plugin failed to activate: ${bridge?.state?.error ?? bridge?.error ?? "unknown error"}`,
      );
    }
    const isActive = (entry) => (typeof entry?.state === "string" ? entry.state : entry?.state?.status) === "active";
    const providerReady = pluginList.some((entry) => entry.id === "opencode.config.provider" && isActive(entry));
    const policyReady = pluginList.some((entry) => entry.id === "opencode.config.policy" && isActive(entry));
    const hasModel = modelList.some((entry) => entry.providerID === "ontomato" && entry.id === modelId);
    if (bridgeStatus === "active" && providerReady && policyReady && hasModel) return;
    lastState = `bridge=${bridgeStatus ?? "absent"} provider=${providerReady} policy=${policyReady} model=${hasModel}`;
    await new Promise((resolve) => setTimeout(resolve, 100));
  }
  throw new Error(`Timed out waiting for OpenCode plugins and model activation (${lastState})`);
}

async function startEventStream() {
  const response = await fetch(`${opencodeUrl}/api/event`, {
    headers: {
      Authorization: opencodeAuth,
      Accept: "text/event-stream",
    },
    signal: sseAbort.signal,
  });
  if (!response.ok || !response.body) {
    throw new Error(`OpenCode event stream failed with HTTP ${response.status}`);
  }
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let connectedResolve;
  let connectedReject;
  const connected = new Promise((resolve, reject) => {
    connectedResolve = resolve;
    connectedReject = reject;
  });
  let isConnected = false;

  void (async () => {
    let buffer = "";
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        buffer += decoder.decode(value, { stream: true });
        let boundary;
        while ((boundary = buffer.indexOf("\n\n")) !== -1) {
          const block = buffer.slice(0, boundary);
          buffer = buffer.slice(boundary + 2);
          const dataLines = [];
          for (const rawLine of block.split(/\r?\n/)) {
            if (rawLine.startsWith("data:")) {
              dataLines.push(rawLine.slice(5).trimStart());
            }
          }
          if (dataLines.length === 0) continue;
          const event = JSON.parse(dataLines.join("\n"));
          if (event.type === "server.connected" && !isConnected) {
            isConnected = true;
            connectedResolve();
            continue;
          }
          send({ type: "sse", event });
        }
      }
      if (!shuttingDown) {
        const error = new Error("OpenCode SSE event stream closed unexpectedly");
        if (!isConnected) connectedReject(error);
        else {
          send({ type: "error", message: error.message });
          void shutdown(1);
        }
      }
    } catch (error) {
      if (!shuttingDown) {
        const message = error instanceof Error ? error.message : String(error);
        if (!isConnected) connectedReject(new Error(message));
        else {
          send({ type: "error", message });
          void shutdown(1);
        }
      }
    }
  })();

  await connected;
}

async function initialize(init) {
  const { binary, pluginDirectory, directories, model, prompt, tools, engineTools } = init;
  const workspace = await realpath(directories.workspace);
  const state = directories.state;
  const resolvedPluginDir = await realpath(pluginDirectory);

  // Persistent session SQLite data lives solely under directories.state/xdg-data. OpenCode
  // never loads config or plugins from XDG_DATA_HOME (packages/core/src/config/discovery.ts).
  // All config, home, and runtime directories are generated fresh per launch in an ephemeral
  // directory outside directories.state and removed on shutdown so tool writes cannot persist
  // config or plugins across resumes.
  const xdgData = join(state, "xdg-data");
  const baseTmpDir = process.env.TMPDIR || tmpdir();
  await Promise.all([
    mkdir(xdgData, { recursive: true }),
    mkdir(baseTmpDir, { recursive: true }),
  ]);

  const runDir = await mkdtemp(join(baseTmpDir, "ontomato-opencode-run-"));
  ephemeralRunDir = runDir;
  await chmod(runDir, 0o700);
  const homeDir = join(runDir, "home");
  const xdgConfig = join(runDir, "xdg-config");
  const xdgCache = join(runDir, "xdg-cache");
  const xdgState = join(runDir, "xdg-state");
  const configDir = join(runDir, "config-dir");
  const tmpDir = join(runDir, "tmp");
  await Promise.all([
    mkdir(homeDir, { recursive: true, mode: 0o700 }),
    mkdir(xdgConfig, { recursive: true, mode: 0o700 }),
    mkdir(xdgCache, { recursive: true, mode: 0o700 }),
    mkdir(xdgState, { recursive: true, mode: 0o700 }),
    mkdir(configDir, { recursive: true, mode: 0o700 }),
    mkdir(tmpDir, { recursive: true, mode: 0o700 }),
  ]);

  const bridgeToken = randomBytes(32).toString("base64url");
  const bridgeUrl = await startBridgeServer(bridgeToken);
  // Hand the bridge token to the in-process plugin via a one-time 0600 file in the ephemeral
  // run dir that the plugin unlinks during startup (before any session or tool runs), so it
  // never sits in opencode.json, persistent state, or any child tool environment.
  const bridgeTokenFile = join(runDir, `.bridge-token-${randomBytes(8).toString("hex")}`);
  await writeFile(bridgeTokenFile, bridgeToken, { encoding: "utf8", mode: 0o600 });

  const promptFile = join(runDir, "platform-prompt.md");
  await writeFile(promptFile, prompt.system, { encoding: "utf8", mode: 0o400 });

  const modelLimit = {
    context: model.contextWindow,
    ...(model.maxOutputTokens !== null ? { output: model.maxOutputTokens } : {}),
  };

  const configPath = join(runDir, "opencode.json");
  const config = {
    update: "disable",
    share: "disabled",
    automations: false,
    snapshots: false,
    warming: false,
    lsp: false,
    formatter: false,
    compaction: {
      auto: true,
      background: false,
    },
    permissions: [
      { action: "*", resource: "*", effect: "allow" },
      { action: "execute", resource: "*", effect: "deny" },
    ],
    instructions: [promptFile],
    model: `ontomato/${model.model}`,
    agents: {
      general: { disabled: true },
      explore: { disabled: true },
    },
    plugins: [
      "-opencode.plan",
      "-opencode.goal",
      "-opencode.home-memory",
      "-opencode.command",
      "-opencode.warming",
      "-opencode.skill",
      "-opencode.websearch.opencode",
      "-opencode.websearch.exa",
      {
        package: resolvedPluginDir,
        options: {
          bridgeUrl,
          bridgeTokenFile,
          engineTools,
          tools,
        },
      },
    ],
    policies: [
      { action: "provider.use", resource: "*", effect: "deny" },
      { action: "provider.use", resource: "ontomato", effect: "allow" },
      { action: "websearch.use", resource: "*", effect: "deny" },
      { action: "mcp.use", resource: "*", effect: "deny" },
    ],
    providers: {
      ontomato: {
        name: "Ontomato",
        package: "@opencode/ai/providers/openai-compatible",
        env: ["ONTOMATO_OPENCODE_GATEWAY_TOKEN"],
        settings: {
          baseURL: model.baseUrl,
        },
        models: {
          [model.model]: {
            name: model.model,
            modelID: model.model,
            limit: modelLimit,
            capabilities: {
              tools: true,
              input: ["text", "image"],
              output: ["text"],
            },
          },
        },
      },
    },
  };
  await writeFile(configPath, JSON.stringify(config, null, 2), { encoding: "utf8", mode: 0o400 });
  // Lock generated config/home directories read-only for the lifetime of this launch.
  await Promise.all([
    chmod(configDir, 0o500),
    chmod(xdgConfig, 0o500),
    chmod(homeDir, 0o500),
  ]);

  const password = randomBytes(32).toString("base64url");
  opencodeAuth = `Basic ${Buffer.from(`opencode:${password}`, "utf8").toString("base64")}`;

  const childEnv = {
    ...process.env,
    HOME: homeDir,
    TMPDIR: tmpDir,
    XDG_CONFIG_HOME: xdgConfig,
    XDG_DATA_HOME: xdgData,
    XDG_CACHE_HOME: xdgCache,
    XDG_STATE_HOME: xdgState,
    OPENCODE_CONFIG_DIR: configDir,
    OPENCODE_CONFIG: configPath,
    OPENCODE_DISABLE_PROJECT_CONFIG: "1",
    OPENCODE_DISABLE_CLAUDE_CODE: "1",
    OPENCODE_DISABLE_MODELS_FETCH: "1",
    OPENCODE_DISABLE_FILEWATCHER: "1",
    OPENCODE_PASSWORD: password,
    ONTOMATO_OPENCODE_GATEWAY_TOKEN: model.token,
  };
  delete childEnv.OPENCODE_SERVER_PASSWORD;
  delete childEnv.OPENCODE_CONFIG_CONTENT;

  try {
    const child = spawn(binary, ["serve", "--stdio", "--hostname", "127.0.0.1", "--port", "0"], {
      cwd: workspace,
      env: childEnv,
      stdio: ["pipe", "pipe", "pipe"],
    });
    serverProcess = child;
    let stderrTail = "";
    child.stderr.setEncoding("utf8").on("data", (chunk) => {
      stderrTail = (stderrTail + chunk).slice(-4096);
      process.stderr.write(chunk);
    });

    opencodeUrl = await new Promise((resolve, reject) => {
      let stdoutBuf = "";
      const timer = setTimeout(() => {
        reject(new Error(`OpenCode server startup timed out${stderrTail ? `: ${stderrTail.trim()}` : ""}`));
      }, 20_000);
      const finish = (error, url) => {
        clearTimeout(timer);
        if (error) reject(error);
        else resolve(url);
      };
      child.once("error", (error) => finish(error));
      child.once("exit", (code, signal) => {
        finish(new Error(`OpenCode server exited during startup (${signal ?? code})${stderrTail ? `: ${stderrTail.trim()}` : ""}`));
      });
      child.stdout.setEncoding("utf8").on("data", (chunk) => {
        stdoutBuf += chunk;
        const lines = stdoutBuf.split(/\r?\n/);
        stdoutBuf = (lines.pop() ?? "").slice(-8192);
        for (const line of lines) {
          const trimmed = line.trim();
          if (!trimmed.startsWith("{")) continue;
          try {
            const parsed = JSON.parse(trimmed);
            if (typeof parsed.url === "string") {
              finish(undefined, parsed.url);
              return;
            }
          } catch {
            /* ignore non-JSON stdout lines */
          }
        }
      });
    });

    child.once("exit", (code, signal) => {
      if (!shuttingDown) {
        send({ type: "error", message: `OpenCode server exited (${signal ?? code})` });
        void shutdown(1);
      }
    });

    await startEventStream();
    await waitForActivation(workspace, model.model);
  } finally {
    await rm(bridgeTokenFile, { force: true }).catch(() => undefined);
  }

  const info = await opencodeRequest("GET", "/api/info");
  const version = typeof info.body?.version === "string" ? info.body.version : "unknown";
  send({ type: "ready", version, workspace });
}

let initialized = false;
createInterface({ input: channel }).on("line", (line) => {
  if (!line.trim()) return;
  let frame;
  try {
    frame = JSON.parse(line);
  } catch (error) {
    send({ type: "error", message: `Invalid host frame: ${error instanceof Error ? error.message : String(error)}` });
    void shutdown(1);
    return;
  }

  if (frame.type === "init") {
    if (initialized) return;
    initialized = true;
    void initialize(frame.data).catch((error) => {
      send({ type: "error", message: error instanceof Error ? error.message : String(error) });
      void shutdown(1);
    });
    return;
  }

  if (frame.type === "http") {
    void opencodeRequest(frame.method, frame.path, frame.body)
      .then((result) => send({ type: "http_result", id: frame.id, status: result.status, body: result.body }))
      .catch((error) =>
        send({
          type: "http_result",
          id: frame.id,
          status: 500,
          body: { message: error instanceof Error ? error.message : String(error) },
        }),
      );
    return;
  }

  if (frame.type === "tool_progress") {
    const entry = pendingTools.get(frame.id);
    if (entry && !entry.res.writableEnded) {
      entry.res.write(JSON.stringify({ type: "progress", partialResult: frame.partialResult }) + "\n");
    }
    return;
  }

  if (frame.type === "tool_result") {
    const entry = pendingTools.get(frame.id);
    if (entry) {
      pendingTools.delete(frame.id);
      if (!entry.res.writableEnded) {
        entry.res.end(
          JSON.stringify({
            type: "result",
            isError: frame.isError,
            content: frame.content,
            details: frame.details,
          }) + "\n",
        );
      }
    }
    return;
  }

  if (frame.type === "tool_cancel") {
    const entry = pendingTools.get(frame.id);
    if (entry) {
      pendingTools.delete(frame.id);
      if (!entry.res.writableEnded) {
        entry.res.end(JSON.stringify({ type: "cancelled" }) + "\n");
      }
    }
  }
});
