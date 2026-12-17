import { constants } from "node:fs";
import { access, stat } from "node:fs/promises";
import { join, posix } from "node:path";
import { describeOpenCodeTool, OPENCODE_NATIVE_TOOLS, OpenCodeEvents } from "./events.mjs";
import { nativeMessageId, promptPayload } from "./items.mjs";
import { deferred, OpenCodeHttpError, OpenCodeTransport } from "./transport.mjs";
import {
  assertBoolean,
  assertNonEmptyString,
  assertPlainObject,
  assertString,
} from "./validate.mjs";

const EXPECTED_API_VERSION = 1;
const SANDBOX_NODE_BINARY = "/usr/local/bin/node";

const errorMessage = (error) => (error instanceof Error ? error.message : String(error));

/** Normalize Node/OS/market architecture labels to the dual-arch binary directory vocabulary. */
export function resolveArchitecture(arch) {
  if (typeof arch !== "string") return null;
  const normalized = arch.trim().toLowerCase();
  if (normalized === "x64" || normalized === "amd64") return "amd64";
  if (normalized === "arm64" || normalized === "aarch64") return "arm64";
  return null;
}

function parseSessionData(raw) {
  const root = assertPlainObject(raw, "OpenCode session response");
  const data = assertPlainObject(root.data, "OpenCode session response.data");
  const id = assertString(data.id, "OpenCode session response.data.id");
  let model = null;
  if (data.model !== undefined && data.model !== null) {
    const rawModel = assertPlainObject(data.model, "OpenCode session response.data.model");
    model = {
      providerID: assertString(rawModel.providerID, "OpenCode session response.data.model.providerID"),
      id: assertString(rawModel.id, "OpenCode session response.data.model.id"),
    };
  }
  return { data: { id, model } };
}

function parseJobs(raw) {
  const root = assertPlainObject(raw, "OpenCode jobs response");
  if (!Array.isArray(root.data)) {
    throw new TypeError("Expected OpenCode jobs response.data to be an array");
  }
  const jobs = root.data.map((entry, index) => {
    const item = assertPlainObject(entry, `OpenCode jobs response.data[${index}]`);
    return {
      ...item,
      id: assertNonEmptyString(item.id, `OpenCode jobs response.data[${index}].id`),
      status: assertString(item.status, `OpenCode jobs response.data[${index}].status`),
    };
  });
  return { data: jobs };
}

function parseInterruptReply(raw) {
  const root = assertPlainObject(raw, "OpenCode interrupt response");
  return {
    interrupted: assertBoolean(root.interrupted, "OpenCode interrupt response.interrupted"),
  };
}

class OpenCodeSession {
  #active;
  #inputSequence = 0;
  #process;
  #transport;

  constructor(engineRef, process, transport) {
    this.engineRef = engineRef;
    this.#process = process;
    this.#transport = transport;
  }

