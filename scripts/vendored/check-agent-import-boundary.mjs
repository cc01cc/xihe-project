#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-agent-import-boundary.mjs
// sha256: ef5fd1ec2aa309ba433b540884ef7d9a7f9706e974e5c0ba280c8f9446fc00e0  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * task-700｜Agent 导入边界三合一门（census #7；判据原文 A03-xihe/packages/agent/AGENTS.md:41,43,44,59）。
 *
 * 三条判据分档（卡面裁定，禁止三档都当阻断）：
 *   ① 阻断 —— `api/**`、`interfaces/**` 不得 import `langchain*` / `langgraph*`（含 `importlib.import_module`
 *      的字符串常量动态导入，和 TYPE_CHECKING 块内的 —— 边界是「不依赖 LangChain」，类型依赖同样是依赖，
 *      命中项会带 `typeChecking:true` 标记以便区分）。现状 0 命中。
 *   ② 阻断 —— `registry/**`、`agent/supervisor.py` 不得引用其他模块的 `_` 前缀私有符号
 *      （`from x import _y` 与 `importedModule._y` 两种形态）。现状 0 命中。
 *   ③ ratchet —— `LLM_*` 码字面量只允许出现在 `llm/error_classification.py`。现状 77 命中（卡面实测，
 *      本门用自己的抽取器复现同一读数），**不能生而为阻断门**，改为「文件 → 计数」基线，只许降不许升。
 *
 * 为什么必须用 Python `ast`：实测同一棵树上的文本口径给出 86 行 / 87 次，而真实字面量是 77 ——
 * 高出来的 10 处全是注释、docstring 与标识符（`# LLM_NOT_CONFIGURED via ...`、
 * `from ... import LLM_REQUEST_REJECTED`、`LITELLM_LOG`、`os.getenv("XIHE_LLM_PROVIDER", ...)`）。
 * 用文本匹配建门会把这 10 处假命中钉进基线，并把「消费常量」误报成「重复定义」。⇒ 本文件与其内嵌
 * Python 全程零文本模式匹配，只走 `ast` 节点。
 *
 * 退出码（fail-closed）：
 *   0 无违规（③ 允许存量，只要不超基线）
 *   1 ①② 命中，或 ③ 超过基线（只许降不许升）
 *   2 结构性失败：找不到解释器 / 包目录缺失 / **`ast` 解析失败** / 基线缺失或自相矛盾。
 *     「解析失败 ⇒ exit 2」是卡面硬约束：未知不等于安全，禁止把扫不动当成绿。
 *
 * 姿态：**未接线**（卡面第 3 条）。本门不改 `xh-commit.mjs`、不进 `lint` / `validate`，注册归 Lead。
 * 盲区（不假装没有）：② 只认「基名是已导入模块」的属性访问，`instance._priv` 这类经实例的私有访问
 * 无法从 AST 判定归属，不在覆盖内；③ 只扫 `src/`，`tests/` 按卡面排除。
 */
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const LF = String.fromCharCode(10);
const DEFAULT_ROOT = path.resolve(HERE, "..", "..", "..");
const REL_AGENT_SRC = path.join("A03-xihe", "packages", "agent", "src", "xihe_agent");
const REL_BASELINE = path.join("A03-xihe", "config", "agent-llm-code-literals-baseline.json");
const CANON_FILE = "llm/error_classification.py";

