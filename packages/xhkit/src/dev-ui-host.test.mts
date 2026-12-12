import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

const projectRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../..");
const uiRoot = path.join(projectRoot, "packages", "ui");
const wrapper = fileURLToPath(new URL("./dev-ui-host.mts", import.meta.url));
const viteEntry = path.join(uiRoot, "node_modules", "vite", "bin", "vite.js");

test("dev-ui-host resolves Vite from its module location when launched with the UI cwd", () => {
  assert.equal(fs.existsSync(viteEntry), true, `missing real Vite entry ${viteEntry}`);
  assert.equal(
    fs.existsSync(path.join(uiRoot, "packages", "ui", "node_modules", "vite", "bin", "vite.js")),
    false,
    "the UI cwd must not accidentally resolve a nested packages/ui",
  );

  const logsDir = fs.mkdtempSync(path.join(os.tmpdir(), "xihe-dev-ui-"));
  try {
    const result = spawnSync(process.execPath, [wrapper, "--version"], {
      cwd: uiRoot,
      encoding: "utf8",
      timeout: 20_000,
      windowsHide: true,
      env: { ...process.env, XIHE_LOG_DIR: logsDir },
    });

    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stdout, /^vite\/\d+\.\d+\.\d+/m);
  } finally {
    fs.rmSync(logsDir, { recursive: true, force: true });
  }
});
