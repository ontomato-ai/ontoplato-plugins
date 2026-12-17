// Minimal zero-dependency runtime validators matching the agent-runtime JSON and scalar rules.

export function isPlainObject(value) {
  return value !== null && typeof value === "object" && !Array.isArray(value);
}

export function assertPlainObject(value, label) {
  if (!isPlainObject(value)) {
    throw new TypeError(`Expected ${label} to be a plain object`);
  }
  return value;
}

export function assertString(value, label) {
  if (typeof value !== "string") {
    throw new TypeError(`Expected ${label} to be a string`);
  }
  return value;
}

export function assertNonEmptyString(value, label) {
  if (typeof value !== "string" || value.length === 0) {
    throw new TypeError(`Expected ${label} to be a non-empty string`);
  }
  return value;
}

export function assertBoolean(value, label) {
  if (typeof value !== "boolean") {
    throw new TypeError(`Expected ${label} to be a boolean`);
  }
  return value;
}

export function assertSafeInt(value, label) {
  if (typeof value !== "number" || !Number.isSafeInteger(value)) {
    throw new TypeError(`Expected ${label} to be a safe integer`);
  }
  return value;
}

export function assertNonNegSafeInt(value, label) {
  if (typeof value !== "number" || !Number.isSafeInteger(value) || value < 0) {
    throw new TypeError(`Expected ${label} to be a non-negative safe integer`);
  }
  return value;
}

function validateJsonValue(value, label, seen) {
  if (value === null || typeof value === "boolean" || typeof value === "string") {
    return value;
  }
  if (typeof value === "number") {
    if (!Number.isFinite(value)) {
      throw new TypeError(`Expected ${label} to be a finite number`);
    }
    return value;
  }
  if (Array.isArray(value)) {
    if (seen.has(value)) {
      throw new TypeError(`Circular reference in ${label}`);
    }
    seen.add(value);
    for (let i = 0; i < value.length; i += 1) {
      validateJsonValue(value[i], `${label}[${i}]`, seen);
    }
    seen.delete(value);
    return value;
  }
  if (isPlainObject(value)) {
    if (seen.has(value)) {
      throw new TypeError(`Circular reference in ${label}`);
    }
    seen.add(value);
    for (const [key, entry] of Object.entries(value)) {
      validateJsonValue(entry, `${label}.${key}`, seen);
    }
    seen.delete(value);
    return value;
  }
  throw new TypeError(`Expected ${label} to be a JSON value`);
}

export function assertJsonValue(value, label) {
  return validateJsonValue(value, label, new WeakSet());
}

export function assertJsonObject(value, label) {
  assertPlainObject(value, label);
  return validateJsonValue(value, label, new WeakSet());
}