// 内嵌分析器：只报结构事实，判定与基线对比全在 Node 侧，便于 .test.mjs 直接喂夹具目录。
const PY_SOURCE = [
  "import ast, json, os, sys",
  "",
  "pkg = sys.argv[1]",
  "",
  "",
  "def code_name(v):",
  "    if not isinstance(v, str) or not v.startswith('LLM_') or len(v) <= 4:",
  "        return False",
  "    for ch in v[4:]:",
  "        if not (('A' <= ch <= 'Z') or ('0' <= ch <= '9') or ch == '_'):",
  "            return False",
  "    return True",
  "",
  "",
  "def lc(name):",
  "    top = (name or '').split('.')[0]",
  "    return top.startswith('langchain') or top.startswith('langgraph')",
  "",
  "",
  "def module_of(rel):",
  "    stem = rel[:-3]",
  "    parts = ['xihe_agent'] + [p for p in stem.split('/') if p and p != '__init__']",
  "    return '.'.join(parts)",
  "",
  "",
  "def resolve_level(mod, level, own):",
  "    segs = own.split('.')",
  "    base = '.'.join(segs[:len(segs) - level]) if level < len(segs) else 'xihe_agent'",
  "    if not base:",
  "        base = 'xihe_agent'",
  "    return base + ('.' + mod if mod else '')",
  "",
  "",
  "def type_checking_ids(tree):",
  "    out = set()",
  "    for node in ast.walk(tree):",
  "        if not isinstance(node, ast.If):",
  "            continue",
  "        t = node.test",
  "        name = t.id if isinstance(t, ast.Name) else (t.attr if isinstance(t, ast.Attribute) else '')",
  "        if name != 'TYPE_CHECKING':",
  "            continue",
  "        for sub in ast.walk(node):",
  "            if isinstance(sub, (ast.Import, ast.ImportFrom)):",
  "                out.add(id(sub))",
  "    return out",
  "",
  "",
  "def iter_files():",
  "    for dp, dn, fn in os.walk(pkg):",
  "        dn[:] = sorted(d for d in dn if d != '__pycache__')",
  "        for f in sorted(fn):",
  "            if f.endswith('.py'):",
  "                yield os.path.join(dp, f)",
  "",
  "",
  "parse_failures = []",
  "files_scanned = 0",
  "c1, c2, c3 = [], [], []",
  "c1_any, c2_any = [0], [0]",
  "canonical_defined = []",
  "",
  "for p in iter_files():",
  "    rel = os.path.relpath(p, pkg).replace(os.sep, '/')",
  "    files_scanned += 1",
  "    try:",
  "        tree = ast.parse(open(p, encoding='utf-8').read(), filename=rel)",
  "    except SyntaxError as exc:",
  "        parse_failures.append({'file': rel, 'line': exc.lineno or 0, 'message': exc.msg})",
  "        continue",
  "    own = module_of(rel)",
  "    tc = type_checking_ids(tree)",
  "    head = rel.split('/')[0]",
  "    modules = {}",
  "    for node in ast.walk(tree):",
  "        if isinstance(node, ast.Import):",
  "            for a in node.names:",
  "                modules[a.asname or a.name.split('.')[0]] = a.name",
  "        elif isinstance(node, ast.ImportFrom):",
  "            m = resolve_level(node.module or '', node.level, own) if node.level else (node.module or '')",
  "            for a in node.names:",
  "                if a.name != '*':",
  "                    modules[a.asname or a.name.split('.')[0]] = m + '.' + a.name",
  "    for node in ast.walk(tree):",
  "        if rel == '" + CANON_FILE + "' and isinstance(node, ast.Assign):",
  "            for t in node.targets:",
  "                if isinstance(t, ast.Name) and isinstance(node.value, ast.Constant) and code_name(node.value.value):",
  "                    canonical_defined.append({'name': t.id, 'value': node.value.value, 'line': node.lineno})",
  "        in_scope_2 = head == 'registry' or rel == 'agent/supervisor.py'",
  "        if isinstance(node, (ast.Import, ast.ImportFrom)):",
  "            if isinstance(node, ast.Import):",
  "                for a in node.names:",
  "                    if lc(a.name):",
  "                        c1_any[0] += 1",
  "                        if head in ('api', 'interfaces'):",
  "                            c1.append({'file': rel, 'line': node.lineno, 'module': a.name,",
  "                                       'statement': 'import ' + a.name, 'symbol': a.name,",
  "                                       'form': 'import', 'typeChecking': id(node) in tc})",
  "            else:",
  "                nm = node.module or ''",
  "                if node.level == 0 and lc(nm):",
  "                    c1_any[0] += 1",
  "                    if head in ('api', 'interfaces'):",
  "                        c1.append({'file': rel, 'line': node.lineno, 'module': nm,",
  "                                   'statement': 'from ' + nm + ' import ' + ','.join(a.name for a in node.names),",
  "                                   'symbol': ','.join(a.name for a in node.names),",
  "                                   'form': 'from-import', 'typeChecking': id(node) in tc})",
  "                src = resolve_level(nm, node.level, own) if node.level else nm",
  "                for a in node.names:",
  "                    if a.name.startswith('_') and src != own:",
  "                        c2_any[0] += 1",
  "                        if in_scope_2:",
  "                            c2.append({'file': rel, 'line': node.lineno, 'symbol': a.name,",
  "                                       'sourceModule': src, 'ownModule': own,",
  "                                       'statement': 'from ' + ('.' * node.level) + nm + ' import ' + a.name,",
  "                                       'form': 'from-import-private'})",
  "        elif isinstance(node, ast.Attribute):",
  "            if node.attr.startswith('_') and isinstance(node.value, ast.Name) and node.value.id in modules:",
  "                src = modules[node.value.id]",
  "                if src != own:",
  "                    c2_any[0] += 1",
  "                    if in_scope_2:",
  "                        c2.append({'file': rel, 'line': node.lineno, 'symbol': node.attr,",
  "                                   'sourceModule': src, 'ownModule': own,",
  "                                   'statement': node.value.id + '.' + node.attr,",
  "                                   'form': 'module-private-attr'})",
  "        elif isinstance(node, ast.Call):",
  "            f = node.func",
  "            fname = f.attr if isinstance(f, ast.Attribute) else (f.id if isinstance(f, ast.Name) else '')",
  "            if fname in ('import_module', '__import__') and node.args:",
  "                a0 = node.args[0]",
  "                if isinstance(a0, ast.Constant) and lc(str(a0.value)):",
  "                    c1.append({'file': rel, 'line': node.lineno, 'module': str(a0.value),",
  "                               'statement': fname + '(' + repr(a0.value) + ')', 'symbol': str(a0.value),",
  "                               'form': 'dynamic', 'typeChecking': False})",
  "        if (rel != '" + CANON_FILE + "' and isinstance(node, ast.Constant)",
  "                and isinstance(node.value, str) and code_name(node.value)):",
  "            c3.append({'file': rel, 'line': node.lineno, 'column': node.col_offset + 1, 'value': node.value})",
  "",
  "c1.sort(key=lambda d: (d['file'], d['line']))",
  "c2.sort(key=lambda d: (d['file'], d['line']))",
  "c3.sort(key=lambda d: (d['file'], d['line'], d['column']))",
  "print(json.dumps({'package': pkg, 'filesScanned': files_scanned, 'canonicalFile': '" + CANON_FILE + "',",
  "                  'canonicalDefined': canonical_defined, 'parseFailures': parse_failures,",
  "                  'c1Anywhere': c1_any[0], 'c2Anywhere': c2_any[0],",
  "                  'criterion1': c1, 'criterion2': c2, 'criterion3': c3}, ensure_ascii=False))",
].join(LF);

