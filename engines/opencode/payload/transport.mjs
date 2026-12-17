import { createInterface } from "node:readline";
import {
  assertJsonObject,
  assertPlainObject,
  assertSafeInt,
  assertString,
} from "./validate.mjs";

function parseInboundFrame(raw) {
  const frame = assertPlainObject(raw, "OpenCode inbound frame");
  const type = assertString(frame.type, "OpenCode frame.type");
  switch (type) {
    case "ready":
      return {
        type: "ready",
        version: assertString(frame.version, "ready.version"),
        workspace: assertString(frame.workspace, "ready.workspace"),
      };
    case "http_result":
      return {
        type: "http_result",
        id: assertSafeInt(frame.id, "http_result.id"),
        status: assertSafeInt(frame.status, "http_result.status"),
        body: frame.body,
      };
    case "sse": {
      const event = assertPlainObject(frame.event, "sse.event");
      assertString(event.type, "sse.event.type");
      if (event.data !== undefined) {
        assertPlainObject(event.data, "sse.event.data");
      }
      return {
        type: "sse",
        event,
      };
    }
    case "tool_invoke":
      return {
        type: "tool_invoke",
        id: assertSafeInt(frame.id, "tool_invoke.id"),
        callId: assertString(frame.callId, "tool_invoke.callId"),
        toolName: assertString(frame.toolName, "tool_invoke.toolName"),
        args: assertJsonObject(frame.args, "tool_invoke.args"),
      };
    case "tool_abort":
      return {
        type: "tool_abort",
        id: assertSafeInt(frame.id, "tool_abort.id"),
      };
    case "error":
      return {
        type: "error",
        message: assertString(frame.message, "error.message"),
      };
    default:
      throw new TypeError(`Unexpected OpenCode frame type: ${type}`);
  }
}

export class OpenCodeHttpError extends Error {
  constructor(status, body, message) {
    super(message);
    this.name = "OpenCodeHttpError";
    this.status = status;
    this.body = body;
  }
}

export function deferred() {
  let resolve;
  let reject;
  const promise = new Promise((yes, no) => {
    resolve = yes;
    reject = no;
  });
  return { promise, resolve, reject };
}

/** NDJSON bridge over FD 3 to the sandbox-side OpenCode launcher. */
export class OpenCodeTransport {
  #ended = new AbortController();
  #pending = new Map();
  #readyDeferred = deferred();
  #sequence = 0;
  #process;

  constructor(process, handlers) {
    this.#process = process;
    this.signal = this.#ended.signal;

    let stderr = "";
    process.stderr.setEncoding("utf8").on("data", (chunk) => {
      stderr = (stderr + chunk).slice(-4096);
    });
    const lines = createInterface({ input: process.channel });
    lines
      .on("line", (line) => {
        if (!line.trim()) return;
        try {
          const frame = parseInboundFrame(JSON.parse(line));
          switch (frame.type) {
            case "ready":
              this.#readyDeferred.resolve(frame);
              return;
            case "http_result": {
              const waiter = this.#pending.get(frame.id);
              if (!waiter) throw new Error(`Unexpected OpenCode HTTP response ${frame.id}`);
              this.#pending.delete(frame.id);
              waiter.resolve({ status: frame.status, body: frame.body });
              return;
            }
            case "sse":
              handlers.onSse(frame.event);
              return;
            case "tool_invoke":
              handlers.onToolInvoke(frame);
              return;
            case "tool_abort":
              handlers.onToolAbort(frame.id);
              return;
            case "error":
              this.fail(new Error(frame.message));
              return;
          }
        } catch (error) {
          this.fail(error);
        }
      })
      .on("error", (error) => this.fail(error));
    process.channel.on("error", (error) => this.fail(error));
    void process.exited.then(
      (code) =>
        this.#end(
          new Error(`OpenCode exited (${code ?? "signal"})${stderr.trim() ? `: ${stderr.trim()}` : ""}`),
        ),
      (error) => this.#end(error),
    );
  }

  #end(error) {
    if (this.signal.aborted) return;
    this.#ended.abort(error);
    this.#readyDeferred.reject(error);
    for (const waiter of this.#pending.values()) waiter.reject(error);
    this.#pending.clear();
  }

  fail(error) {
    this.#end(error);
    this.#process.kill();
  }

  send(frame) {
    this.signal.throwIfAborted();
    this.#process.channel.write(JSON.stringify(frame) + "\n");
  }

  async init(data) {
    this.send({ type: "init", data });
    return this.#readyDeferred.promise;
  }

  async http(method, path, body) {
    this.signal.throwIfAborted();
    const id = ++this.#sequence;
    const waiter = deferred();
    this.#pending.set(id, waiter);
    this.send({ type: "http", id, method, path, ...(body !== undefined ? { body } : {}) });
    return waiter.promise;
  }

  async json(method, path, body) {
    const reply = await this.http(method, path, body);
    if (reply.status < 200 || reply.status >= 300) {
      const detail =
        reply.body && typeof reply.body === "object" && "message" in reply.body && typeof reply.body.message === "string"
          ? reply.body.message
          : JSON.stringify(reply.body);
      throw new OpenCodeHttpError(
        reply.status,
        reply.body,
        `OpenCode ${method} ${path} failed (${reply.status}): ${detail}`,
      );
    }
    return reply.body;
  }
}
