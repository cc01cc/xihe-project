/**
 * QuickJS guest host for the Phase 2 spike.
 *
 * This file is intentionally a Node child process. QuickJS WASM runs inside it,
 * so the guest shares no host heap with the Agent. The only host capability the
 * guest can reach is `bridge.callTool`, which emits a value-only JSON frame.
 * There is no direct fs/net/process/import/console binding in the guest.
 */
import variant from "@jitl/quickjs-singlefile-mjs-release-sync";
import { newQuickJSWASMModuleFromVariant } from "quickjs-emscripten-core";

const MEMORY_LIMIT_BYTES = 64 * 1024 * 1024;
const STACK_LIMIT_BYTES = 1024 * 1024;
const MAX_FRAME_BYTES = 16 * 1024 * 1024;
const MAX_CONTROL_FRAME_BYTES = 1024 * 1024;
const MAX_OUTPUT_CHARS = 100_000;
const MAX_SOURCE_CHARS = 131_072;

function encodeFrame(message) {
  const body = Buffer.from(JSON.stringify(message), "utf8");
  const limit =
    message.type === "execute" || message.type === "complete" || message.type === "error"
      ? MAX_FRAME_BYTES
      : MAX_CONTROL_FRAME_BYTES;
  if (body.byteLength > limit) throw new Error("frame exceeds the size limit");
  const frame = Buffer.allocUnsafe(body.byteLength + 4);
  frame.writeUInt32BE(body.byteLength, 0);
  body.copy(frame, 4);
  return frame;
}

function write(message) {
  process.stdout.write(encodeFrame(message));
}

function bounded(text) {
  if (text.length <= MAX_OUTPUT_CHARS) return text;
  return `${text.slice(0, MAX_OUTPUT_CHARS)}\n[truncated: first ${MAX_OUTPUT_CHARS} of ${text.length} chars]`;
}

function text(value) {
  if (typeof value === "string") return value;
  if (value === undefined) return "undefined";
  try {
    return JSON.stringify(value);
  } catch {
    return String(value);
  }
}

function errorText(value) {
  if (value && typeof value === "object" && typeof value.message === "string") {
    return value.message;
  }
  return text(value);
}

function makeDecoder() {
  let buffer = Buffer.alloc(0);
  return (chunk) => {
    buffer = Buffer.concat([buffer, chunk]);
    const items = [];
    while (buffer.byteLength >= 4) {
      const length = buffer.readUInt32BE(0);
      if (length > MAX_FRAME_BYTES) throw new Error("frame exceeds the size limit");
      if (buffer.byteLength < length + 4) break;
      items.push(JSON.parse(buffer.subarray(4, length + 4).toString("utf8")));
      buffer = buffer.subarray(length + 4);
    }
    return items;
  };
}

async function createGuest() {
  const quickjs = await newQuickJSWASMModuleFromVariant(variant);
  const runtime = quickjs.newRuntime();
  runtime.setMemoryLimit(MEMORY_LIMIT_BYTES);
  runtime.setMaxStackSize(STACK_LIMIT_BYTES);
  const vm = runtime.newContext();
  const bridge = vm.newObject();

  const install = vm.unwrapResult(
    vm.evalCode(
      `(bridge => {
    const { create, defineProperties, freeze } = Object;
    const ProxyCtor = Proxy;
    const ErrorCtor = Error;
    const parse = JSON.parse;
    const invoke = (name, ...args) => {
      if (!bridge.active) throw new ErrorCtor("The exec cell has ended.");
      return bridge[name](...args);
    };
    const surface = {
      tools: { get: () => bridge.tools },
      ALL_TOOLS: { get: () => bridge.metadata },
      text: { value: (...args) => invoke("text", ...args) },
      exit: { value: () => { throw freeze({ __codeModeExit: true }); } }
    };
    defineProperties(globalThis, surface);
    for (const name of ["process", "require", "module", "Buffer", "console", "fetch",
      "XMLHttpRequest", "WebSocket", "setInterval", "setImmediate", "queueMicrotask",
      "Atomics", "SharedArrayBuffer", "WebAssembly"]) {
      delete globalThis[name];
    }
    return (json) => {
      const metadata = parse(json);
      const target = create(null);
      for (let i = 0; i < metadata.length; i++) {
        const { jsName } = freeze(metadata[i]);
        target[jsName] = args => invoke("callTool", jsName, args);
      }
      bridge.metadata = freeze(metadata);
      bridge.tools = new ProxyCtor(freeze(target), {
        get(target, name) {
          if (typeof name !== "string" || name in target) return target[name];
          throw new ErrorCtor("Unknown or unavailable code mode tool: " + name);
        }
      });
    };
  })`,
      "setup.js",
    ),
  );
  const refresh = vm.unwrapResult(vm.callFunction(install, vm.undefined, bridge));
  install.dispose();
  const parse = vm.unwrapResult(vm.evalCode("JSON.parse"));
  return { vm, bridge, refresh, parse };
}

function jsonHandle(vm, parse, value) {
  const json = vm.newString(JSON.stringify(value));
  const parsed = vm.callFunction(parse, vm.undefined, json);
  json.dispose();
  if (parsed.error) {
    const dumped = vm.dump(parsed.error);
    parsed.error.dispose();
    throw new Error(`Cannot marshal host value: ${errorText(dumped)}`);
  }
  return parsed.value;
}