function fail(code, message) {
  console.error("[check-agent-import-boundary] " + code + ": " + message);
  return 2;
}

function parseArgs(argv) {
  const o = { root: DEFAULT_ROOT, agentSrc: null, baseline: null, json: false, writeBaseline: false, selftest: false };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === "--root") o.root = path.resolve(argv[++i]);
    else if (a === "--agent-src") o.agentSrc = path.resolve(argv[++i]);
    else if (a === "--baseline") o.baseline = path.resolve(argv[++i]);
    else if (a === "--json") o.json = true;
    else if (a === "--write-baseline") o.writeBaseline = true;
    else if (a === "--selftest") o.selftest = true;
    else if (a === "--python") o.python = argv[++i];
    else throw new Error("unknown argument: " + a);
  }
  if (!o.agentSrc) o.agentSrc = path.join(o.root, REL_AGENT_SRC);
  if (!o.baseline) o.baseline = path.join(o.root, REL_BASELINE);
  return o;
}

function pythonCandidates(options) {
  const repo = options.root;
  const list = [
    options.python,
    process.env.XH_PYTHON,
    path.join(repo, "A03-xihe", "packages", "agent", ".venv", "Scripts", "python.exe"),
    path.join(repo, "A03-xihe", "packages", "agent", ".venv", "bin", "python"),
    "python3",
    "python",
  ].filter(Boolean);
  return [...new Set(list)];
}

function probe(python, agentSrc) {
  const r = spawnSync(python, ["-", agentSrc], {
    input: PY_SOURCE,
    encoding: "utf8",
    maxBuffer: 64 * 1024 * 1024,
    timeout: 120000,
  });
  return r;
}

