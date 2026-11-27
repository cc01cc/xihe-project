#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-agent-import-boundary.test.mjs
// sha256: 70627465c112dd59e9c2ae2f8f0b4c81fd2378e065a8a7043e10a14ec409b004  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * task-700｜check-agent-import-boundary.mjs 的正反分支测试（node --test）。
 *
 * 覆盖卡面每一条硬约束：
 *   ① 反例必须真红 —— api/interfaces import langchain/langgraph ⇒ exit 1 + E_LANGCHAIN_IMPORT（含 file:line）。
 *   ② 反例必须真红 —— registry/supervisor 引用跨模块 `_` 私有符号 ⇒ exit 1 + E_PRIVATE_SYMBOL_REFERENCE。
 *   ③ ratchet —— 超过基线 / 新文件 ⇒ exit 1；持平或下降 ⇒ exit 0（并提示收紧）。
 *   ④ 未知不等于安全 —— ast 语法错误 / 基线缺失 / 基线与自身矛盾 ⇒ exit 2。
 *   ⑤ ast 非正则 —— 注释、docstring、prose 里的 "langchain" / "LLM_*"、以及跨模块常量消费都不得计入。
 *   ⑥ 元测试 —— 提交的基线总数**不增长**（总数封顶 + 实时扫描不超基线），且门在真实树上为 0 findings。
 *
 * 夹具用临时目录造最小包树（同 check-naming-terms.test.mjs 风格），finally 里清掉。
 */
import assert from "node:assert/strict";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { spawnSync } from "node:child_process";
import test from "node:test";
import { fileURLToPath } from "node:url";

const HERE = path.dirname(fileURLToPath(import.meta.url));
const SCRIPT = path.join(HERE, "check-agent-import-boundary.mjs");
const ONE_ROOT = path.resolve(HERE, "..", "..", "..");
const LIVE_BASELINE = path.join(ONE_ROOT, "A03-xihe", "config", "agent-llm-code-literals-baseline.json");
const LIVE_AGENT_SRC = path.join(ONE_ROOT, "A03-xihe", "packages", "agent", "src", "xihe_agent");
const LF = String.fromCharCode(10);

// 硬失败而不是 skip：解释器缺失时 ③ 完全无法判定，跳过=假绿。
function findPython() {
  const candidates = [
    process.env.XH_PYTHON,
    path.join(ONE_ROOT, "A03-xihe", "packages", "agent", ".venv", "Scripts", "python.exe"),
    path.join(ONE_ROOT, "A03-xihe", "packages", "agent", ".venv", "bin", "python"),
    "python3",
    "python",
  ].filter(Boolean);
  for (const c of candidates) {
    const r = spawnSync(c, ["-c", "print(1)"], { encoding: "utf8", timeout: 30000 });
    if (!r.error && r.status === 0) return c;
  }
  throw new Error("no python interpreter found; ast-based gate and its tests cannot be evaluated");
}

const PYTHON = findPython();

function makePkg(files) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), "agent-boundary-"));
  for (const rel of Object.keys(files)) {
    const abs = path.join(root, "xihe_agent", rel);
    fs.mkdirSync(path.dirname(abs), { recursive: true });
    fs.writeFileSync(abs, files[rel], "utf8");
  }
  return root;
}

function makeBaseline(root, doc) {
  const p = path.join(root, "baseline.json");
  fs.writeFileSync(p, JSON.stringify(doc), "utf8");
  return p;
}

function run(agentSrc, baseline, extra) {
  const args = [SCRIPT, "--agent-src", agentSrc, "--python", PYTHON].concat(extra || []);
  if (baseline !== null) args.push("--baseline", baseline);
  const r = spawnSync(process.execPath, args, { encoding: "utf8", timeout: 180000 });
  return { status: r.status, out: (r.stdout || "") + (r.stderr || "") };
}

function withPkg(files, fn) {
  const root = makePkg(files);
  try {
    return fn(root);
  } finally {
    fs.rmSync(root, { recursive: true, force: true });
  }
}

const EMPTY_BASELINE = { total: 0, files: {} };

// ---------------------------------------------------------------- ① 阻断

test("① blocks `from langchain_* import` under api/ and names file:line", () => {
  withPkg({ "api/chat.py": "from langchain_core.messages import HumanMessage" + LF }, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE));
    assert.equal(r.status, 1, r.out);
    assert.match(r.out, /E_LANGCHAIN_IMPORT/);
    assert.match(r.out, /api\/chat\.py:1 /);
    assert.match(r.out, /from langchain_core\.messages import HumanMessage/);
  });
});

test("① blocks `import langgraph*` under interfaces/", () => {
  withPkg({ "interfaces/runner.py": "import langgraph.graph" + LF }, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE));
    assert.equal(r.status, 1, r.out);
    assert.match(r.out, /interfaces\/runner\.py:1 /);
  });
});

test("① blocks dynamic importlib.import_module('langchain…') — string bypass is not a loophole", () => {
  withPkg({ "api/x.py": "import importlib" + LF + "m = importlib.import_module('langchain_openai')" + LF }, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE));
    assert.equal(r.status, 1, r.out);
    assert.match(r.out, /E_LANGCHAIN_IMPORT/);
    assert.match(r.out, /dynamic/);
  });
});

