#!/usr/bin/env node
/**
 * PLAN-0612 M3：`check:standalone` —— 单 clone 启动前置自检（严格剥离 ONE 的验收门）。
 *
 * 做什么：
 * 1. 从本仓库导出一份**没有父级目录**的副本到系统临时目录（默认 `git archive HEAD`，
 *    只含已跟踪文件；`--worktree` 用临时 index 打包工作树，便于提交前自检未提交改动，
 *    不会触碰真实 index）；
 * 2. 在副本内跑 `node packages/xhkit/src/stack-run.mts env-json --stack 1`：必须成功，且输出不含
 *    `cannot locate the one workspace root`；
 * 3. 在副本内跑 `node packages/xihe-cli/bin.mjs dev check --json`：只断言"不再依赖 one 根目录"
 *    （工具/端口状态随机器而变，不作为本门判据）；
 * 4. 扫描副本：`H:/`、`C:/Progra~`、跨仓库 `../scripts` 引用、`XIHE_ONE_ROOT` 必须为 0。
 *    扫描排除项及理由（避免后来者以为漏判）：
 *    - `docs/`：允许 DEV 文档描述「曾用路径」的历史说明（当前命令不得有，由 M2 的
 *      人工复核保证；本门只对可执行代码/配置做硬断言）。
 *    - `packages/ui/e2e/**`：既有 E2E fixture 里存在历史路径**示例字符串**（如输入框
 *      测试填的假路径），它们不是机器布局依赖；改为中性值属另一批清理，不在本门阻断。
 *    其余位置出现上述模式一律判违规。
 *
 * 用法：
 *   node packages/xhkit/src/gates/check-standalone.mts [--json] [--worktree] [--keep]
 * 退出码：0 = 通过；1 = 任一步失败/发现违规。
 */