function analyze(options) {
  if (!fs.existsSync(options.agentSrc) || !fs.statSync(options.agentSrc).isDirectory()) {
    return { error: fail("E_NO_AGENT_SRC", "agent package dir not found: " + options.agentSrc) };
  }
  const tried = [];
  for (const candidate of pythonCandidates(options)) {
    const r = probe(candidate, options.agentSrc);
    if (r.error) { tried.push(candidate + " (" + r.error.code + ")"); continue; }
    if (r.status !== 0) {
      // 解释器存在但子进程非 0：分析器自身坏了 ⇒ 结构性失败，不允许当绿。
      return { error: fail("E_PYTHON_RUN_FAILED", candidate + " exit " + r.status + LF + (r.stderr || "").trim()) };
    }
    try {
      return { report: JSON.parse(r.stdout) };
    } catch (e) {
      return { error: fail("E_PYTHON_BAD_JSON", candidate + " emitted unparsable JSON: " + e.message) };
    }
  }
  return { error: fail("E_PYTHON_NOT_FOUND", "no usable python interpreter; tried:" + LF + tried.map((t) => "  " + t).join(LF)
    + LF + "hint: mise run setup:agent, or set XH_PYTHON / pass --python <exe>") };
}

function tallyByFile(items) {
  const m = new Map();
  for (const it of items) m.set(it.file, (m.get(it.file) || 0) + 1);
  return m;
}

function buildBaseline(report, root) {
  const tally = tallyByFile(report.criterion3);
  const files = {};
  for (const [k, v] of [...tally.entries()].sort()) files[k] = v;
  let commit = "unknown";
  const g = spawnSync("git", ["-C", path.join(root, "A03-xihe"), "rev-parse", "--short", "HEAD"], { encoding: "utf8", timeout: 20000 });
  if (g.status === 0) commit = g.stdout.trim();
  return {
    _note: "task-700 判据③ ratchet 基线（grandfather）。登记的是「`LLM_*` 码字面量出现在 " + CANON_FILE + " 之外」的存量，按「文件 → 计数」。只许降不许升：任一条目升高 ⇒ check-agent-import-boundary.mjs exit 1。降低后请跑 `--write-baseline` 收紧并 review 差异。本基线不代表这些字面量都合规——分类结论与本文件的收口建议见 internal/A03-xihe/evidence/2026-11-22-agent-import-gate/README.md。",
    generatedAt: new Date().toISOString(),
    a03Commit: commit,
    scanRoot: "packages/agent/src/xihe_agent",
    canonicalFile: CANON_FILE,
    total: report.criterion3.length,
    distinctCodes: [...new Set(report.criterion3.map((x) => x.value))].sort().length,
    files,
  };
}

function readBaseline(file) {
  if (!fs.existsSync(file)) return { error: fail("E_NO_BASELINE", "ratchet baseline not found: " + file + LF + "hint: node " + path.relative(process.cwd(), fileURLToPath(import.meta.url)) + " --write-baseline") };
  let doc;
  try {
    doc = JSON.parse(fs.readFileSync(file, "utf8"));
  } catch (e) {
    return { error: fail("E_BAD_BASELINE", file + " is not valid JSON: " + e.message) };
  }
  if (!doc || typeof doc !== "object" || !doc.files || typeof doc.files !== "object") {
    return { error: fail("E_BAD_BASELINE", file + " missing object field `files`") };
  }
  const sum = Object.values(doc.files).reduce((a, b) => a + Number(b), 0);
  if (!Number.isInteger(doc.total) || doc.total !== sum) {
    return { error: fail("E_BAD_BASELINE", file + " self-contradictory: total=" + doc.total + " but sum(files)=" + sum) };
  }
  for (const [k, v] of Object.entries(doc.files)) {
    if (!Number.isInteger(v) || v < 0) return { error: fail("E_BAD_BASELINE", file + " bad count for " + k + ": " + v) };
  }
  return { baseline: doc };
}

