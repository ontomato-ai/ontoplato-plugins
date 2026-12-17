import { readFileSync } from "node:fs";
import { textBlock } from "./items.mjs";
import {
  assertJsonObject,
  assertJsonValue,
  assertNonEmptyString,
  assertNonNegSafeInt,
  assertPlainObject,
  assertString,
  isPlainObject,
} from "./validate.mjs";

function loadNativeTools() {
  const raw = JSON.parse(readFileSync(new URL("./bridge-plugin/native-tools.json", import.meta.url), "utf8"));
  if (!Array.isArray(raw)) {
    throw new TypeError("Expected bridge-plugin/native-tools.json to contain an array");
  }
  return Object.freeze(raw.map((entry, index) => assertNonEmptyString(entry, `native-tools[${index}]`)));
}

/**
 * Full set of OpenCode's own file and command tool names across models, loaded from the single
 * shared definition also consumed by bridge-plugin/index.mjs.
 * Non-GPT-5 models expose read/write/edit/glob/grep/shell; GPT-5+ models expose patch instead of edit/write.
 */
export const OPENCODE_NATIVE_TOOLS = loadNativeTools();

function parseTokenUsage(raw) {
  const tokens = assertPlainObject(raw, "tokens");
  const input = assertNonNegSafeInt(tokens.input, "tokens.input");
  const output = assertNonNegSafeInt(tokens.output, "tokens.output");
  const reasoning = tokens.reasoning === undefined ? 0 : assertNonNegSafeInt(tokens.reasoning, "tokens.reasoning");
  let cacheRead = 0;
  let cacheWrite = 0;
  if (tokens.cache !== undefined) {
    const cache = assertPlainObject(tokens.cache, "tokens.cache");
    cacheRead = cache.read === undefined ? 0 : assertNonNegSafeInt(cache.read, "tokens.cache.read");
    cacheWrite = cache.write === undefined ? 0 : assertNonNegSafeInt(cache.write, "tokens.cache.write");
  }
  return {
    input,
    output,
    cacheRead,
    cacheWrite,
    reasoning,
    totalTokens: input + output + cacheRead + cacheWrite + reasoning,
  };
}

function parseSessionError(raw) {
  const err = assertPlainObject(raw, "session error");
  assertString(err.type, "session error.type");
  assertString(err.message, "session error.message");
  return err;
}

function tryParseSessionError(raw) {
  if (!isPlainObject(raw)) return null;
  if (typeof raw.type !== "string" || typeof raw.message !== "string") return null;
  return raw;
}

function parsePatchPaths(patchText) {
  const paths = [];
  const seen = new Set();
  for (const line of patchText.split(/\r?\n/)) {
    const match = /^\*\*\* (?:Add File|Delete File|Update File|Move to): (.+)$/.exec(line.trim());
    if (!match) continue;
    const target = match[1].trim();
    if (target && !seen.has(target)) {
      seen.add(target);
      paths.push(target);
    }
  }
  return paths;
}

/** OpenCode's own tools: shell commands and file-changing edits/writes/patches; everything else shows as-is. */
export function describeOpenCodeTool(name, args) {
  if (name === "shell" && typeof args.command === "string") {
    return { kind: "command", command: args.command };
  }
  if (name === "write" || name === "edit") {
    const filePath =
      typeof args.path === "string" ? args.path : typeof args.filePath === "string" ? args.filePath : null;
    if (filePath) return { kind: "file_change", paths: [filePath] };
  }
  if (name === "patch" && typeof args.patchText === "string") {
    const paths = parsePatchPaths(args.patchText);
    if (paths.length > 0) return { kind: "file_change", paths };
  }
  return { kind: "other" };
}

function toRuntimeToolContent(raw) {
  if (!Array.isArray(raw) || raw.length === 0) {
    throw new TypeError("Expected tool content to be a non-empty array");
  }
  const blocks = [];
  for (let i = 0; i < raw.length; i += 1) {
    const part = assertPlainObject(raw[i], `tool content[${i}]`);
    if (part.type === "text") {
      blocks.push(textBlock(assertString(part.text, `tool content[${i}].text`)));
    } else if (part.type === "file") {
      const mediaType = assertNonEmptyString(part.mediaType, `tool content[${i}].mediaType`);
      const data = assertString(part.data, `tool content[${i}].data`);
      if (mediaType.startsWith("image/")) {
        blocks.push({ type: "image", mimeType: mediaType, data });
      } else {
        blocks.push(textBlock(`[file: ${mediaType}]`));
      }
    } else {
      throw new TypeError(`Unsupported OpenCode tool content block type: ${String(part.type)}`);
    }
  }
  return blocks;
}

