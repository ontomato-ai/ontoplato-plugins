export const textBlock = (value) => ({ type: "text", text: value });

const MIME_EXTENSIONS = {
  "image/png": "png",
  "image/jpeg": "jpg",
  "image/jpg": "jpg",
  "image/webp": "webp",
  "image/gif": "gif",
};

function imageExtension(mimeType) {
  return MIME_EXTENSIONS[mimeType.toLowerCase()] ?? "bin";
}

function userBlocks(message) {
  if (message.role === "notification") {
    const header = JSON.stringify({
      kind: message.kind,
      source: message.source,
      replyTo: message.replyTo,
      selectedOption: message.selectedOption,
      answerId: message.answerId,
      outcome: message.outcome,
    });
    const suffix = message.defaultAssumption ? `\nDefault assumption: ${message.defaultAssumption}` : "";
    return [textBlock(`[Agent notification: ${header}]\n${message.content}${suffix}`)];
  }
  return typeof message.content === "string" ? [textBlock(message.content)] : message.content;
}

/** Convert one runtime turn input (with optional host context) into OpenCode v2 prompt payload. */
export function promptPayload(input, turnContext = null) {
  const { message } = input;
  if (message.role !== "user" && message.role !== "notification") {
    throw new Error(`Invalid OpenCode input role ${message.role}`);
  }
  const textParts = [];
  if (turnContext) textParts.push(turnContext);
  if (input.context) textParts.push(input.context);

  const files = [];
  let imageIndex = 0;
  for (const block of userBlocks(message)) {
    if (block.type === "text") {
      textParts.push(block.text);
    } else {
      imageIndex += 1;
      files.push({
        uri: `data:${block.mimeType};base64,${block.data}`,
        name: `image-${imageIndex}.${imageExtension(block.mimeType)}`,
      });
    }
  }

  return {
    text: textParts.join("\n\n"),
    ...(files.length > 0 ? { files } : {}),
  };
}

/**
 * OpenCode v2 message/inbox IDs must start with `msg_`. The adapter keeps an explicit map
 * back to the runtime input ID rather than stripping prefixes.
 */
export function nativeMessageId(inputId, sequence) {
  const safe = inputId.replace(/[^A-Za-z0-9_-]/g, "_");
  return `msg_onto_${sequence}_${safe}`;
}
