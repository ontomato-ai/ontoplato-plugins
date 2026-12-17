import { readFileSync } from "node:fs";
import { readFile, unlink } from "node:fs/promises";

// In-process OpenCode bridge plugin shipped with the adapter: narrows built-in tools, exposes
// platform tools under their exact platform names, reports actual native-tool execution starts,
// forwards platform tool calls and progress to launch.mjs, disables background/timeout-backgrounded
// shell commands, strips sensitive env vars from shell children, and turns off retries and titles.
const NATIVE_FILE_AND_SHELL_TOOLS = new Set(
  JSON.parse(readFileSync(new URL("./native-tools.json", import.meta.url), "utf8")),
);

let cachedBridgeToken = "";

function toOpenCodeContent(blocks) {
  if (!Array.isArray(blocks)) {
    throw new Error("Platform tool bridge returned non-array content");
  }
  if (blocks.length === 0) {
    return [{ type: "text", text: "" }];
  }
  const items = [];
  for (const block of blocks) {
    if (!block || typeof block !== "object" || Array.isArray(block)) {
      throw new Error("Platform tool bridge returned a malformed content block");
    }
    if (block.type === "text" && typeof block.text === "string") {
      items.push({ type: "text", text: block.text });
    } else if (block.type === "image" && typeof block.mimeType === "string" && typeof block.data === "string") {
      items.push({ type: "file", mediaType: block.mimeType, data: block.data });
    } else {
      throw new Error(`Platform tool bridge returned an unsupported content block: ${String(block.type)}`);
    }
  }
  return items;
}

function errorTextFromBlocks(blocks) {
  if (!Array.isArray(blocks)) {
    throw new Error("Platform tool bridge returned non-array error content");
  }
  const lines = [];
  for (const block of blocks) {
    if (!block || typeof block !== "object" || Array.isArray(block)) {
      throw new Error("Platform tool bridge returned a malformed error content block");
    }
    if (block.type === "text" && typeof block.text === "string") {
      lines.push(block.text);
    } else if (block.type === "image" && typeof block.mimeType === "string" && typeof block.data === "string") {
      continue;
    } else {
      throw new Error(`Platform tool bridge returned an unsupported error content block: ${String(block.type)}`);
    }
  }
  return lines.join("\n").trim();
}

async function readBridgeToken(tokenFile) {
  if (cachedBridgeToken) return cachedBridgeToken;
  if (typeof tokenFile !== "string" || !tokenFile) {
    throw new Error("ontomato.bridge requires bridgeTokenFile option");
  }
  const token = (await readFile(tokenFile, "utf8")).trim();
  await unlink(tokenFile);
  if (!token) {
    throw new Error("ontomato.bridge token file was empty");
  }
  cachedBridgeToken = token;
  return token;
}

async function invokeBridgeTool(bridgeUrl, bridgeToken, payload, context) {
  const response = await fetch(`${bridgeUrl}/tool`, {
    method: "POST",
    headers: {
      Authorization: `Bearer ${bridgeToken}`,
      "Content-Type": "application/json",
    },
    body: JSON.stringify(payload),
    signal: context.signal,
  });
  if (!response.ok || !response.body) {
    const detail = await response.text().catch(() => "");
    throw new Error(`Platform tool bridge returned HTTP ${response.status}${detail ? `: ${detail}` : ""}`);
  }
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let settled;
  while (true) {
    const { done, value } = await reader.read();
    if (done) break;
    buffer += decoder.decode(value, { stream: true });
    let newline;
    while ((newline = buffer.indexOf("\n")) !== -1) {
      const line = buffer.slice(0, newline).trim();
      buffer = buffer.slice(newline + 1);
      if (!line) continue;
      const frame = JSON.parse(line);
      if (frame.type === "progress") {
        await context.progress({ ontomatoPartial: frame.partialResult });
      } else if (frame.type === "result") {
        settled = frame;
      } else if (frame.type === "cancelled") {
        throw new Error("Platform tool call cancelled");
      } else {
        throw new Error(`Platform tool bridge returned unexpected frame type: ${String(frame.type)}`);
      }
    }
  }
  if (!settled) throw new Error("Platform tool bridge ended without a result");
  if (settled.isError) {
    throw new Error(errorTextFromBlocks(settled.content) || "Platform tool failed");
  }
  return {
    content: toOpenCodeContent(settled.content),
    metadata: { ontomatoPlatform: true },
  };
}

export default {
  id: "ontomato.bridge",
  async setup(ctx) {
    const options = ctx.options ?? {};
    const bridgeUrl = typeof options.bridgeUrl === "string" ? options.bridgeUrl : "";
    const engineTools = Boolean(options.engineTools);
    const tools = Array.isArray(options.tools) ? options.tools : [];
    if (!bridgeUrl) {
      throw new Error("ontomato.bridge requires bridgeUrl option");
    }
    const bridgeToken = await readBridgeToken(options.bridgeTokenFile);

    await ctx.tool.transform((editor) => {
      for (const existing of editor.list()) {
        if (!engineTools || !NATIVE_FILE_AND_SHELL_TOOLS.has(existing.id)) {
          editor.remove(existing.id);
        } else if (existing.id !== "shell") {
          // Non-shell native tools do not emit a progress frame before running; emit a start
          // marker after OpenCode finishes input validation so tool_start never fires early.
          editor.update(existing.id, (tool) => {
            const original = tool.execute;
            tool.execute = async (input, context) => {
              await context.progress({ ontomatoStarted: true });
              return original(input, context);
            };
          });
        }
      }
      for (const tool of tools) {
        editor.add({
          name: tool.name,
          description: tool.description,
          options: { codemode: false },
          input: tool.parameters,
          async execute(input, context) {
            if (!input || typeof input !== "object" || Array.isArray(input)) {
              throw new Error(`Expected object arguments for platform tool "${tool.name}"`);
            }
            return invokeBridgeTool(
              bridgeUrl,
              bridgeToken,
              {
                callId: context.id,
                toolName: tool.name,
                args: input,
              },
              context,
            );
          },
        });
      }
    });

    // Reject explicit cross-turn background shell commands.
    await ctx.tool.hook("execute.before", (event) => {
      if (event.tool === "shell" && event.input && typeof event.input === "object" && event.input.background === true) {
        throw new Error("Background shell commands are disabled in this runtime; run the command in the foreground.");
      }
    });

    // Disable foreground timeout-to-background (shell.ts checks `timeoutBackgrounds && finalTimeout > 0`)
    // and strip internal credentials from shell child environments.
    await ctx.shell.hook("create.before", (event) => {
      event.timeout = 0;
      delete event.env.OPENCODE_PASSWORD;
      delete event.env.OPENCODE_SERVER_PASSWORD;
      delete event.env.ONTOMATO_OPENCODE_GATEWAY_TOKEN;
    });

    // The gateway owns request retries; disable OpenCode's internal retry loop.
    await ctx.session.hook("retry", (event) => {
      event.decision = { retry: false };
    });

    // Disable automatic background title-generation model calls.
    await ctx.session.hook("title", (event) => {
      event.result = "OntoPlato session";
    });
  },
};