function toStepStopReason(finish) {
  if (finish === "tool-calls") return "toolUse";
  if (finish === "length") return "length";
  if (finish === "error") return "error";
  return "stop";
}

/**
 * Translates one OpenCode v2.5.1 turn's SSE events into ordered engine facts.
 * - `session.tool.called` reports `tool_call` (intent) only; `tool_start` is emitted only once the
 *   tool actually passes validation and begins executing (`tool_invoke` for platform tools, or
 *   `session.tool.progress` for native tools).
 * - While a model output stream is still open (`inStep && !stepStreamed`), tool start, progress,
 *   and end facts are queued in arrival order and flushed only on `session.step.streamed` (or step
 *   settlement), so a fast tool completing mid-stream never splits the assistant message batch.
 * - Because OpenCode emits `session.step.ended` after tools finish, `model_call_end` is emitted
 *   only when `tool_start` has not already closed the assistant message for that step.
 * - Per-call usage (`last`) comes directly from each call's own `tokens` on `session.step.ended`,
 *   `session.step.failed`, and `session.compaction.ended`/`failed`. Cumulative session totals
 *   (`total`) are reported as `null` because OpenCode's `session.usage.updated` carries only
 *   `sessionID` and cannot be reliably attributed to a specific model or compaction call.
 */
export class OpenCodeEvents {
  #inboxToInput = new Map();
  #consumed = new Set();
  #deliveredInbox = new Set();
  #toolNames = new Map();
  #calledTools = new Map();
  #started = new Set();
  #deferredStartIds = new Set();
  #deferredEndIds = new Set();
  #deferredToolFacts = [];
  #platformTools = new Set();
  #platformResults = new Map();
  #endedTools = new Set();
  #inStep = false;
  #stepStreamed = false;
  #stepHadToolStart = false;
  #activeCompactionKey = null;
  #lastAssistantId = null;
  #lastFinish;
  #interrupted = false;
  #detailSeq = 0;
  #emit;
  #sessionId;

  constructor(emit, sessionId) {
    this.#emit = emit;
    this.#sessionId = sessionId;
    this.failure = null;
  }

  registerInput(nativeId, inputId) {
    this.#inboxToInput.set(nativeId, inputId);
  }

  isDelivered(nativeId) {
    return this.#deliveredInbox.has(nativeId);
  }

  undeliveredInboxIds() {
    const ids = [];
    for (const nativeId of this.#inboxToInput.keys()) {
      if (!this.#deliveredInbox.has(nativeId)) ids.push(nativeId);
    }
    return ids;
  }

  markInterrupted() {
    this.#interrupted = true;
  }

  /** Remove any not-yet-flushed deferred facts for a tool call that was cancelled before running. */
  dropDeferredTool(id) {
    if (!this.#deferredStartIds.has(id)) return;
    this.#deferredStartIds.delete(id);
    this.#deferredEndIds.delete(id);
    this.#deferredToolFacts = this.#deferredToolFacts.filter((entry) => entry.id !== id);
  }

  #isStartedOrDeferred(id) {
    return this.#started.has(id) || this.#deferredStartIds.has(id);
  }

  #isEndedOrDeferred(id) {
    return this.#endedTools.has(id) || this.#deferredEndIds.has(id);
  }

  async #emitToolStart(id, name, args) {
    if (this.#started.has(id)) return;
    this.#started.add(id);
    this.#stepHadToolStart = true;
    await this.#emit({ type: "tool_start", toolCallId: id, toolName: name, args });
  }

  async #flushDeferredToolFacts() {
    if (this.#deferredToolFacts.length === 0) return;
    const queued = this.#deferredToolFacts;
    this.#deferredToolFacts = [];
    this.#deferredStartIds.clear();
    this.#deferredEndIds.clear();
    for (const entry of queued) {
      if (entry.type === "start") {
        await this.#emitToolStart(entry.id, entry.name, entry.args);
      } else if (entry.type === "update") {
        if (this.#started.has(entry.id) && !this.#endedTools.has(entry.id)) {
          await this.#emit({ type: "tool_update", toolCallId: entry.id, partialResult: entry.partialResult });
        }
      } else if (this.#started.has(entry.id) && !this.#endedTools.has(entry.id)) {
        this.#endedTools.add(entry.id);
        await this.#emit({ type: "tool_end", toolCallId: entry.id, ...entry.outcome });
      }
    }
  }