async function execute(message) {
  const source = message.source;
  if (typeof source !== "string" || source.length > MAX_SOURCE_CHARS) {
    throw new Error("JavaScript source exceeds the size limit.");
  }
  const timeoutMs = Math.min(Math.max(1, Number(message.timeoutMs) || 30_000), 30_000);
  const maxOutputChars = Math.min(
    Math.max(1, Number(message.maxOutputChars) || MAX_OUTPUT_CHARS),
    MAX_OUTPUT_CHARS,
  );
  const tools = Array.isArray(message.tools) ? message.tools : [];
  const guest = await createGuest();
  const { vm, bridge, refresh, parse } = guest;
  const runtime = vm.runtime;

  let interrupted = false;
  const deadline = Date.now() + timeoutMs;
  runtime.setInterruptHandler(() => {
    interrupted ||= Date.now() >= deadline;
    return interrupted;
  });

  let output = "";
  let nextId = 0;
  const pending = new Map();
  let hostFailure;
  const hostFailurePromise = new Promise((_, reject) => {
    hostFailure = reject;
  });

  const append = (value) => {
    const chunk = text(value);
    output = bounded(output.length === 0 ? chunk : `${output}\n${chunk}`);
  };

  const settle = (item) => {
    const deferred = pending.get(item.id);
    if (!deferred) return;
    pending.delete(item.id);
    try {
      if (item.ok) {
        const handle = jsonHandle(vm, parse, item.output ?? "");
        deferred.resolve(handle);
        handle.dispose();
      } else {
        const handle = vm.newError(item.error ?? "Nested tool call failed.");
        deferred.reject(handle);
        handle.dispose();
      }
      const jobs = runtime.executePendingJobs();
      if (jobs.error) {
        const dumped = vm.dump(jobs.error);
        jobs.error.dispose();
        throw new Error(errorText(dumped));
      }
    } finally {
      deferred.dispose();
    }
  };

  const decoder = makeDecoder();
  const onData = (chunk) => {
    try {
      for (const item of decoder(chunk)) {
        if (item.type === "tool_result") settle(item);
      }
    } catch (error) {
      hostFailure(error);
    }
  };
  process.stdin.on("data", onData);

  let response;
  try {
    vm.setProp(bridge, "active", vm.true);
    const callTool = vm.newFunction("__callTool", (nameHandle, argsHandle) => {
      const name = vm.getString(nameHandle);
      if (!tools.some((tool) => tool.jsName === name)) {
        throw new Error(`Tool "${name}" is not available in code mode.`);
      }
      const args = vm.dump(argsHandle);
      if (args === null || typeof args !== "object" || Array.isArray(args)) {
        throw new Error(`tools.${name} expects one object argument.`);
      }
      const id = String(nextId++);
      const deferred = vm.newPromise();
      pending.set(id, deferred);
      write({ type: "tool_call", id, name, args });
      return deferred.handle;
    });
    vm.setProp(bridge, "callTool", callTool);
    callTool.dispose();

    const appendText = vm.newFunction("__text", (valueHandle) => append(vm.dump(valueHandle)));
    vm.setProp(bridge, "text", appendText);
    appendText.dispose();

    const metadata = vm.newString(JSON.stringify(tools));
    try {
      vm.callFunction(refresh, vm.undefined, metadata).dispose();
    } finally {
      metadata.dispose();
    }

    const evaluated = vm.evalCode(`(async () => {\n${source}\n})()`, "exec.js");
    if (evaluated.error) {
      const dumped = vm.dump(evaluated.error);
      evaluated.error.dispose();
      throw new Error(errorText(dumped));
    }
    const promiseHandle = evaluated.value;
    const nativePromise = vm.resolvePromise(promiseHandle);
    promiseHandle.dispose();
    const jobs = runtime.executePendingJobs();
    if (jobs.error) {
      const dumped = vm.dump(jobs.error);
      jobs.error.dispose();
      throw new Error(errorText(dumped));
    }
    const settled = await Promise.race([nativePromise, hostFailurePromise]);
    let value;
    if (settled?.error) {
      const dumped = vm.dump(settled.error);
      settled.error.dispose();
      if (!(dumped && typeof dumped === "object" && dumped.__codeModeExit === true)) {
        throw new Error(errorText(dumped));
      }
    } else if (settled) {
      value = vm.dump(settled.value);
      settled.value.dispose();
    }
    response = {
      type: "complete",
      output,
      ...(value === undefined ? {} : { value: bounded(typeof value === "string" ? value : text(value)) }),
    };
  } catch (error) {
    response = { type: "error", error: errorText(error), output };
  } finally {
    process.stdin.off("data", onData);
    vm.setProp(bridge, "active", vm.false);
    for (const deferred of pending.values()) deferred.dispose();
    pending.clear();
    parse.dispose();
    refresh.dispose();
    bridge.dispose();
    vm.dispose();
    runtime.dispose();
  }
  write(response);
}

const decoder = makeDecoder();
let buffered = 0;
const onFirstFrame = (chunk) => {
  buffered += chunk.byteLength;
  let messages;
  try {
    messages = decoder(chunk);
  } catch (error) {
    process.stdin.off("data", onFirstFrame);
    write({ type: "error", error: errorText(error), output: "" });
    return;
  }
  if (messages.length === 0) {
    if (buffered > MAX_FRAME_BYTES) {
      process.stdin.off("data", onFirstFrame);
      write({ type: "error", error: "frame exceeds the size limit", output: "" });
    }
    return;
  }
  process.stdin.off("data", onFirstFrame);
  execute(messages[0]).catch((error) => {
    write({ type: "error", error: errorText(error), output: "" });
  });
};
process.stdin.on("data", onFirstFrame);

