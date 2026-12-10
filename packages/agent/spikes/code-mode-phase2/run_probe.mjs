#!/usr/bin/env node
/**
 * Phase 2 code-mode spike probe: reproducible read-only demo.
 *
 * Run with `pnpm exec node run_probe.mjs` from this directory. It exercises the
 * same frame protocol as the Python host and prints the guest result.
 */
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";
import { dirname, join } from "node:path";

const here = dirname(fileURLToPath(import.meta.url));
const TOOL = {
  name: "echo",
  jsName: "echo",
  description: "Return the supplied text.",
  signature: "echo(text: string): string",
  parametersJsonSchema: {
    type: "object",
    properties: { text: { type: "string" } },
    required: ["text"],
    additionalProperties: false,
  },
  deferred: false,
};

function encode(message) {
  const body = Buffer.from(JSON.stringify(message), "utf8");
  const frame = Buffer.allocUnsafe(body.byteLength + 4);
  frame.writeUInt32BE(body.byteLength, 0);
  body.copy(frame, 4);
  return frame;
}

function decode(buffer) {
  const messages = [];
  while (buffer.byteLength >= 4) {
    const length = buffer.readUInt32BE(0);
    if (buffer.byteLength < length + 4) break;
    messages.push(JSON.parse(buffer.subarray(4, length + 4).toString("utf8")));
    buffer = buffer.subarray(length + 4);
  }
  return { messages, rest: buffer };
}

const child = spawn(process.execPath, [join(here, "guest.mjs")], {
  stdio: ["pipe", "pipe", "inherit"],
  env: { PATH: process.env.PATH, SystemRoot: process.env.SystemRoot },
  cwd: here,
});

let buffer = Buffer.alloc(0);
child.stdout.on("data", (chunk) => {
  buffer = Buffer.concat([buffer, chunk]);
  const parsed = decode(buffer);
  buffer = parsed.rest;
  for (const message of parsed.messages) {
    if (message.type === "tool_call") {
      child.stdin.write(encode({ type: "tool_result", id: message.id, ok: true, output: message.args.text }));
      continue;
    }
    console.log(JSON.stringify(message, null, 2));
    child.stdin.end();
  }
});

child.stdin.write(
  encode({
    type: "execute",
    source: "text(JSON.stringify({ all: ALL_TOOLS.map(t => ({ name: t.name, deferred: t.deferred })), value: await tools.echo({ text: 'ok' }) }));",
    tools: [TOOL],
    timeoutMs: 30_000,
    maxOutputChars: 100_000,
    runId: "spike-probe",
  }),
);

child.on("exit", (code) => {
  if (code !== 0) process.exitCode = code;
});

