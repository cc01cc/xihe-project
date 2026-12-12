#!/usr/bin/env node
import { spawnSync } from "node:child_process";
import path from "node:path";

const repoRoot = path.resolve(process.cwd());
const filterScript = path.join(repoRoot, "packages/xhkit/src/gates/check-migration-test-coverage.mts");

const filter = spawnSync(process.execPath, [filterScript, "--test-filter"], { encoding: "utf8" });
if (filter.status !== 0) {
  process.stderr.write(filter.stderr || "");
  process.stderr.write("[test:cp:migration] 过滤清单求不出（check-migration-test-coverage.mts --test-filter 退出 " + filter.status + "）\n");
  process.exit(filter.status ?? 1);
}
const testFilter = (filter.stdout || "").trim();
if (!testFilter) {
  process.stderr.write("[test:cp:migration] 过滤清单为空 —— 拒绝执行 mvn（空 -Dtest 会跑全部或零个，两者都不是本任务语义）\n");
  process.exit(1);
}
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
