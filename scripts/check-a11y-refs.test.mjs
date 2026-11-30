#!/usr/bin/env node
/** PLAN-0733 / BL-519: accessible-name literal gate fixtures. */
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { test } from "node:test";

const SCRIPT = path.join(import.meta.dirname, "check-a11y-refs.mjs");

function fixture(i18n, spec) {
  const ui = fs.mkdtempSync(path.join(os.tmpdir(), "a11y-refs-"));
  fs.mkdirSync(path.join(ui, "src/i18n"), { recursive: true });
  fs.mkdirSync(path.join(ui, "e2e"), { recursive: true });
  fs.writeFileSync(path.join(ui, "src/i18n/index.ts"), i18n);
  fs.writeFileSync(path.join(ui, "e2e/probe.spec.ts"), spec);
  return { ui, cleanup: () => fs.rmSync(ui, { recursive: true, force: true }) };
}

/** task-1035：拆分形态夹具 —— index.ts 只有 import，字面量在 messages/<域>.ts。 */
function splitFixture(domains, spec) {
  const ui = fs.mkdtempSync(path.join(os.tmpdir(), "a11y-refs-split-"));
  fs.mkdirSync(path.join(ui, "src/i18n/messages"), { recursive: true });
  fs.mkdirSync(path.join(ui, "e2e"), { recursive: true });
  const imports = domains.map((d) => 'import { messages as ' + d.name + ' } from "./messages/' + d.name + '";').join("\n");
  fs.writeFileSync(path.join(ui, "src/i18n/index.ts"), imports + "\nexport const messages = {};\n");
  for (const domain of domains) {
    fs.writeFileSync(path.join(ui, "src/i18n/messages", domain.name + ".ts"), domain.text);
  }
  fs.writeFileSync(path.join(ui, "e2e/probe.spec.ts"), spec);
  return { ui, cleanup: () => fs.rmSync(ui, { recursive: true, force: true }) };
}

/** task-1137：分片形态夹具 —— 同根多片，每片导出 `i18nRoot` + `shardMessages`。 */
function shardFixture(shards, spec) {
  const ui = fs.mkdtempSync(path.join(os.tmpdir(), "a11y-refs-shard-"));
  fs.mkdirSync(path.join(ui, "src/i18n/messages"), { recursive: true });
  fs.mkdirSync(path.join(ui, "e2e"), { recursive: true });
  const imports = shards
    .map((s) => 'import { shardMessages as ' + s.name.replace(/-(\w)/g, (_, c) => c.toUpperCase()) + ' } from "./messages/' + s.name + '";')
    .join("\n");
  fs.writeFileSync(path.join(ui, "src/i18n/index.ts"), imports + "\nexport const messages = {};\n");
  for (const shard of shards) {
    fs.writeFileSync(
      path.join(ui, "src/i18n/messages", shard.name + ".ts"),
      'export const i18nRoot = "' + shard.root + '";\n'
        + "export const shardMessages = {\n"
        + '  "zh-CN": ' + shard.zh + ",\n"
        + '  "en-US": ' + shard.en + ",\n"
        + "};\n",
    );
  }
  fs.writeFileSync(path.join(ui, "e2e/probe.spec.ts"), spec);
  return { ui, cleanup: () => fs.rmSync(ui, { recursive: true, force: true }) };
}

function run(ui, args = []) {
  return spawnSync(process.execPath, [SCRIPT, "--ui", ui, ...args], { encoding: "utf8" });
}

const MESSAGES = `const messages = {
  "zh-CN": { common: { close: "关闭", save: "保存" }, workspace: { open: "打开" } },
  "en-US": { common: { close: "Close", save: "保存" }, workspace: { open: "Open" } },
};
`;

test("English literal with a Chinese value + --enforce ⇒ exit 1（E_A11Y_LABEL_LITERAL）", () => {
  const fx = fixture(MESSAGES, 'const x = page.getByRole("button", { name: "Close" });');
  try {
    const result = run(fx.ui, ["--enforce"]);
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /E_A11Y_LABEL_LITERAL:/);
    assert.match(result.stderr, /"Close" ~~ /);
  } finally {
    fx.cleanup();
  }
});

