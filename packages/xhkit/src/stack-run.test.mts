import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdtempSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, isAbsolute, join, resolve } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";
import { resolveHostRoot } from "./host-root.mts";
import { A03_ROOT } from "./paths.mts";

const scriptsDir = fileURLToPath(new URL(".", import.meta.url));
const projectRoot = A03_ROOT;
const stackRun = resolve(scriptsDir, "stack-run.mts");

function envJsonAt(root, extraEnv = {}) {
  const env = { ...process.env, ...extraEnv };
  delete env.XIHE_STACK_ID;
  if (!Object.hasOwn(extraEnv, "XIHE_INSTANCE_ID")) delete env.XIHE_INSTANCE_ID;
  for (const key of [
    "XIHE_CP_API_TOKEN",
    "XIHE_RUNTIME_INBOUND_TOKEN",
    "XIHE_RUNTIME_SERVICE_TOKEN",
    "XIHE_AGENT_API_TOKEN",
    "XIHE_OPERATOR_TOKEN",
  ]) {
    if (!Object.hasOwn(extraEnv, key)) delete env[key];
  }
  const result = spawnSync(process.execPath, [stackRun, "env-json", "--stack", "3"], {
    cwd: root,
    env,
    encoding: "utf8",
    windowsHide: true,
  });
  return { result, env };
}

test("resolveHostRoot resolves relative values against the project root", () => {
  const result = resolveHostRoot(projectRoot, ".xihe-workspaces");
  assert.equal(result.wasRelative, true);
  assert.equal(result.value, resolve(projectRoot, ".xihe-workspaces"));
  assert.equal(isAbsolute(result.value), true);
});

test("resolveHostRoot keeps absolute values and normalizes them", () => {
  const absolute = resolve(projectRoot, ".xihe-workspaces");
  const result = resolveHostRoot(projectRoot, absolute);
  assert.equal(result.wasRelative, false);
  assert.equal(result.value, absolute);
});

test("resolveHostRoot treats blank values as unconfigured", () => {
  assert.deepEqual(resolveHostRoot(projectRoot, "   "), { value: "", wasRelative: false });
  assert.deepEqual(resolveHostRoot(projectRoot, undefined), { value: "", wasRelative: false });
});

test("stack-run env-json exposes an absolute hostRootResolved", () => {
  const env = { ...process.env };
  delete env.XIHE_WORKSPACE_HOST_ROOT;
  const result = spawnSync(process.execPath, [stackRun, "env-json"], {
    cwd: projectRoot,
    env,
    encoding: "utf8",
    windowsHide: true,
  });
  assert.equal(result.status, 0, result.stderr);
  const parsed = JSON.parse(result.stdout);
  assert.equal(isAbsolute(parsed.hostRootResolved), true);
  assert.equal(parsed.hostRootResolved, resolve(projectRoot, parsed.hostRoot));
  assert.equal(parsed.env.XIHE_WORKSPACE_HOST_ROOT, parsed.hostRootResolved);
});

test("stack-run env-json resolves a relative env override against the checkout", () => {
  const env = { ...process.env, XIHE_WORKSPACE_HOST_ROOT: ".custom-workspaces" };
  const result = spawnSync(process.execPath, [stackRun, "env-json"], {
    cwd: projectRoot,
    env,
    encoding: "utf8",
    windowsHide: true,
  });
  assert.equal(result.status, 0, result.stderr);
  const parsed = JSON.parse(result.stdout);
  assert.equal(parsed.hostRootResolved, resolve(projectRoot, ".custom-workspaces"));
});