function evaluate(report, baseline) {
  const findings = [];
  for (const h of report.criterion1) {
    findings.push({ code: "E_LANGCHAIN_IMPORT", text: h.file + ":" + h.line + " " + h.statement + (h.typeChecking ? " (TYPE_CHECKING)" : "") + "  [" + h.form + "]" });
  }
  for (const h of report.criterion2) {
    findings.push({ code: "E_PRIVATE_SYMBOL_REFERENCE", text: h.file + ":" + h.line + " " + h.statement + "  -> " + h.sourceModule + " 私有符号 " + h.symbol + "  [" + h.form + "]" });
  }
  const tally = tallyByFile(report.criterion3);
  const ratchet = { increased: [], introduced: [], shrunk: 0, headroom: 0 };
  for (const [file, actual] of [...tally.entries()].sort()) {
    const allowed = baseline.files[file];
    if (allowed === undefined) {
      ratchet.increased.push({ file, before: 0, after: actual });
      findings.push({ code: "E_LLM_LITERAL_NEW_FILE", text: file + " 新引入 " + actual + " 处 LLM_* 码字面量（基线无此文件，上限 0）" });
    } else if (actual > allowed) {
      ratchet.increased.push({ file, before: allowed, after: actual });
      findings.push({ code: "E_LLM_LITERAL_INCREASE", text: file + " LLM_* 码字面量 " + allowed + " -> " + actual + "（ratchet 只许降不许升）" });
    } else if (actual < allowed) {
      ratchet.shrunk += 1;
      ratchet.headroom += allowed - actual;
    }
  }
  for (const [file, allowed] of Object.entries(baseline.files)) {
    if (!tally.has(file) && allowed > 0) {
      ratchet.shrunk += 1;
      ratchet.headroom += allowed;
    }
  }
  const actualTotal = report.criterion3.length;
  if (actualTotal > baseline.total) {
    findings.push({ code: "E_BASELINE_TOTAL_INCREASE", text: "总数 " + baseline.total + " -> " + actualTotal + "（基线只许降不许升）" });
  }
  return { findings, ratchet, actualTotal };
}

function summarize(report, evaluated, baselinePath, options) {
  const lines = [];
  lines.push("[check-agent-import-boundary] files=" + report.filesScanned
    + " c1=" + report.criterion1.length + " c2=" + report.criterion2.length
    + " c3=" + evaluated.actualTotal + "/baseline=" + (baselinePath ? JSON.parse(fs.readFileSync(baselinePath, "utf8")).total : "n/a")
    + " findings=" + evaluated.findings.length
    + " | agent-src=" + path.relative(options.root, report.package)
    + " | report-only(未接 validate/lint/commit)");
  if (evaluated.ratchet.shrunk > 0) {
    lines.push("[check-agent-import-boundary] NOTE ratchet 有 " + evaluated.ratchet.headroom + " 处存量已消失（" + evaluated.ratchet.shrunk + " 个文件），"
      + "请 `--write-baseline` 收紧基线（收紧属降低，允许；放宽禁止）");
  }
  return lines;
}