test("默认 report-only：同夹具 findings>0 仍 exit 0（收紧前不阻断窗口）", () => {
  const fx = fixture(MESSAGES, 'const x = page.getByRole("button", { name: "Close" });');
  try {
    const result = run(fx.ui);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stderr, /findings=1/, "report-only 仍须把 findings 打印出来");
  } finally {
    fx.cleanup();
  }
});

test("getByTestId and a11y-literal-allow are exempt", () => {
  const spec = [
    'const a = page.getByTestId("Close");',
    '// a11y-literal-allow',
    'const b = page.getByLabel("Close");',
  ].join("\n");
  const fx = fixture(MESSAGES, spec);
  try {
    const result = run(fx.ui);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stderr, /findings=0/);
  } finally {
    fx.cleanup();
  }
});

test("identical zh/en value is stable (dual-language pass)", () => {
  const fx = fixture(MESSAGES, 'const x = page.getByLabel("保存");');
  try {
    // "保存" is both the zh value and the en value ⇒ no drift.
    const result = run(fx.ui);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stderr, /findings=0/);
  } finally {
    fx.cleanup();
  }
});

// ---- task-1035：按域拆分后的读取源 + 空抽取自检 ----

const SPLIT_DOMAINS = [
  {
    name: "common",
    text: 'export const messages = {\n  "zh-CN": { common: { close: "关闭" } },\n  "en-US": { common: { close: "Close" } },\n};\n',
  },
];

test("拆分形态：字面量在 messages/<域>.ts 时仍能判出 English 漂移（--enforce ⇒ exit 1）", () => {
  const fx = splitFixture(SPLIT_DOMAINS, 'const x = page.getByRole("button", { name: "Close" });');
  try {
    const result = run(fx.ui, ["--enforce"]);
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /E_A11Y_LABEL_LITERAL:/);
    assert.match(result.stderr, /locale sources=1 keys=2 unique=1/, "读数必须证明扫到了域文件");
  } finally {
    fx.cleanup();
  }
});

test("域文件全空 ⇒ E_EMPTY_EXTRACTION exit 1（report-only 也不放行）", () => {
  const empty = [{ name: "common", text: 'export const messages = { "zh-CN": {}, "en-US": {} };\n' }];
  const fx = splitFixture(empty, 'const x = page.getByRole("button", { name: "Close" });');
  try {
    const result = run(fx.ui);
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /E_EMPTY_EXTRACTION/);
    assert.match(result.stderr, /空域 1 个/);
  } finally {
    fx.cleanup();
  }
});

test("--min-keys 下限：抽到的键少于地板 ⇒ E_EMPTY_EXTRACTION exit 1", () => {
  const fx = splitFixture(SPLIT_DOMAINS, "// no findings expected");
  try {
    const result = run(fx.ui, ["--min-keys", "10"]);
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /E_EMPTY_EXTRACTION/);
    assert.match(result.stderr, /min-keys=10/);
  } finally {
    fx.cleanup();
  }
});

test("索引引用的域文件缺失 ⇒ E_TREE exit 2（不静默当空）", () => {
  const ui = fs.mkdtempSync(path.join(os.tmpdir(), "a11y-refs-missing-"));
  fs.mkdirSync(path.join(ui, "src/i18n"), { recursive: true });
  fs.mkdirSync(path.join(ui, "e2e"), { recursive: true });
  fs.writeFileSync(
    path.join(ui, "src/i18n/index.ts"),
    'import { messages as c } from "./messages/common";\nexport const messages = {};\n',
  );
  try {
    const result = spawnSync(process.execPath, [SCRIPT, "--ui", ui], { encoding: "utf8" });
    assert.equal(result.status, 2, result.stderr);
    assert.match(result.stderr, /E_TREE/);
  } finally {
    fs.rmSync(ui, { recursive: true, force: true });
  }
});

test("单文件形态（拆分类之前）仍照常工作 —— 向后兼容", () => {
  const fx = fixture(MESSAGES, 'const x = page.getByLabel("Close");');
  try {
    const result = run(fx.ui, ["--enforce"]);
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /locale sources=1 keys=6 unique=3/, "单文件：index.ts 自己就是源");
  } finally {
    fx.cleanup();
  }
});