  async startTurn(turn) {
    if (this.#active) throw new Error("OpenCode already has an active turn");
    const active = {
      host: turn.host,
      events: new OpenCodeEvents((fact) => turn.host.emit(fact), this.engineRef),
      terminal: deferred(),
      promptSubmitted: deferred(),
      calls: new Map(),
      abort: new AbortController(),
      order: Promise.resolve(),
      interruptHttp: undefined,
      interrupt: undefined,
      cleanup: undefined,
      promptState: "pending",
      ended: false,
    };
    // Prevent unhandled rejections if transport aborts while POST /prompt is still in flight.
    void active.terminal.promise.catch(() => undefined);
    this.#active = active;
    const openingNativeId = nativeMessageId(turn.input.id, ++this.#inputSequence);
    active.events.registerInput(openingNativeId, turn.input.id);

    const onTransportAbort = () => active.terminal.reject(this.#transport.signal.reason);
    this.#transport.signal.addEventListener("abort", onTransportAbort, { once: true });

    let promptError = null;
    try {
      try {
        await this.#transport.json("POST", `/api/session/${encodeURIComponent(this.engineRef)}/prompt`, {
          id: openingNativeId,
          ...promptPayload(turn.input, turn.context),
        });
        active.promptState = "admitted";
        active.promptSubmitted.resolve(true);
      } catch (error) {
        promptError = error;
        active.promptState = "failed";
        active.ended = true;
        active.abort.abort(error);
        active.promptSubmitted.resolve(false);
        throw error;
      }
      const result = await active.terminal.promise;
      await active.interrupt;
      await active.order;
      await Promise.allSettled([...active.calls.values()].map((call) => call.promise));
      await this.#cleanupTurn(active, result.stopReason !== "stop");
      return result;
    } catch (error) {
      active.ended = true;
      active.abort.abort(error);
      await active.interrupt?.catch(() => undefined);
      await Promise.allSettled([active.order, ...[...active.calls.values()].map((call) => call.promise)]);
      return {
        stopReason: active.interrupt && active.promptState !== "failed" ? "aborted" : "error",
        errorMessage: errorMessage(promptError ?? error),
      };
    } finally {
      this.#active = undefined;
      this.#transport.signal.removeEventListener("abort", onTransportAbort);
    }
  }

  async interrupt() {
    const active = this.#active;
    if (!active) return;
    // Mark interruption synchronously before any await so concurrent or newly arriving platform
    // tool calls never emit tool_start, invoke host tools, or tear down the transport.
    active.events.markInterrupted();
    active.interruptHttp ??= (async () => {
      if (active.promptState === "pending") {
        await active.promptSubmitted.promise;
      }
      if (active.promptState !== "admitted" || active.ended || this.#transport.signal.aborted) return false;
      return this.#sendInterrupt();
    })();
    active.interrupt ??= (async () => {
      await active.interruptHttp;
      active.abort.abort();
      if (active.promptState === "admitted" && !active.ended && !this.#transport.signal.aborted) {
        await active.terminal.promise.catch(() => undefined);
      }
      await active.order;
      await Promise.allSettled([...active.calls.values()].map((call) => call.promise));
      if (active.promptState === "admitted") {
        await this.#cleanupTurn(active, true);
      }
    })();
    await active.interrupt;
  }

  async close() {
    this.#process.kill();
    await this.#process.exited;
  }

  receiveSse(event) {
    const active = this.#active;
    if (!active) return;
    void this.#ordered(active, async () => {
      if (active.ended) return;
      const terminal = await active.events.event(event);
      if (terminal) {
        active.ended = true;
        active.abort.abort();
        active.terminal.resolve(terminal);
      }
    });
  }