import { spawnSync } from "node:child_process";
import { existsSync, mkdtempSync, readFileSync, readdirSync, rmSync, statSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, extname, join, relative, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const scriptDir = dirname(fileURLToPath(import.meta.url));
const projectRoot = resolve(scriptDir, "..", "..", "..", "..");
const args = process.argv.slice(2);
const asJson = args.includes("--json");
const useWorktree = args.includes("--worktree");
const keep = args.includes("--keep");

const TEXT_EXTENSIONS = new Set([
  ".mjs", ".js", ".cjs", ".ts", ".tsx", ".vue", ".json", ".jsonc", ".toml", ".sh", ".ps1",
  ".md", ".yml", ".yaml", ".properties", ".xml", ".txt", ".rs", ".py", ".java", ".sql", ".env",
  ".example", ".dev", ".test", ".prod", ".gitignore", ".dockerignore", ".lock",
]);
const SKIP_DIRS = new Set([
  ".git", "node_modules", "target", ".venv", "dist", "coverage", ".local", ".xihe-workspaces",
  ".xihe-stacks", ".pytest_cache", "__pycache__", ".tmp",
]);
const MAX_SCAN_BYTES = 512 * 1024;
/** 最近一次扫描因 `*.test.mjs` 夹具豁免跳过的文件数（task-1333）。 */
let fixtureFilesSkippedLast = 0;

const report = {
  plan: "PLAN-0612",
  check: "check:standalone",
  projectRoot,
  mode: useWorktree ? "worktree (temp index)" : "HEAD (git archive)",
  startedAt: new Date().toISOString(),
  steps: [],
  violations: [],
  ok: false,
};

function record(step, detail) {
  report.steps.push({ step, ...detail });
  if (!asJson) {
    const status = detail.ok === false ? "FAIL" : "OK";
    console.log(`[standalone] ${status} ${step}${detail.note ? ` — ${detail.note}` : ""}`);
    for (const violation of detail.violations ?? []) console.log(`[standalone]   ${violation}`);
  }
}

function run(command, argv, options = {}) {
  const result = spawnSync(command, argv, {
    encoding: "utf8",
    timeout: options.timeout ?? 180_000,
    windowsHide: true,
    ...options,
  });
  return {
    status: result.status,
    stdout: (result.stdout ?? "").toString(),
    stderr: (result.stderr ?? "").toString(),
    error: result.error ? String(result.error.message ?? result.error) : null,
  };
}

const tmpRoot = mkdtempSync(join(tmpdir(), "xihe-standalone-"));
const tarPath = join(tmpRoot, "repo.tar");

function buildArchive() {
  if (!useWorktree) {
    const archived = run("git", ["-C", projectRoot, "archive", "--format=tar", `--output=${tarPath}`, "HEAD"]);
    record("git archive HEAD", {
      ok: archived.status === 0,
      note: archived.status === 0 ? tarPath : archived.stderr.trim().slice(0, 400),
    });
    return archived.status === 0;
  }
  const indexFile = join(tmpRoot, "worktree.index");
  const git = (...argv) => run("git", ["-C", projectRoot, ...argv], {
    env: { ...process.env, GIT_INDEX_FILE: indexFile },
    timeout: 120_000,
  });
  const readTree = git("read-tree", "HEAD");
  const addAll = readTree.status === 0 ? git("add", "-A", ".") : { status: 1, stderr: readTree.stderr };
  const writeTree = addAll.status === 0 ? git("write-tree") : { status: 1, stderr: addAll.stderr };
  const tree = (writeTree.stdout ?? "").trim();
  const archived = writeTree.status === 0 && tree
    ? run("git", ["-C", projectRoot, "archive", "--format=tar", `--output=${tarPath}`, tree])
    : { status: 1, stderr: "write-tree failed" };
  const ok = readTree.status === 0 && addAll.status === 0 && writeTree.status === 0 && archived.status === 0;
  record("git archive（worktree via temp index）", {
    ok,
    note: ok ? `tree=${tree.slice(0, 12)}…` : (addAll.stderr || archived.stderr || readTree.stderr).trim().slice(0, 400),
  });
  return ok;
}

function extractArchive() {
  const extracted = run("tar", ["-xf", tarPath, "-C", tmpRoot]);
  if (extracted.status !== 0) {
    record("tar extract", { ok: false, note: extracted.stderr.trim().slice(0, 400) });
    return false;
  }
  // `git archive` 顶层即仓库根（通常带 <repo>/ 目录），定位到含 package.json 的那层。
  const candidates = [tmpRoot, ...readdirSync(tmpRoot).map((name) => join(tmpRoot, name))];
  const resolved = candidates.find((candidate) => {
    try {
      return statSync(candidate).isDirectory()
        && existsSync(join(candidate, "packages", "xhkit", "src", "stack-run.mts"));
    } catch {
      return false;
    }
  });
  if (!resolved) {
    record("locate checkout root", { ok: false, note: "no packages/xhkit/src/stack-run.mts in extracted archive" });
    return false;
  }
  report.extractRoot = resolved;
  record("locate checkout root", { ok: true, note: relative(tmpRoot, resolved) || "." });
  return true;
}

function sanitizedEnv() {
  const env = {};
  for (const [key, value] of Object.entries(process.env)) {
    if (key.startsWith("XIHE_")) continue;
    env[key] = value;
  }
  return env;
}

function checkStandaloneRuntime(root) {
  const env = sanitizedEnv();
  const envJson = run(process.execPath, [join(root, "packages", "xhkit", "src", "stack-run.mts"), "env-json", "--stack", "1"], {
    cwd: root,
    env,
    timeout: 120_000,
  });
  let parsed = null;
  try {
    parsed = JSON.parse(envJson.stdout);
  } catch {
    /* reported below */
  }
  const oneRootHint = (envJson.stdout + envJson.stderr).includes("cannot locate the one workspace root");
  const looksValid = envJson.status === 0 && parsed?.stackId === "stack-1" && parsed?.ports?.ui === 12630;
  record("stack-run env-json --stack 1", {
    ok: looksValid && !oneRootHint,
    note: looksValid
      ? `stackId=${parsed.stackId} ui=${parsed.ports.ui} cp=${parsed.ports.cp} pg=${parsed.ports.postgres}`
      : `exit=${envJson.status} stderr=${envJson.stderr.trim().slice(0, 400)}`,
    violations: oneRootHint ? ["output still mentions 'cannot locate the one workspace root'"] : [],
  });

  const devCheck = run(process.execPath, [join(root, "packages", "xihe-cli", "bin.mjs"), "dev", "check", "--json"], {
    cwd: root,
    env,
    timeout: 180_000,
  });
  const devCheckText = devCheck.stdout + devCheck.stderr;
  const mentionsOneRoot = /cannot locate the one workspace root|one workspace root above/i.test(devCheckText);
  record("xihe dev check（只读）", {
    ok: !mentionsOneRoot,
    note: `exit=${devCheck.status}（工具/端口状态随机器变化，不作为本门判据；只断言不依赖 one 根目录）`,
    violations: mentionsOneRoot ? ["dev check output mentions the ONE workspace root"] : [],
  });
  return looksValid && !oneRootHint && !mentionsOneRoot;
}

function walkFiles(root) {
  const files = [];
  const visit = (dir) => {
    let entries;
    try {
      entries = readdirSync(dir, { withFileTypes: true });
    } catch {
      return;
    }
    for (const entry of entries) {
      if (entry.isDirectory()) {
        if (SKIP_DIRS.has(entry.name)) continue;
        visit(join(dir, entry.name));
        continue;
      }
      if (!entry.isFile()) continue;
      const full = join(dir, entry.name);
      let size = 0;
      try {
        size = statSync(full).size;
      } catch {
        continue;
      }
      if (size > MAX_SCAN_BYTES) continue;
      const ext = extname(entry.name).toLowerCase();
      const isEnvFile = /^\.env(\.|$)/.test(entry.name);
      if (!TEXT_EXTENSIONS.has(ext) && !isEnvFile) continue;
      files.push(full);
    }
  };
  visit(root);
  return files;
}

function scanForbiddenPaths(root) {
  const violations = [];
  // task-1321：原正则 `(?:\.\.\/)+scripts\/([A-Za-z0-9._-]+)` 要求 `scripts/` 紧跟在
  // `../` 之后，于是 `../internal/A03-xihe/scripts/x.mjs` 这类「中间夹目录」的形状**完全不匹配**
  // —— 而 A03 的 mise.toml 里那 32 行正是这一族，门因此长期绿着看不见真断裂面。
  // 现在放行任意目录前缀：`<任意 ../ 组合>/<任意目录>/scripts/<f>`。
  const parentRef = /(?:\.\.\/)+(?:[A-Za-z0-9._-]+\/)*scripts\/([A-Za-z0-9._-]+)/g;
  // 本文件自身按设计包含这些模式（规则字面量 + 说明），不参与自扫。
  const SELF_EXEMPT = new Set(["packages/xhkit/src/gates/check-standalone.mts"]);
  // task-1333：`*.test.mjs` 里的这些形状是**夹具字面量**（用来驱动本门判据自身的正/负例），
  // 不是可执行引用 —— 整类不参与自扫，逐文件计数后由 main 打进读数，避免「跳过 = 静默」。
  const FIXTURE_EXEMPT = /\.test\.(?:mjs|mts)$/;
  let fixtureFilesSkipped = 0;
  // 只把**本机工作区布局**的写死路径判为违规；Windows 盘符语法本身（如单元测试里的
  // `H:\test` / `\\?\H:\Work`）是路径解析用例的合法样本，不算机器耦合，仅统计上报。
  const MACHINE_LAYOUT = [
    { re: /[A-Za-z]:[\\/]+zeogit\b/i, label: "this machine's workspace root (…:\\zeogit)" },
    { re: /[A-Za-z]:[\\/]+zeolib\b/i, label: "this machine's shared cache (…:\\zeolib)" },
    { re: /C:[\\/]+Progra~1/i, label: "hardcoded Windows program-file path (C:\\Progra~1)" },
  ];
  // 机器路径"有意例外"清单（task-119；每条带理由与日期）。
  // 判据：路径是**夹具/样本/历史说明**用途 ⇒ 进本表；是**运行期解析**用途 ⇒ 真违规，改代码不改门。
  const MACHINE_LAYOUT_EXEMPT = [
    { prefix: "docs/", why: "历史说明允许引用旧路径（门初建时的既有豁免）", since: "2026-11-13" },
    { prefix: "packages/ui/e2e/", why: "e2e fixture 里的既有样例字符串（门初建时的既有豁免）", since: "2026-11-13" },
    {
      prefix: "packages/ui/src/preview/",
      why: "预览 mock 的**样本数据**：mockData.ts:851-852 自述「证明本机真实 tool arguments 里盘符路径就长这样」⇒ 改成相对路径会让该 mock 失去存在意义",
      since: "2026-11-15",
    },
  ];
  let sampleDrivePaths = 0;
  for (const file of walkFiles(root)) {
    const rel = relative(root, file).replaceAll("\\", "/");
    // 排除面：**只对 MACHINE_LAYOUT 生效**（XIHE_ONE_ROOT / legacy message / parentRef 对下列路径仍全量生效）。
    // 每条必须带理由与日期 —— 裸路径表会变成"没人记得为什么"的豁免黑洞（task-119）。
    const machineLayoutExempt = MACHINE_LAYOUT_EXEMPT.find((entry) => rel.startsWith(entry.prefix));
    if (FIXTURE_EXEMPT.test(rel)) {
      fixtureFilesSkipped += 1;
      continue;
    }
    let text = "";
    try {
      text = readFileSync(file, "utf8");
    } catch {
      continue;
    }
    const lines = text.split(/\r?\n/);
    lines.forEach((line, index) => {
      // XIHE_ONE_ROOT 与旧错误文案在**任何位置**都是剥离失败：必须为 0。
      if (SELF_EXEMPT.has(rel)) return;
      if (/XIHE_ONE_ROOT/.test(line)) violations.push(`${rel}:${index + 1} XIHE_ONE_ROOT escape hatch`);
      if (/cannot locate the one workspace root/.test(line)) {
        violations.push(`${rel}:${index + 1} legacy ONE-root error message`);
      }
      /* parentRef 与豁免面**无关**：任何文件引用仓外脚本都会在单 clone 里炸，豁免面不再跳它
       * （2026-11-15 task-119 实测：docs/ + e2e/ + preview/ 三处豁免面里 parentRef 缺失目标数 = 0 ⇒ 收紧无新红）。
       *
       * task-1177（2026-11-26）：判据从「仓根 scripts/<name>」改成「**相对引用所在文件**解析后的目标」。
       * 原实现把 `packages/ui/src/.../__tests__/selectHygiene.spec.ts` 里
       * `../../../../../scripts/check-select-hygiene.mjs` 判成仓外 —— 而它真正解析到
       * `packages/ui/scripts/check-select-hygiene.mjs`（33 KB，包级脚本目录，真实存在）。
       * 门要判的语义是「**单 clone 里这个引用会不会炸**」，所以必须按同一套相对解析来判，
       * 而不是假定所有 `../scripts/x` 都指仓根。 */
      for (const match of line.matchAll(parentRef)) {
        const target = match[1];
        const rawRef = match[0];
        const repoRootTarget = join(root, "packages", "xhkit", "src", "gates", target);
        const relativeTarget = resolve(dirname(file), rawRef.replace(/scripts\/[A-Za-z0-9._-]+$/, ""), "scripts", target);
        if (existsSync(repoRootTarget) || existsSync(relativeTarget)) continue;
        violations.push(`${rel}:${index + 1} parent scripts reference whose target is not in repo: ${target}`);
      }
      if (machineLayoutExempt) return; // 豁免面只豁免**机器布局**这一类；XIHE_ONE_ROOT / legacy / parentRef 已在上方全量判过
      for (const pattern of MACHINE_LAYOUT) {
        if (pattern.re.test(line)) violations.push(`${rel}:${index + 1} ${pattern.label}`);
      }
      if (/\b[A-Za-z]:[\\/]/.test(line)) sampleDrivePaths += 1;
    });
  }
  report.sampleDrivePaths = sampleDrivePaths;
  fixtureFilesSkippedLast = fixtureFilesSkipped;
  return violations;
}

/* 只在**直接运行**时跑整条流程；被 import 时只导出判据函数。
 * 为什么需要这条：`task-1177` 要给 parentRef 判据做「目标改名 ⇒ 仍红」的隔离反证，
 * 而门本体要 `git archive` + 两次子进程（~20s/次）⇒ 反证不可能靠跑整条门来验证
 * 那个**局部**判据。导出 `scanForbiddenPaths` 后，反证可以在临时树上直接调用同一份实现，
 * 既不是另写模拟，也不必跑慢流程。（导入即执行的老写法是 task-1179 也踩过的同一类坑） */
/** 最近一次 scanForbiddenPaths 因「夹具豁免」跳过的 `*.test.mjs` 文件数（判据读数用）。 */
function fixtureFilesSkippedCount() {
  return fixtureFilesSkippedLast;
}
export { scanForbiddenPaths, fixtureFilesSkippedCount };

const isMain = process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url);