// ---- task-1137：分片读法（i18nRoot + shardMessages）与反证 ----

const SHARD_FIXTURE = [
  {
    name: "settings-overview",
    root: "settings",
    zh: '{ overview: { title: "概览", kicker: "起点" } }',
    en: '{ overview: { title: "Overview", kicker: "Start" } }',
  },
  {
    name: "settings-provider",
    root: "settings",
    zh: '{ provider: { title: "提供商" } }',
    en: '{ provider: { title: "Provider" } }',
  },
];

test("分片形态：同根多片深合并，读数与 flatten 口径一致（keys=6 unique=3）", () => {
  const fx = shardFixture(SHARD_FIXTURE, "// no findings expected");
  try {
    const result = run(fx.ui, ["--min-keys", "3"]);
    assert.equal(result.status, 0, result.stderr);
    assert.match(result.stderr, /locale sources=2 keys=6 unique=3/, "两片三键 × 两语 = 6 条叶子记录");
  } finally {
    fx.cleanup();
  }
});

test("分片形态：分片内 English 字面量仍能判出漂移（--enforce ⇒ exit 1）", () => {
  const fx = shardFixture(SHARD_FIXTURE, 'const x = page.getByRole("button", { name: "Provider" });');
  try {
    const result = run(fx.ui, ["--enforce"]);
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /E_A11Y_LABEL_LITERAL:/);
    assert.match(result.stderr, /"Provider" ~~ settings\.provider\.title/);
  } finally {
    fx.cleanup();
  }
});

test("分片导出契约不符（多导出）⇒ E_TREE exit 2，不猜哪个是文案", () => {
  const fx = shardFixture(
    [{ ...SHARD_FIXTURE[0], name: "settings-broken", extra: "export const stray = 1;\n" }],
    "// no findings expected",
  );
  try {
    fs.appendFileSync(path.join(fx.ui, "src/i18n/messages/settings-broken.ts"), "export const stray = 1;\n");
    const result = run(fx.ui);
    assert.equal(result.status, 2, result.stderr);
    assert.match(result.stderr, /E_TREE: 域文件导出契约不符/);
  } finally {
    fx.cleanup();
  }
});

test("反证甲：删掉分片 1 个键 ⇒ 抽取数少 1；--min-keys 原值必红（不静默通过）", () => {
  const fx = shardFixture(SHARD_FIXTURE, "// no findings expected");
  try {
    fs.writeFileSync(
      path.join(fx.ui, "src/i18n/messages/settings-overview.ts"),
      'export const i18nRoot = "settings";\n'
        + "export const shardMessages = {\n"
        + '  "zh-CN": { overview: { title: "概览" } },\n'
        + '  "en-US": { overview: { title: "Overview" } },\n'
        + "};\n",
    );
    const loose = run(fx.ui, ["--min-keys", "2"]);
    assert.equal(loose.status, 0, loose.stderr);
    assert.match(loose.stderr, /keys=4 unique=2/, "删一键必须体现在读数上（6 → 4）");
    const floored = run(fx.ui, ["--min-keys", "6"]);
    assert.equal(floored.status, 1, floored.stderr);
    assert.match(floored.stderr, /E_EMPTY_EXTRACTION/);
  } finally {
    fx.cleanup();
  }
});

test("反证乙：任一域文件抽空 ⇒ E_EMPTY_EXTRACTION exit 1（其他域有键也不放行）", () => {
  const domains = [
    { name: "common", text: 'export const messages = { "zh-CN": {}, "en-US": {} };\n' },
    {
      name: "nav",
      text: 'export const messages = {\n  "zh-CN": { nav: { home: "首页" } },\n  "en-US": { nav: { home: "Home" } },\n};\n',
    },
  ];
  const fx = splitFixture(domains, "// no findings expected");
  try {
    const result = run(fx.ui);
    assert.equal(result.status, 1, result.stderr);
    assert.match(result.stderr, /E_EMPTY_EXTRACTION/);
    assert.match(result.stderr, /空域 1 个：src\/i18n\/messages\/common\.ts/);
  } finally {
    fx.cleanup();
  }
});