function selftest(options) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "agent-boundary-"));
  const write = (rel, text) => {
    const abs = path.join(root, rel);
    fs.mkdirSync(path.dirname(abs), { recursive: true });
    fs.writeFileSync(abs, text, "utf8");
  };
  try {
    // ① 反例 + 文本假命中诱饵（注释 / docstring / 相对导入不得计入）
    write("c1/xihe_agent/api/chat.py", [
      "# from langchain_openai import ChatOpenAI  <- 注释里的假命中",
      "from langchain_core.messages import HumanMessage",
      "def f():",
      "    return 'ok'",
    ].join(LF));
    write("c1/xihe_agent/interfaces/runner.py", [
      "\"\"\"This module never imports langgraph.\"\"\"",
      "from typing import Protocol",
      "class P(Protocol): pass",
    ].join(LF));
    // ② 反例（跨模块私有符号）+ 同模块私有 helper（合法诱饵）
    write("c2/xihe_agent/registry/registry.py", [
      "from ..tools.executor import _execute_tool",
      "from ..tools.registry import ToolRegistry",
      "def _local_helper(): return 1",
      "def use(): return _local_helper()",
    ].join(LF));
    write("c2/xihe_agent/agent/supervisor.py", [
      "from xihe_agent.tools import executor",
      "def go(): return executor._internal_run()",
    ].join(LF));
    write("c2/xihe_agent/tools/executor.py", "def _execute_tool(): pass\ndef _internal_run(): pass\n");
    write("c2/xihe_agent/tools/__init__.py", "");
    write("c2/xihe_agent/registry/__init__.py", "");
    write("c2/xihe_agent/agent/__init__.py", "");
    write("c2/xihe_agent/tools/registry.py", "class ToolRegistry: pass\n");
    // ③ ratchet 升高 + 新文件
    write("c3/xihe_agent/llm/api_sender.py", "x = 'LLM_PROVIDER_TIMEOUT'\ny = 'LLM_PROVIDER_ERROR'\n");
    write("c3/xihe_agent/api/other.py", "z = 'LLM_NOT_CONFIGURED'\n");
    // 解析失败
    write("c4/xihe_agent/api/broken.py", "def broken(:\n    pass\n");

    const cases = [];
    const runWith = (agentSrc, baselinePath) => {
      const args = [fileURLToPath(import.meta.url), "--agent-src", agentSrc];
      if (baselinePath) args.push("--baseline", baselinePath);
      if (options.python) args.push("--python", options.python);
      return spawnSync(process.execPath, args, { encoding: "utf8", timeout: 180000 });
    };
    const c1 = runWith(path.join(root, "c1", "xihe_agent"), writeBaselineIn(root, "c1"));
    cases.push({ name: "criterion1 blocks langchain import", status: c1.status, out: c1.stdout + c1.stderr, want: 1, needle: "E_LANGCHAIN_IMPORT" });
    const c2 = runWith(path.join(root, "c2", "xihe_agent"), writeBaselineIn(root, "c2"));
    cases.push({ name: "criterion2 blocks cross-module private symbol", status: c2.status, out: c2.stdout + c2.stderr, want: 1, needle: "E_PRIVATE_SYMBOL_REFERENCE" });
    const bl3 = path.join(root, "bl3.json");
    fs.writeFileSync(bl3, JSON.stringify({ total: 1, files: { "llm/api_sender.py": 1 } }), "utf8");
    const c3 = runWith(path.join(root, "c3", "xihe_agent"), bl3);
    cases.push({ name: "criterion3 ratchet blocks an increase", status: c3.status, out: c3.stdout + c3.stderr, want: 1, needle: "E_LLM_LITERAL_INCREASE" });
    const c4 = runWith(path.join(root, "c4", "xihe_agent"), writeBaselineIn(root, "c4"));
    cases.push({ name: "ast SyntaxError exits 2 (never green)", status: c4.status, out: c4.stdout + c4.stderr, want: 2, needle: "E_PARSE_FAILURE" });

    let bad = 0;
    for (const c of cases) {
      const ok = c.status === c.want && c.out.indexOf(c.needle) !== -1;
      if (!ok) bad += 1;
      console.log((ok ? "ok   " : "FAIL ") + c.name + "  (exit=" + c.status + " want=" + c.want + " needle=" + c.needle + ")");
    }
    // 假命中诱饵必须不报：c1 的 interfaces docstring、c2 的同模块 helper
    const decoyBad = cases[0].out.indexOf("interfaces/runner.py") !== -1 || cases[1].out.indexOf("_local_helper") !== -1;
    console.log((decoyBad ? "FAIL " : "ok   ") + "comment/docstring/local-private decoys are not reported");
    if (decoyBad) bad += 1;
    return bad === 0 ? 0 : 1;
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
}

function writeBaselineIn(root, sub) {
  const p = path.join(root, sub + ".baseline.json");
  fs.writeFileSync(p, JSON.stringify({ total: 0, files: {} }), "utf8");
  return p;
}

function main() {
  let options;
  try {
    options = parseArgs(process.argv.slice(2));
  } catch (e) {
    return fail("E_USAGE", e.message);
  }
  if (options.selftest) return selftest(options);

  const analyzed = analyze(options);
  if (analyzed.error) return analyzed.error;
  const report = analyzed.report;

  if (report.parseFailures.length > 0) {
    for (const f of report.parseFailures) {
      console.error("[check-agent-import-boundary] E_PARSE_FAILURE: " + f.file + ":" + f.line + " " + f.message + "  （ast 读不动 ⇒ 未知 ⇒ 判 2，不判绿）");
    }
    return 2;
  }

  if (options.writeBaseline) {
    const doc = buildBaseline(report, options.root);
    fs.writeFileSync(options.baseline, JSON.stringify(doc, null, 2) + LF, "utf8");
    console.log("[check-agent-import-boundary] wrote " + options.baseline + " total=" + doc.total + " files=" + Object.keys(doc.files).length);
    return 0;
  }

  const loaded = readBaseline(options.baseline);
  if (loaded.error) return loaded.error;
  const evaluated = evaluate(report, loaded.baseline);

  if (options.json) {
    console.log(JSON.stringify({ report, baseline: { path: options.baseline, total: loaded.baseline.total }, actualTotal: evaluated.actualTotal, findings: evaluated.findings, ratchet: evaluated.ratchet }, null, 2));
  } else {
    for (const f of evaluated.findings) console.error("[check-agent-import-boundary] " + f.code + ": " + f.text);
    for (const l of summarize(report, evaluated, options.baseline, options)) console.error(l);
  }
  return evaluated.findings.length > 0 ? 1 : 0;
}

process.exit(main());