test("stack-run env-json persists and injects one stable UUID per stack", (t) => {
  const root = mkdtempSync(join(tmpdir(), "stack-run-instance-id-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const first = envJsonAt(root);
  assert.equal(first.result.status, 0, first.result.stderr);
  const firstId = JSON.parse(first.result.stdout).env.XIHE_INSTANCE_ID;
  assert.match(firstId, /^[0-9a-f]{8}-[0-9a-f]{4}-[1-5][0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$/);
  assert.equal(
    readFileSync(join(root, ".xihe-stacks", "3", "instance-id"), "utf8"),
    `${firstId}\n`,
  );
  const second = envJsonAt(root);
  assert.equal(second.result.status, 0, second.result.stderr);
  assert.equal(JSON.parse(second.result.stdout).env.XIHE_INSTANCE_ID, firstId);
});

test("stack-run env-json rejects a legacy/non-UUID identity file", (t) => {
  const root = mkdtempSync(join(tmpdir(), "stack-run-instance-bad-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const file = join(root, ".xihe-stacks", "3", "instance-id");
  mkdirSync(dirname(file), { recursive: true });
  writeFileSync(file, "zeoneo@h:/zeogit/one/a03-xihe\n", "utf8");
  const { result } = envJsonAt(root);
  assert.equal(result.status, 2);
  assert.match(result.stderr, /canonical lowercase UUID/);
});

test("stack-run env-json exposes secret key names, lengths and sources but never values", (t) => {
  const root = mkdtempSync(join(tmpdir(), "stack-run-secrets-"));
  t.after(() => rmSync(root, { recursive: true, force: true }));
  const { result } = envJsonAt(root);
  assert.equal(result.status, 0, result.stderr);
  const parsed = JSON.parse(result.stdout);
  const keys = [
    "XIHE_RUNTIME_INBOUND_TOKEN",
    "XIHE_RUNTIME_SERVICE_TOKEN",
    "XIHE_AGENT_API_TOKEN",
    "XIHE_OPERATOR_TOKEN",
  ];
  assert.deepEqual(Object.keys(parsed.secrets).sort(), [...keys].sort());
  for (const key of keys) {
    assert.equal(parsed.secrets[key].length, 64);
    assert.ok(["generated", "file", "env"].includes(parsed.secrets[key].source));
    assert.equal(Object.hasOwn(parsed.secrets[key], "value"), false);
    assert.equal(Object.hasOwn(parsed.env, key), false);
  }
  assert.match(parsed.secretsFile, /^\.xihe-stacks\/3\/secrets\.env$/);
  const file = readFileSync(join(root, ".xihe-stacks", "3", "secrets.env"), "utf8");
  for (const line of file.split(/\r?\n/)) {
    if (!line || line.startsWith("#")) continue;
    const value = line.slice(line.indexOf("=") + 1);
    assert.equal(result.stdout.includes(value), false, "env-json must not print a secret value");
  }
});

test("stack-run wires per-target token injection and the shared secrets loader", () => {
  const source = readFileSync(stackRun, "utf8");
  assert.match(source, /loadOrCreateStackSecrets\(/);
  assert.match(source, /stackSecretEnvForTarget\(target, stackSecrets\)/);
  assert.match(source, /stackSecretEnvAll\(stackSecrets\)/);
  assert.match(source, /withoutStackTokenEnv/);
});

test("both CP launch paths inject the resolved stack UUID into child env", () => {
  const stackRunSource = readFileSync(stackRun, "utf8");
  const devStackSource = readFileSync(resolve(scriptsDir, "dev-stack.mts"), "utf8");
  assert.match(stackRunSource, /baseEnv\.XIHE_INSTANCE_ID = stackInstanceId/);
  assert.match(stackRunSource, /XIHE_INSTANCE_ID: stackInstanceId/);
  assert.match(devStackSource, /XIHE_INSTANCE_ID: stackInstanceId/);
});

// --- task-172 (D-1532 ④): dev lanes opt in to the seeded admin ----------------
// The product default is "no seeded admin" (application.properties ships
// cp.bootstrap.seed-admin=${XIHE_SEED_ADMIN:false} so a fresh install reaches /onboarding).
// The dev lanes keep the old convention (an empty database already has admin@xihe.local):
// packages/xhkit/src/dev-stack.mts injects only XIHE_DEV_ADMIN_PASSWORD and expects DataSeeder to
// create the row, and reset-admin is UPDATE-only => without the opt-in the first stack
// start on an empty database leaves nobody able to log in.
// These three tests pin the wiring: one for each of the two spawn paths plus the
// "operator value wins" rule (a lane default must never override an explicit setting).

test("stack-run fills XIHE_SEED_ADMIN=true for dev lanes when the operator did not set it", () => {
  const env = { ...process.env };
  delete env.XIHE_SEED_ADMIN;
  const result = spawnSync(process.execPath, [stackRun, "env-json"], {
    cwd: projectRoot,
    env,
    encoding: "utf8",
    windowsHide: true,
  });
  assert.equal(result.status, 0, result.stderr);
  assert.equal(JSON.parse(result.stdout).env.XIHE_SEED_ADMIN, "true");
});

test("stack-run keeps an explicit XIHE_SEED_ADMIN (the lane default never overrides the operator)", () => {
  const result = spawnSync(process.execPath, [stackRun, "env-json"], {
    cwd: projectRoot,
    env: { ...process.env, XIHE_SEED_ADMIN: "false" },
    encoding: "utf8",
    windowsHide: true,
  });
  assert.equal(result.status, 0, result.stderr);
  assert.equal(JSON.parse(result.stdout).env.XIHE_SEED_ADMIN, "false");
});

test("dev-stack puts XIHE_SEED_ADMIN into the frozen childEnv of the spawned services", () => {
  // Static wiring pin: dev-stack spawns CP through cellEnv built inline (it is a CLI, there
  // is no seam to call), so the guard reads the source and requires the key inside that same
  // frozen object literal as the dev-admin password. If someone drops the line the stack
  // silently goes back to "empty database => no account", which is exactly the failure this
  // test exists to prevent.
  const source = readFileSync(resolve(scriptsDir, "dev-stack.mts"), "utf8");
  const block = source.match(/childEnv = Object\.freeze\(\{[\s\S]{0,400}?XIHE_SEED_ADMIN[\s\S]{0,200}?\}\)/);
  assert.notEqual(block, null, "dev-stack.mjs must set XIHE_SEED_ADMIN inside childEnv");
  assert.match(block[0], /XIHE_DEV_ADMIN_PASSWORD: devAdmin\.password/, "the seed switch belongs to the same env literal as the dev-admin password");
});

/* --------------------------------------- task-1119: frozen UI carrier (940 F14) */

/** Run `stack-run.mjs ui-argv` without XIHE_UI_MODE and return the parsed payload. */
function uiArgv(extraArgs = [], extraEnv = {}) {
  const env = { ...process.env, ...extraEnv };
  if (!Object.hasOwn(extraEnv, "XIHE_UI_MODE")) delete env.XIHE_UI_MODE;
  const result = spawnSync(process.execPath, [stackRun, "ui-argv", "--stack", "4", ...extraArgs], {
    cwd: projectRoot,
    env,
    encoding: "utf8",
    windowsHide: true,
  });
  assert.equal(result.status, 0, result.stderr);
  const start = result.stdout.indexOf("{");
  return JSON.parse(result.stdout.slice(start));
}

test("ui-argv keeps the default ui argv byte-identical to the dev-server launch", () => {
  // 940-F14 的另一半：加了 frozen 之后**不许**顺手改默认路径。
  // 判据是 argv 逐项相等，而不是「看起来还像 vite dev」——后者读日志不成立（日志会被捕获成管道）。
  const payload = uiArgv();
  assert.equal(payload.mode, "dev");
  assert.equal(payload.modeSource, "default");
  assert.deepEqual(payload.argv, [
    resolve(scriptsDir, "dev-ui-host.mts"),
    "--mode",
    "dev",
    "--host",
    "127.0.0.1",
    "--strictPort",
  ]);
});

test("ui-argv switches to the frozen form only when the switch is given", () => {
  assert.equal(uiArgv([], { XIHE_UI_MODE: "frozen" }).mode, "frozen");
  assert.equal(uiArgv(["--ui=frozen"]).modeSource, "flag");
  const argv = uiArgv(["--ui=frozen"]).argv;
  // `--mode dev` 必须留在原位（它决定 `.env.*` 档），frozen 只能**追加** `--ui-mode frozen`。
  assert.deepEqual(argv, [
    resolve(scriptsDir, "dev-ui-host.mts"),
    "--mode",
    "dev",
    "--ui-mode",
    "frozen",
    "--host",
    "127.0.0.1",
    "--strictPort",
  ]);
});

test("ui-argv refuses two mode sources at once (no silent precedence)", () => {
  // 与 --cp-no-rebuild 同纪律：两个来源同时给出 ⇒ 报错，不猜。
  const result = spawnSync(process.execPath, [stackRun, "ui-argv", "--stack", "4", "--ui=frozen"], {
    cwd: projectRoot,
    env: { ...process.env, XIHE_UI_MODE: "dev" },
    encoding: "utf8",
    windowsHide: true,
  });
  assert.equal(result.status, 2);
  assert.match(result.stderr, /只允许一个来源生效/);
});

test("ui-argv rejects an unknown mode instead of falling back to dev", () => {
  const result = spawnSync(process.execPath, [stackRun, "ui-argv", "--stack", "4"], {
    cwd: projectRoot,
    env: { ...process.env, XIHE_UI_MODE: "static" },
    encoding: "utf8",
    windowsHide: true,
  });
  assert.equal(result.status, 2);
  assert.match(result.stderr, /unknown UI mode/);
});