  receiveToolInvoke(call) {
    const active = this.#active;
    if (!active || active.ended || active.abort.signal.aborted || active.interrupt !== undefined) {
      if (active?.interruptHttp) {
        const cancelPromise = (async () => {
          await active.interruptHttp.catch(() => undefined);
          if (!this.#transport.signal.aborted && !active.ended) {
            this.#transport.send({ type: "tool_cancel", id: call.id });
          }
        })().finally(() => active.calls.delete(call.id));
        active.calls.set(call.id, { abort: new AbortController(), promise: cancelPromise });
      } else if (!this.#transport.signal.aborted) {
        this.#transport.send({ type: "tool_cancel", id: call.id });
      }
      return;
    }
    const callAbort = new AbortController();
    const signal = AbortSignal.any([active.abort.signal, callAbort.signal]);
    let started = false;
    const ready = this.#ordered(active, async () => {
      if (active.ended || signal.aborted || active.interrupt !== undefined) return;
      started = await active.events.startTool(call.callId, call.toolName, call.args, true);
    });
    const promise = (async () => {
      await ready;
      if (!started || active.ended || signal.aborted || active.interrupt !== undefined) {
        active.events.dropDeferredTool(call.callId);
        if (active.interruptHttp) await active.interruptHttp.catch(() => undefined);
        if (!this.#transport.signal.aborted && !active.ended) {
          this.#transport.send({ type: "tool_cancel", id: call.id });
        }
        return;
      }
      try {
        const outcome = await active.host.invokeTool({
          toolCallId: call.callId,
          toolName: call.toolName,
          args: call.args,
          signal,
          onUpdate: (partialResult) => {
            if (signal.aborted || active.interrupt !== undefined) return;
            if (!this.#transport.signal.aborted) {
              this.#transport.send({ type: "tool_progress", id: call.id, partialResult });
            }
            void this.#ordered(active, () => active.events.progress(call.callId, partialResult));
          },
        });
        if (signal.aborted || active.interrupt !== undefined) {
          if (active.interruptHttp) await active.interruptHttp.catch(() => undefined);
          if (!this.#transport.signal.aborted && !active.ended) {
            this.#transport.send({ type: "tool_cancel", id: call.id });
          }
          return;
        }
        active.events.reply(call.callId, outcome);
        this.#transport.send({
          type: "tool_result",
          id: call.id,
          isError: outcome.isError,
          content: outcome.result.content,
          details: outcome.result.details,
        });
      } catch (error) {
        // When the runtime aborts its whole-turn signal, the platform tool may reject on the
        // same tick as (or one microtask before) `interrupt()`. Let native interruption settle
        // OpenCode cleanly without closing the transport or killing the engine process.
        if (!signal.aborted && active.interrupt === undefined) {
          await Promise.resolve();
        }
        if (signal.aborted || active.interrupt !== undefined) {
          if (active.interruptHttp) await active.interruptHttp.catch(() => undefined);
          if (!this.#transport.signal.aborted && !active.ended) {
            this.#transport.send({ type: "tool_cancel", id: call.id });
          }
          return;
        }
        if (!this.#transport.signal.aborted) this.#transport.send({ type: "tool_cancel", id: call.id });
        throw error;
      }
    })().finally(() => active.calls.delete(call.id));
    active.calls.set(call.id, { abort: callAbort, promise });
    void promise.catch((error) => this.#transport.fail(error));
  }

  receiveToolAbort(id) {
    this.#active?.calls.get(id)?.abort.abort();
  }

  #ordered(active, operation) {
    active.order = active.order.then(operation);
    void active.order.catch((error) => this.#transport.fail(error));
    return active.order;
  }

  async #sendInterrupt() {
    const reply = await this.#transport.http(
      "POST",
      `/api/session/${encodeURIComponent(this.engineRef)}/interrupt?resume=false`,
    );
    if (reply.status < 200 || reply.status >= 300) {
      throw new OpenCodeHttpError(
        reply.status,
        reply.body,
        `OpenCode POST /api/session/${this.engineRef}/interrupt?resume=false failed (${reply.status})`,
      );
    }
    return parseInterruptReply(reply.body).interrupted;
  }

  #cleanupTurn(active, cancelInbox) {
    active.cleanup ??= (async () => {
      if (cancelInbox) {
        await this.#cancelUndeliveredInbox(active);
      }
      await this.#cleanupBackgroundJobs();
    })();
    return active.cleanup;
  }

  async #cancelUndeliveredInbox(active) {
    if (this.#transport.signal.aborted) return;
    for (const nativeId of active.events.undeliveredInboxIds()) {
      if (active.events.isDelivered(nativeId)) continue;
      const reply = await this.#transport.http(
        "DELETE",
        `/api/session/${encodeURIComponent(this.engineRef)}/inbox/${encodeURIComponent(nativeId)}`,
      );
      if (reply.status < 200 || reply.status >= 300) {
        throw new OpenCodeHttpError(
          reply.status,
          reply.body,
          `OpenCode DELETE /api/session/${this.engineRef}/inbox/${nativeId} failed (${reply.status})`,
        );
      }
    }
  }

  async #cleanupBackgroundJobs() {
    if (this.#transport.signal.aborted) return;
    const body = await this.#transport.json(
      "GET",
      `/api/experimental/job?sessionID=${encodeURIComponent(this.engineRef)}&descendants=true`,
    );
    const parsed = parseJobs(body);
    for (const job of parsed.data) {
      if (job.status !== "running") continue;
      const reply = await this.#transport.http("POST", `/api/experimental/job/${encodeURIComponent(job.id)}/cancel`);
      if (reply.status < 200 || reply.status >= 300) {
        throw new OpenCodeHttpError(
          reply.status,
          reply.body,
          `OpenCode POST /api/experimental/job/${job.id}/cancel failed (${reply.status})`,
        );
      }
    }
  }
}

/**
 * External execution engine plugin factory conforming to OntoPlato's `ExternalHarnessPluginContext` (API v1).
 * Uses `context.hostDir` for host binary probing and `context.sandboxDir` (read-only `/opt/ontoplato-engine`)
 * for sandbox execution, resolving dual-arch Linux binaries (`bin/linux-{amd64,arm64}/opencode`).
 */