let ok = false;
if (isMain) {
try {
  if (buildArchive() && extractArchive()) {
    ok = checkStandaloneRuntime(report.extractRoot);
    const violations = scanForbiddenPaths(report.extractRoot);
    report.violations = violations;
    report.fixtureFilesSkipped = fixtureFilesSkippedCount();
    record("forbidden-path scan（例外面 3 条：docs/ · packages/ui/e2e/ · packages/ui/src/preview/，见 MACHINE_LAYOUT_EXEMPT）", {
      ok: violations.length === 0,
      note:
        (violations.length === 0 ? "0 violation" : `${violations.length} violation(s)`) +
        `；test 夹具豁免 ${report.fixtureFilesSkipped} 个文件（*.test.mjs 不参与自扫）`,
      violations: violations.slice(0, 40),
    });
    ok = ok && violations.length === 0;
  }
} finally {
  report.ok = ok;
  report.finishedAt = new Date().toISOString();
  report.tempRoot = tmpRoot;
  report.summary = report.steps.map(({ step, ok: stepOk }) => `${step}: ${stepOk ? "ok" : "fail"}`);
  if (!asJson) {
    console.log(`[standalone] ${ok ? "PASS" : "FAIL"} — ${report.mode}`);
    if (keep) console.log(`[standalone] kept temp copy: ${tmpRoot}`);
  }
  if (asJson) process.stdout.write(`${JSON.stringify(report, null, 2)}\n`);
  if (!keep) {
    try {
      rmSync(tmpRoot, { recursive: true, force: true });
    } catch (error) {
      console.error(`[standalone] WARN: could not remove temp copy ${tmpRoot}: ${error?.message ?? error}`);
    }
  }
}
}
if (isMain) process.exit(report.ok ? 0 : 1);