test("① comment / docstring / relative-import decoys are NOT reported (proves ast, not regex)", () => {
  const src = [
    "# we deliberately never `from langchain_openai import ChatOpenAI` here",
    '"""This module talks to no langgraph runtime at all."""',
    "from . import langchain_local_helper",
    "from xihe_agent.llm.error_classification import LLM_REQUEST_REJECTED",
    "def f():",
    "    return 'import langchain_core inside a string'",
  ].join(LF) + LF;
  withPkg({ "api/clean.py": src, "api/langchain_local_helper.py": "" }, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE));
    assert.equal(r.status, 0, r.out);
    assert.doesNotMatch(r.out, /E_LANGCHAIN_IMPORT/);
  });
});

// ---------------------------------------------------------------- ② 阻断

test("② blocks `from ..other import _private` inside registry/", () => {
  const files = {
    "registry/registry.py": "from ..tools.executor import _execute_tool" + LF,
    "tools/executor.py": "def _execute_tool(): pass" + LF,
    "tools/__init__.py": "",
    "registry/__init__.py": "",
  };
  withPkg(files, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE));
    assert.equal(r.status, 1, r.out);
    assert.match(r.out, /E_PRIVATE_SYMBOL_REFERENCE/);
    assert.match(r.out, /registry\/registry\.py:1 /);
    assert.match(r.out, /_execute_tool/);
  });
});

test("② blocks `importedModule._private` attribute access in agent/supervisor.py", () => {
  const files = {
    "agent/supervisor.py": "from xihe_agent.tools import executor" + LF + "def go(): return executor._internal_run()" + LF,
    "tools/executor.py": "def _internal_run(): pass" + LF,
    "tools/__init__.py": "",
    "agent/__init__.py": "",
  };
  withPkg(files, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE));
    assert.equal(r.status, 1, r.out);
    assert.match(r.out, /agent\/supervisor\.py:2 /);
    assert.match(r.out, /module-private-attr/);
  });
});

test("② same-module private helper and `self._x` are NOT private cross-module refs", () => {
  const files = {
    "registry/registry.py": [
      "class R:",
      "    def __init__(self):",
      "        self._cache = {}",
      "    def run(self):",
      "        return _normalize(1)",
      "def _normalize(x):",
      "    return x",
    ].join(LF) + LF,
    "registry/__init__.py": "",
  };
  withPkg(files, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE));
    assert.equal(r.status, 0, r.out);
  });
});

test("② a cross-module private import OUTSIDE registry/supervisor is out of scope", () => {
  const files = {
    "app_state.py": "from xihe_agent.tools.executor import _execute_tool" + LF,
    "tools/executor.py": "def _execute_tool(): pass" + LF,
    "tools/__init__.py": "",
  };
  withPkg(files, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE));
    assert.equal(r.status, 0, r.out);
  });
});

// ---------------------------------------------------------------- ③ ratchet

test("③ blocks an increase above the per-file baseline", () => {
  const files = { "llm/api_sender.py": "a = 'LLM_PROVIDER_TIMEOUT'" + LF + "b = 'LLM_PROVIDER_ERROR'" + LF };
  withPkg(files, (root) => {
    const bl = makeBaseline(root, { total: 1, files: { "llm/api_sender.py": 1 } });
    const r = run(path.join(root, "xihe_agent"), bl);
    assert.equal(r.status, 1, r.out);
    assert.match(r.out, /E_LLM_LITERAL_INCREASE/);
    assert.match(r.out, /1 -> 2/);
  });
});

test("③ blocks a brand-new file that baseline does not know (ceiling 0)", () => {
  const files = { "api/new.py": "x = 'LLM_NOT_CONFIGURED'" + LF };
  withPkg(files, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE));
    assert.equal(r.status, 1, r.out);
    assert.match(r.out, /E_LLM_LITERAL_NEW_FILE/);
  });
});

test("③ allows a decrease and tells you to tighten the baseline", () => {
  const files = { "llm/api_sender.py": "a = 'LLM_PROVIDER_TIMEOUT'" + LF };
  withPkg(files, (root) => {
    const bl = makeBaseline(root, { total: 2, files: { "llm/api_sender.py": 2 } });
    const r = run(path.join(root, "xihe_agent"), bl);
    assert.equal(r.status, 0, r.out);
    assert.match(r.out, /--write-baseline/);
  });
});

test("③ identifiers, imports and comments are NOT literals (no double-counting)", () => {
  const files = {
    "llm/base.py": [
      "from xihe_agent.llm.error_classification import LLM_REQUEST_REJECTED",
      "# LLM_NOT_CONFIGURED appears in a comment only",
      "PROVIDER = os.getenv('XIHE_LLM_PROVIDER', 'deepseek')",
      "def f(code):",
      "    return code == LLM_REQUEST_REJECTED",
    ].join(LF) + LF,
  };
  withPkg(files, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE), ["--json"]);
    assert.equal(r.status, 0, r.out);
    const doc = JSON.parse(r.out);
    assert.equal(doc.actualTotal, 0, "0 exact LLM_* string literals expected");
  });
});

