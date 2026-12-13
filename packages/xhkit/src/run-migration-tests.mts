#!/usr/bin/env node
import { spawnSync } from "node:child_process";
import path from "node:path";

const repoRoot = path.resolve(process.cwd());
const testFilter = "*Migration*Test";
console.log("[test:cp:migration] -Dtest=" + testFilter);

const mvn = spawnSync("mvn", ["-o", "test", "-Dtest=" + testFilter], {
  cwd: path.join(repoRoot, "packages", "control-plane"),
  stdio: "inherit",
  shell: true, // Windows 上是 mvn.cmd，shell 解析扩展名
});
if (mvn.error) {
  process.stderr.write("[test:cp:migration] 起 mvn 失败：" + mvn.error.message + "\n");
  process.exit(1);
}
process.exit(mvn.status ?? 1);