export function createOpenCodePlugin(context) {
  assertPlainObject(context, "ExternalHarnessPluginContext");
  if (context.apiVersion !== EXPECTED_API_VERSION) {
    throw new Error(
      `Unsupported execution engine plugin apiVersion ${String(context.apiVersion)} (expected ${EXPECTED_API_VERSION})`,
    );
  }
  const hostDir = assertNonEmptyString(context.hostDir, "context.hostDir");
  const sandboxDir = assertNonEmptyString(context.sandboxDir, "context.sandboxDir");
  const NativeSessionMissing = context.errors?.NativeSessionMissing;
  if (typeof NativeSessionMissing !== "function") {
    throw new TypeError("Expected context.errors.NativeSessionMissing to be a constructor");
  }
  const NativeSessionRebuildRequired = context.errors?.NativeSessionRebuildRequired;
  if (typeof NativeSessionRebuildRequired !== "function") {
    throw new TypeError("Expected context.errors.NativeSessionRebuildRequired to be a constructor");
  }
  const sortToolDeclarations = context.helpers?.sortToolDeclarations;
  if (typeof sortToolDeclarations !== "function") {
    throw new TypeError("Expected context.helpers.sortToolDeclarations to be a function");
  }

  const rawArchitecture = context.architecture !== undefined ? context.architecture : process.arch;
  const architecture = resolveArchitecture(rawArchitecture);
  const hostBinary = architecture ? join(hostDir, "bin", `linux-${architecture}`, "opencode") : null;
  const sandboxBinary = architecture ? posix.join(sandboxDir, "bin", `linux-${architecture}`, "opencode") : null;
  const sandboxEntrypoint = posix.join(sandboxDir, "launch.mjs");
  const sandboxPluginDirectory = posix.join(sandboxDir, "bridge-plugin");

  return {
    id: "opencode",
    displayName: "OpenCode",
    async installed() {
      if (!hostBinary) return false;
      try {
        const info = await stat(hostBinary);
        if (!info.isFile() || (info.mode & 0o111) === 0) return false;
        await access(hostBinary, constants.X_OK);
        return true;
      } catch (error) {
        const code = error && typeof error === "object" && "code" in error ? error.code : undefined;
        if (code === "ENOENT" || code === "ENOTDIR" || code === "EACCES") return false;
        throw error;
      }
    },
    importsHistory: false,
    nativeTools: OPENCODE_NATIVE_TOOLS,
    describeTool: describeOpenCodeTool,
    async open(request) {
      request.signal.throwIfAborted();
      if (!sandboxBinary) {
        throw new Error(`Unsupported OpenCode runtime architecture: ${String(rawArchitecture)}`);
      }
      const { directories, model, prompt, engineTools, engineRef, tools } = request;
      const sortedTools = sortToolDeclarations(tools);
      const child = request.sandbox.spawn(SANDBOX_NODE_BINARY, [sandboxEntrypoint], {});
      const abort = () => child.kill();
      request.signal.addEventListener("abort", abort, { once: true });

      let session;
      const transport = new OpenCodeTransport(child, {
        onSse: (event) => session?.receiveSse(event),
        onToolInvoke: (call) => session?.receiveToolInvoke(call),
        onToolAbort: (id) => session?.receiveToolAbort(id),
      });

      try {
        const ready = await transport.init({
          binary: sandboxBinary,
          pluginDirectory: sandboxPluginDirectory,
          directories,
          model,
          prompt,
          tools: sortedTools,
          engineTools,
        });

        let sessionId;
        if (engineRef === null) {
          const created = parseSessionData(
            await transport.json("POST", "/api/session", {
              title: "OntoPlato session",
              location: { directory: ready.workspace },
              model: { providerID: "ontomato", id: model.model },
            }),
          );
          sessionId = created.data.id;
        } else {
          const reply = await transport.http("GET", `/api/session/${encodeURIComponent(engineRef)}`);
          if (reply.status === 404) {
            throw new NativeSessionMissing();
          }
          if (reply.status < 200 || reply.status >= 300) {
            throw new OpenCodeHttpError(
              reply.status,
              reply.body,
              `OpenCode GET /api/session/${engineRef} failed (${reply.status})`,
            );
          }
          const loaded = parseSessionData(reply.body);
          if (loaded.data.id !== engineRef) {
            throw new Error("OpenCode returned a different session ID");
          }
          if (loaded.data.model?.providerID !== "ontomato" || loaded.data.model?.id !== model.model) {
            await transport.json("POST", `/api/session/${encodeURIComponent(engineRef)}/model`, {
              model: { providerID: "ontomato", id: model.model },
            });
          }
          sessionId = loaded.data.id;
        }

        session = new OpenCodeSession(sessionId, child, transport);
        return session;
      } catch (error) {
        child.kill();
        await child.exited;
        throw error;
      } finally {
        request.signal.removeEventListener("abort", abort);
      }
    },
  };
}

export default createOpenCodePlugin;