test("③ the canonical owner file itself is excluded from the ratchet", () => {
  const files = {
    "llm/error_classification.py": "LLM_REQUEST_REJECTED = 'LLM_REQUEST_REJECTED'" + LF,
  };
  withPkg(files, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE), ["--json"]);
    assert.equal(r.status, 0, r.out);
    assert.equal(JSON.parse(r.out).actualTotal, 0);
  });
});

// ---------------------------------------------------------------- 结构性失败 ⇒ exit 2

test("ast SyntaxError ⇒ exit 2, never green", () => {
  withPkg({ "api/broken.py": "def broken(:" + LF + "    pass" + LF }, (root) => {
    const r = run(path.join(root, "xihe_agent"), makeBaseline(root, EMPTY_BASELINE));
    assert.equal(r.status, 2, r.out);
    assert.match(r.out, /E_PARSE_FAILURE/);
    assert.match(r.out, /api\/broken\.py/);
  });
});

test("missing baseline ⇒ exit 2 (no silent ratchet bypass)", () => {
  withPkg({ "api/x.py": "" }, (root) => {
    const r = run(path.join(root, "xihe_agent"), path.join(root, "nope.json"));
    assert.equal(r.status, 2, r.out);
    assert.match(r.out, /E_NO_BASELINE/);
  });
});

test("self-contradictory baseline (total != sum(files)) ⇒ exit 2", () => {
  withPkg({ "api/x.py": "" }, (root) => {
    const bl = makeBaseline(root, { total: 5, files: { "llm/models.py": 1 } });
    const r = run(path.join(root, "xihe_agent"), bl);
    assert.equal(r.status, 2, r.out);
    assert.match(r.out, /E_BAD_BASELINE/);
  });
});

// ---------------------------------------------------------------- 元测试（真实树）

test("meta: committed baseline is internally consistent and total does not grow past 77", () => {
  assert.ok(fs.existsSync(LIVE_BASELINE), "baseline must be committed: " + LIVE_BASELINE);
  const doc = JSON.parse(fs.readFileSync(LIVE_BASELINE, "utf8"));
  const sum = Object.values(doc.files).reduce((a, b) => a + b, 0);
  assert.equal(doc.total, sum, "baseline.total must equal sum(files)");
  // 77 = 2026-11-22 task-700 实测读数（84 总数 − error_classification.py 内 7 个定义）。
  // 用「上限」而不是等号：合法下降后基线可以在 review 下收紧，但绝不允许回涨。
  assert.ok(doc.total <= 77, "baseline total grew past the pinned 77: " + doc.total);
  for (const [file, count] of Object.entries(doc.files)) {
    assert.ok(Number.isInteger(count) && count > 0, "bad count for " + file);
  }
});

test("meta: live tree does not exceed baseline, gate is green, extractor is NOT vacuous", () => {
  const r = run(LIVE_AGENT_SRC, LIVE_BASELINE, ["--json"]);
  assert.equal(r.status, 0, r.out);
  const doc = JSON.parse(r.out);
  const baseline = JSON.parse(fs.readFileSync(LIVE_BASELINE, "utf8"));
  assert.equal(doc.findings.length, 0, JSON.stringify(doc.findings, null, 2));
  assert.equal(doc.report.criterion1.length, 0);
  assert.equal(doc.report.criterion2.length, 0);
  assert.ok(doc.actualTotal <= baseline.total, "c3 grew: " + doc.actualTotal + " > " + baseline.total);
  // 防空转：抽取器在整棵树上确实能看到 langchain 导入与跨模块私有引用，
  // 否则「in-scope=0」可能只是「什么也没扫到」。
  assert.ok(doc.report.c1Anywhere > 0, "extractor saw zero langchain imports package-wide — gate may be vacuous");
  assert.ok(doc.report.c2Anywhere > 0, "extractor saw zero private refs package-wide — gate may be vacuous");
  assert.ok(doc.report.filesScanned >= 100, "expected to scan the whole agent src tree");
});

test("meta: --write-baseline round-trips to LF-only JSON matching the live scan", () => {
  // 只对临时目标执行，绝不写真实基线（避免测试污染提交物）。
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "agent-boundary-wb-"));
  try {
    const target = path.join(tmp, "baseline.json");
    const w = spawnSync(process.execPath, [SCRIPT, "--agent-src", LIVE_AGENT_SRC, "--python", PYTHON, "--baseline", target, "--write-baseline"], { encoding: "utf8", timeout: 180000 });
    assert.equal(w.status, 0, w.stdout + w.stderr);
    const text = fs.readFileSync(target, "utf8");
    assert.ok(text.indexOf("\r\n") === -1, "baseline must be LF-only");
    const doc = JSON.parse(text);
    const live = JSON.parse(fs.readFileSync(LIVE_BASELINE, "utf8"));
    assert.equal(doc.total, live.total);
    assert.deepEqual(doc.files, live.files);
  } finally {
    fs.rmSync(tmp, { recursive: true, force: true });
  }
});