  #emitCallUsage(last, turn) {
    return this.#emit({
      type: "usage",
      usage: { last, total: null, turn },
    });
  }

  async startTool(id, name, args, isPlatform) {
    if (isPlatform) this.#platformTools.add(id);
    this.#toolNames.set(id, name);
    if (isPlatform && this.#interrupted) return false;
    if (!this.#calledTools.has(id)) {
      this.#calledTools.set(id, { name, args });
      await this.#emit({ type: "tool_call", toolCallId: id, toolName: name, args });
    }
    if (isPlatform && this.#interrupted) return false;
    if (this.#isStartedOrDeferred(id)) return true;
    if (this.#inStep && !this.#stepStreamed) {
      this.#deferredStartIds.add(id);
      this.#deferredToolFacts.push({ type: "start", id, name, args });
      return true;
    }
    await this.#emitToolStart(id, name, args);
    return true;
  }

  async progress(id, partialResult) {
    if (this.#isEndedOrDeferred(id)) return;
    if (this.#deferredStartIds.has(id)) {
      this.#deferredToolFacts.push({ type: "update", id, partialResult });
      return;
    }
    if (!this.#started.has(id)) return;
    await this.#emit({ type: "tool_update", toolCallId: id, partialResult });
  }

  /** Record an authoritative host result for a platform tool until OpenCode settles the tool event. */
  reply(id, result) {
    this.#platformResults.set(id, result);
  }

  async #endTool(id, outcome) {
    if (this.#isEndedOrDeferred(id)) return;
    if (this.#inStep && !this.#stepStreamed) {
      if (!this.#deferredStartIds.has(id)) return;
      this.#deferredEndIds.add(id);
      this.#deferredToolFacts.push({ type: "end", id, outcome });
      return;
    }
    if (!this.#started.has(id)) return;
    this.#endedTools.add(id);
    await this.#emit({ type: "tool_end", toolCallId: id, ...outcome });
  }

  #detail(detail) {
    return this.#emit({ type: "detail", detail });
  }

  /** Process one SSE frame; returns a terminal HarnessTurnResult when execution settles. */
  async event(frame) {
    const data = frame.data;
    if (!data || data.sessionID !== this.#sessionId) return null;

    switch (frame.type) {
      case "session.inbox.delivered": {
        const inboxId = assertString(data.inboxID, "session.inbox.delivered.inboxID");
        this.#deliveredInbox.add(inboxId);
        const inputId = this.#inboxToInput.get(inboxId);
        if (inputId && !this.#consumed.has(inputId)) {
          this.#consumed.add(inputId);
          await this.#emit({ type: "input_consumed", inputId });
        }
        return null;
      }

      case "session.step.started": {
        await this.#flushDeferredToolFacts();
        if (typeof data.assistantMessageID === "string") {
          this.#lastAssistantId = data.assistantMessageID;
        }
        this.#inStep = true;
        this.#stepStreamed = false;
        this.#stepHadToolStart = false;
        await this.#emit({ type: "model_call_start" });
        return null;
      }

      case "session.step.streamed": {
        this.#stepStreamed = true;
        await this.#flushDeferredToolFacts();
        return null;
      }

      case "session.text.delta": {
        const assistantMessageID = assertString(data.assistantMessageID, "session.text.delta.assistantMessageID");
        const ordinal = assertNonNegSafeInt(data.ordinal, "session.text.delta.ordinal");
        const delta = assertString(data.delta, "session.text.delta.delta");
        await this.#emit({ type: "text_delta", item: `${assistantMessageID}:text:${ordinal}`, delta });
        return null;
      }

      case "session.text.ended": {
        const assistantMessageID = assertString(data.assistantMessageID, "session.text.ended.assistantMessageID");
        const ordinal = assertNonNegSafeInt(data.ordinal, "session.text.ended.ordinal");
        const text = assertString(data.text, "session.text.ended.text");
        await this.#emit({ type: "text_end", item: `${assistantMessageID}:text:${ordinal}`, text });
        return null;
      }

      case "session.reasoning.delta": {
        const assistantMessageID = assertString(data.assistantMessageID, "session.reasoning.delta.assistantMessageID");
        const ordinal = assertNonNegSafeInt(data.ordinal, "session.reasoning.delta.ordinal");
        const delta = assertString(data.delta, "session.reasoning.delta.delta");
        await this.#emit({ type: "thinking_delta", item: `${assistantMessageID}:reasoning:${ordinal}`, delta });
        return null;
      }

      case "session.reasoning.ended": {
        const assistantMessageID = assertString(data.assistantMessageID, "session.reasoning.ended.assistantMessageID");
        const ordinal = assertNonNegSafeInt(data.ordinal, "session.reasoning.ended.ordinal");
        const text = assertString(data.text, "session.reasoning.ended.text");
        await this.#emit({ type: "thinking_end", item: `${assistantMessageID}:reasoning:${ordinal}`, text });
        return null;
      }

      case "session.tool.input.started": {
        const id = assertString(data.id, "session.tool.input.started.id");
        const name = assertString(data.name, "session.tool.input.started.name");
        this.#toolNames.set(id, name);
        return null;
      }

      case "session.tool.called": {
        const id = assertString(data.id, "session.tool.called.id");
        const name = typeof data.name === "string" ? data.name : this.#toolNames.get(id);
        if (!name) throw new Error(`OpenCode reported session.tool.called for ${id} without a tool name`);
        const args = assertJsonObject(data.input, "session.tool.called.input");
        this.#toolNames.set(id, name);
        if (!this.#calledTools.has(id)) {
          this.#calledTools.set(id, { name, args });
          await this.#emit({ type: "tool_call", toolCallId: id, toolName: name, args });
        }
        return null;
      }

      case "session.tool.progress": {
        const id = assertString(data.id, "session.tool.progress.id");
        if (this.#platformTools.has(id)) return null;
        const metadata = data.metadata;
        if (!isPlainObject(metadata)) return null;
        if ("ontomatoPartial" in metadata) return null;

        const call = this.#calledTools.get(id);
        if (call && !this.#isStartedOrDeferred(id)) {
          await this.startTool(id, call.name, call.args, false);
        }
        if ("ontomatoStarted" in metadata) return null;

        const output =
          typeof metadata.output === "string"
            ? metadata.output
            : typeof metadata.notice === "string"
              ? metadata.notice
              : null;
        if (output !== null) {
          await this.progress(id, { text: output });
        }
        return null;
      }

      case "session.tool.success": {
        const id = assertString(data.id, "session.tool.success.id");
        if (this.#platformTools.has(id)) {
          const result = this.#platformResults.get(id);
          if (result) {
            this.#platformResults.delete(id);
            await this.#endTool(id, result);
          }
          return null;
        }
        const metadataRecord = isPlainObject(data.metadata) ? data.metadata : null;
        // A foreground shell command that timed out and moved to the background returns
        // metadata.status === "running". Never record it as a completed command; leave it
        // open (unknown) and let turn-end job cancellation stop the background job.
        if (this.#toolNames.get(id) === "shell" && metadataRecord?.status === "running") {
          return null;
        }
        const metadata =
          data.metadata === undefined ? undefined : assertJsonValue(data.metadata, "session.tool.success.metadata");
        await this.#endTool(id, {
          isError: false,
          result: {
            content: toRuntimeToolContent(data.content),
            details: metadata !== undefined ? { data: metadata } : {},
          },
        });
        return null;
      }

      case "session.tool.failed": {
        const id = assertString(data.id, "session.tool.failed.id");
        const error = parseSessionError(data.error);
        const metadataRecord = isPlainObject(data.metadata) ? data.metadata : null;
        const toolInterrupted = this.#interrupted || error.type === "aborted" || metadataRecord?.interrupted === true;
        if (this.#platformTools.has(id)) {
          const result = this.#platformResults.get(id);
          // Only a platform tool that actually received an authoritative host result ends; cancelled calls stay open.
          if (result && !toolInterrupted) {
            this.#platformResults.delete(id);
            await this.#endTool(id, result);
          }
          return null;
        }
        if (toolInterrupted) return null;
        if (!this.#isStartedOrDeferred(id)) {
          // Schema validation failure or cancellation before execution started: never emit tool_start/tool_end.
          return null;
        }
        const metadata =
          data.metadata === undefined ? undefined : assertJsonValue(data.metadata, "session.tool.failed.metadata");
        const content =
          data.content !== undefined && Array.isArray(data.content) && data.content.length > 0
            ? toRuntimeToolContent(data.content)
            : [textBlock(error.message)];
        await this.#endTool(id, {
          isError: true,
          result: {
            content,
            details: metadata !== undefined ? { data: metadata } : {},
          },
        });
        return null;
      }

      case "session.step.ended": {
        await this.#flushDeferredToolFacts();
        const finish = assertString(data.finish, "session.step.ended.finish");
        this.#lastFinish = finish;
        const stepId = typeof data.assistantMessageID === "string" ? data.assistantMessageID : this.#lastAssistantId;
        // Only emit model_call_end when tool_start has not already closed this step's assistant
        // message; otherwise EngineTurn would open an empty extra assistant message.
        if (!this.#stepHadToolStart) {
          await this.#emit({
            type: "model_call_end",
            meta: {
              stopReason: toStepStopReason(finish),
              ...(typeof data.rawFinish === "string" ? { rawStopReason: data.rawFinish } : {}),
            },
          });
        }
        if (data.tokens !== undefined) {
          await this.#emitCallUsage(parseTokenUsage(data.tokens), stepId);
        }
        this.#inStep = false;
        this.#stepStreamed = false;
        return null;
      }

      case "session.step.failed": {
        await this.#flushDeferredToolFacts();
        const error = parseSessionError(data.error);
        const isAborted = this.#interrupted || error.type === "aborted";
        if (!isAborted) this.failure = error.message;
        const stepId = typeof data.assistantMessageID === "string" ? data.assistantMessageID : this.#lastAssistantId;
        if (!this.#stepHadToolStart) {
          await this.#emit({
            type: "model_call_end",
            meta: {
              stopReason: isAborted ? "aborted" : "error",
              errorMessage: error.message,
            },
          });
        }
        if (data.tokens !== undefined) {
          await this.#emitCallUsage(parseTokenUsage(data.tokens), stepId);
        }
        this.#inStep = false;
        this.#stepStreamed = false;
        return null;
      }

      case "session.compaction.started": {
        const reason = typeof data.reason === "string" ? data.reason : "auto";
        this.#activeCompactionKey = `compaction:${++this.#detailSeq}`;
        await this.#detail({
          category: "compaction",
          key: this.#activeCompactionKey,
          scope: "run",
          ref: null,
          status: "started",
          text: `Compacting context (${reason})`,
        });
        return null;
      }

      case "session.compaction.ended": {
        const key = this.#activeCompactionKey ?? `compaction:${++this.#detailSeq}`;
        this.#activeCompactionKey = null;
        await this.#detail({
          category: "compaction",
          key,
          scope: "run",
          ref: null,
          status: "completed",
          text: "Context compacted",
        });
        if (data.tokens !== undefined) {
          await this.#emitCallUsage(parseTokenUsage(data.tokens), null);
        }
        return null;
      }

      case "session.compaction.failed": {
        const key = this.#activeCompactionKey ?? `compaction:${++this.#detailSeq}`;
        this.#activeCompactionKey = null;
        const error = tryParseSessionError(data.error);
        await this.#detail({
          category: "compaction",
          key,
          scope: "run",
          ref: null,
          status: "completed",
          text: error ? `Context compaction failed: ${error.message}` : "Context compaction failed",
        });
        if (data.tokens !== undefined) {
          await this.#emitCallUsage(parseTokenUsage(data.tokens), null);
        }
        return null;
      }

      case "session.execution.succeeded":
        await this.#flushDeferredToolFacts();
        return {
          stopReason: this.#lastFinish === "tool-calls" ? "toolUse" : "stop",
          errorMessage: null,
        };

      case "session.execution.interrupted":
        await this.#flushDeferredToolFacts();
        return {
          stopReason: "aborted",
          errorMessage: null,
        };

      case "session.execution.failed": {
        await this.#flushDeferredToolFacts();
        const error = tryParseSessionError(data.error);
        const message = error ? error.message : this.failure ?? "OpenCode execution failed";
        return {
          stopReason: "error",
          errorMessage: message,
        };
      }

      default:
        return null;
    }
  }
}
