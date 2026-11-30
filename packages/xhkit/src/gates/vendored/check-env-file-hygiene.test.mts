// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-env-file-hygiene.test.mjs
// sha256: 9ed5c2ce1b0d3b515c3296121df8168047ea5dfec82bcaf1001635c278cb05ff  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-env-file-hygiene.test.mjs —— task-157 门的自测
 *
 * ## 本文件在测什么（不是「跑一遍不报错」就算过）
 * 1 **报告永不回显值**（本卡最重要的一条）：夹具放哨兵值 `SENTINEL-DO-NOT-PRINT-…`，断言门的
 *   默认 stdout / `--json` / `--inventory` 三种输出里既不含全值，也不含它的前 4、后 2、前 8、后 6 片段
 *   （脱敏式回显 `SENTINE***xz` 同样是泄露，`one/AGENTS.md` §凭据卫生）。
 * 2 **反向探针确实红**：每个判据都有「命中 ⇒ exit 1」的正例 + 「同键换占位形态 ⇒ exit 0 + NOTE」的对照；
 *   另有「干净夹具 ⇒ 0，往同一夹具加一条违例就翻 1」的合取断言，防空转（§3.2 形态「注释里写着的判据」）。
 * 3 **未知不等于安全**：git 不可用 / tracked 清单为空 / DOMAINS 解析不出 ⇒ exit 2，不是 0。
 * 4 **判据②白名单只许收缩**：元测试钉住条目数不增长（`BIZ_KEY_WHITELIST_CAP`）。
 * 5 **FQN 而非裸子串**：`…_PASSWORD_ALLOW_BLANK`、`TOKENIZER_*` 不得被判 secret 类。
 * 6 **扫描面非空可证**：`keys=`/`skipped=` 计数外露（静默跳过会把「没扫到」伪装成「干净」）。
 * 7 域集合走夹具内的 `ConfigService.java` 真解析路径（不注入、不硬编码），解析不出即 exit 2。
 *
 * 全用例走临时目录 + `--file-list` 测试缝：**不读真实 `.env*` 内容、不写真实仓库、不打印任何值**。
 * 自动进 `check-script-tests` 门（该门 `readdirSync` 发现 `*.test.mjs`，无需改门）。
 *
 * @module check-env-file-hygiene.test
 */
import assert from "node:assert/strict";
import { test } from "node:test";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

import {
  BIZ_KEY_WHITELIST_CAP,
  BIZ_KEY_WHITELIST_GROUPS,
  domainKeyPrefixes,
  evaluateEnvFile,
  formatFinding,
  parseDomains,
  parseEnvText,
  placeholderShape,
  secretClassOf,
  shapeOf,
  shannon,
} from "./check-env-file-hygiene.mts";

const SCRIPT = join(dirname(fileURLToPath(import.meta.url)), "check-env-file-hygiene.mts");
const CONFIG_SERVICE_REL =
  "packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/config/ConfigService.java";

/** 夹具里的域清单 = 真实 `ConfigService.DOMAINS` 的 14 域形态（门自己解析，不接受注入）。 */
const FIXTURE_DOMAINS = [
  "llm-provider", "context-policy", "embedding", "rag", "agent-runtime", "agent-profile",
  "user-preference", "logging", "approval-policy", "agent-templates", "context-templates",
  "api-request-templates", "pricing", "job-policy",
];

const FIXTURE_CONFIG_SERVICE =
  "public class ConfigService {\n    public static final Set<String> DOMAINS = Set.of(\n" +
  FIXTURE_DOMAINS.map((d) => `        "${d}"`).join(", ") +
  ");\n}\n";

/** 哨兵值：本文件唯一「像密钥」的字符串，任何输出都不得出现它的任何片段。 */
const SENTINEL = "SENTINEL-DO-NOT-PRINT-7h4m2pxz";
const LEAK_FRAGMENTS = [
  SENTINEL,
  SENTINEL.slice(0, 4),
  SENTINEL.slice(-2),
  SENTINEL.slice(0, 8),
  SENTINEL.slice(-6),
];

/**
 * 造夹具仓库（临时目录）+ tracked 清单，走 CLI 跑门，从而连 stdout 与退出码一起验。
 * @param {Record<string,string>} files 相对路径 → 内容
 * @param {{tracked?:string[], args?:string[], noConfigService?:boolean, gitBin?:string}} [opts]
 */
function runGate(files, opts = {}) {
  const dir = mkdtempSync(join(tmpdir(), "env-hygiene-fx-"));
  try {
    if (!opts.noConfigService) {
      const abs = join(dir, CONFIG_SERVICE_REL);
      mkdirSync(dirname(abs), { recursive: true });
      writeFileSync(abs, FIXTURE_CONFIG_SERVICE);
    }
    for (const [rel, text] of Object.entries(files)) {
      mkdirSync(dirname(join(dir, rel)), { recursive: true });
      writeFileSync(join(dir, rel), text);
    }
    const tracked = opts.tracked ?? Object.keys(files);
    if (!opts.gitBin) {
      const list = join(dir, "__tracked.txt");
      writeFileSync(list, tracked.join("\n") + "\n");
      const res = spawnSync(process.execPath, [SCRIPT, "--repo", dir, "--file-list", list, ...(opts.args ?? [])], {
        encoding: "utf8",
      });
      return { exit: res.status, stdout: res.stdout ?? "", stderr: res.stderr ?? "", dir };
    }
    const res = spawnSync(process.execPath, [SCRIPT, "--repo", dir, "--git-bin", opts.gitBin, ...(opts.args ?? [])], {
      encoding: "utf8",
    });
    return { exit: res.status, stdout: res.stdout ?? "", stderr: res.stderr ?? "", dir };
  } finally {
    rmSync(dir, { recursive: true, force: true });
  }
}

/** 一条「真凭据形态」的键（只落在临时目录，绝不进真实仓库、绝不打印）。 */
function sentinelEnv(extra = "") {
  return `# fixture comment\nFX_CP_SECRET=${SENTINEL}\n${extra}`;
}

/* ── 1 报告永不回显值（三种输出形态各钉一次）────────────────────────── */

test("哨兵值不出现在门的 stdout（默认输出）——且命中的确有牙（exit 1）", () => {
  const r = runGate({ ".env": sentinelEnv() });
  assert.equal(r.exit, 1, `夹具应判违规，实际 exit=${r.exit}\n${r.stdout}${r.stderr}`);
  assert.match(r.stdout, /VIOLATION \.env:2 FX_CP_SECRET kind=opaque-value-on-secret-key:secret/);
  for (const frag of LEAK_FRAGMENTS) {
    assert.ok(!r.stdout.includes(frag), `stdout 泄露哨兵片段：${JSON.stringify(frag)}`);
  }
  assert.ok(!r.stdout.includes(SENTINEL.slice(0, 5) + "***"), "stdout 出现「前缀***后缀」式脱敏回显，同样算泄露");
});

test("哨兵值不出现在 --json 输出，且违规记录字段越界即红（越界=可能带值）", () => {
  const r = runGate({ ".env": sentinelEnv() }, { args: ["--json"] });
  assert.equal(r.exit, 1);
  const payload = JSON.parse(r.stdout);
  assert.equal(payload.exit, 1);
  assert.ok(payload.violations.length >= 1, "--json 应带违规条目");
  for (const frag of LEAK_FRAGMENTS) {
    assert.ok(!r.stdout.includes(frag), `--json 泄露哨兵片段：${JSON.stringify(frag)}`);
  }
  for (const v of payload.violations) {
    assert.deepEqual(
      Object.keys(v).sort(),
      ["ent", "file", "flags", "key", "kind", "len", "line"],
      `违规记录字段越界：${JSON.stringify(Object.keys(v))}`,
    );
  }
});

test("哨兵值不出现在 --inventory 输出（键位普查同样只给派生标量）", () => {
  const r = runGate({ ".env": sentinelEnv(), ".env.dev": `FX_TOKEN=${SENTINEL}\n` }, { args: ["--inventory"] });
  for (const frag of LEAK_FRAGMENTS) {
    assert.ok(!r.stdout.includes(frag), `--inventory 泄露哨兵片段：${JSON.stringify(frag)}`);
  }
  assert.match(r.stdout, /\.env\.dev:1 FX_TOKEN secret=token shape=len=30/);
});

test("shapeOf/formatFinding 在源头就不返回值本身", () => {
  const sh = shapeOf(SENTINEL);
  assert.equal(sh.len, SENTINEL.length);
  assert.ok(sh.ent >= 3.0, "哨兵值应呈高熵形态，否则 opaque-blob 判据测不到东西");
  assert.deepEqual(sh.flags, ["opaque-blob"]);
  assert.ok(!JSON.stringify(sh).includes(SENTINEL.slice(0, 8)), "shapeOf 返回里不得含值");
  const line = formatFinding({ file: ".env", line: 3, key: "FX_A", kind: "k", len: sh.len, ent: sh.ent, flags: sh.flags });
  assert.equal(line, `.env:3 FX_A kind=k shape=len=30,ent=${sh.ent},opaque-blob`);
  assert.ok(!line.includes(SENTINEL));
});

/* ── 2 判据①：secret 形态 ───────────────────────────────────────────── */

test("判据①：厂商前缀 / JWT / PEM 结构命中 ⇒ exit 1", () => {
  const r = runGate({
    ".env": [
      "OPENAI_STYLE=sk-proj-abcdefghijklmnop1234",
      "FX_JWT=eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJzdWIiOiIxMjMifQ.abcdefghijk_lmnop",
      "FX_TLS_KEY=-----BEGIN RSA PRIVATE KEY-----",
    ].join("\n") + "\n",
  });
  assert.equal(r.exit, 1, r.stdout);
  assert.match(r.stdout, /kind=credential-structure:openai-style-key/);
  assert.match(r.stdout, /kind=credential-structure:jwt/);
  assert.match(r.stdout, /kind=credential-structure:pem-private-key/);
  assert.match(r.stdout, /RED：3 条违规/);
});

test("判据①：URL 内嵌 credential 命中；同键换占位口令 ⇒ exit 0 + NOTE（不是逢 DSN 就红）", () => {
  const red = runGate({ ".env": "FX_PG_DSN=postgresql://xihe:Kx9mQ2vLp7dR4nWb@localhost:5432/xihe\n" });
  assert.equal(red.exit, 1, red.stdout);
  assert.match(red.stdout, /FX_PG_DSN kind=url-embedded-credential/);
  assert.match(red.stdout, /url-cred:high-entropy/);
  assert.ok(!red.stdout.includes("Kx9mQ2vLp7dR4nWb"), "DSN 内嵌口令不得回显");
  assert.ok(!red.stdout.includes("xihe:Kx9"), "DSN userinfo 片段不得回显");

  const green = runGate({ ".env": "FX_PG_DSN=postgresql://xihe:change-me@localhost:5432/xihe\n" });
  assert.equal(green.exit, 0, green.stdout);
  assert.match(green.stdout, /NOTE \.env:1 FX_PG_DSN kind=url-credential-placeholder:placeholder-word/);
});

test("判据①：secret 键名 + 占位形态 ⇒ NOTE；secret 键名 + 高熵字面量 ⇒ 违规", () => {
  const ph = runGate({
    ".env": ["FX_JWT_SECRET=dev-placeholder-secret-please-replace", "FX_API_TOKEN=****"].join("\n") + "\n",
  });
  assert.equal(ph.exit, 0, ph.stdout);
  assert.match(ph.stdout, /NOTE \.env:1 FX_JWT_SECRET kind=secret-key-placeholder-shape:secret/);
  assert.match(ph.stdout, /NOTE \.env:2 FX_API_TOKEN kind=secret-key-placeholder-shape:token/);

  const lit = runGate({ ".env": "FX_JWT_SECRET=7h4m2pxz9kQ2vLp7dR4nWbXf3gKq8sL\n" });
  assert.equal(lit.exit, 1, lit.stdout);
  assert.match(lit.stdout, /FX_JWT_SECRET kind=opaque-value-on-secret-key:secret/);
  assert.ok(!lit.stdout.includes("7h4m2pxz9kQ2vLp7dR4nWbXf3gKq8sL"), "字面量不得回显");
});

test("判据①：secret 类按 FQN 尾段判定 —— `…_ALLOW_BLANK` / `TOKENIZER` 不误伤", () => {
  assert.equal(secretClassOf("XIHE_CP_DATASOURCE_PASSWORD_ALLOW_BLANK"), null);
  assert.equal(secretClassOf("TOKENIZER_MODEL"), null);
  assert.equal(secretClassOf("FX_HOST"), null);
  assert.equal(secretClassOf("XIHE_CP_JWT_SECRET"), "secret");
  assert.equal(secretClassOf("XIHE_CP_API_TOKEN"), "token");
  assert.equal(secretClassOf("XIHE_PG_DSN"), "dsn");
  assert.equal(secretClassOf("SIGNING_KEY"), "signing_key");

  const r = runGate({
    ".env": [
      "XIHE_CP_DATASOURCE_PASSWORD_ALLOW_BLANK=true",
      "TOKENIZER_MODEL=qwen3-vl-embedding",
      "FX_HOST=localhost",
    ].join("\n") + "\n",
  });
  assert.equal(r.exit, 0, r.stdout);
  assert.match(r.stdout, /PASS：0 违规/);
});

/* ── 3 判据②：业务域键 ─────────────────────────────────────────────── */

test("判据②：`XIHE_<DOMAIN>_*` 违规；DEV-003 已登记两组只出 NOTE", () => {
  const r = runGate({
    ".env": [
      "XIHE_LLM_PROVIDER_MODEL=qwen-max",
      "XIHE_RAG_TOP_K=5",
      "XIHE_JOB_POLICY_MAX_TIMEOUT_SECS=600",
      "XIHE_EMBEDDING_MODEL=text-embedding-v3",
      "XIHE_JOB_TIMEOUT_MAX_SECS=600",
    ].join("\n") + "\n",
  });
  assert.equal(r.exit, 1, r.stdout);
  assert.match(r.stdout, /XIHE_LLM_PROVIDER_MODEL kind=business-domain-key-in-env/);
  assert.match(r.stdout, /XIHE_RAG_TOP_K kind=business-domain-key-in-env/);
  assert.match(r.stdout, /XIHE_JOB_POLICY_MAX_TIMEOUT_SECS kind=business-domain-key-in-env/);
  assert.match(r.stdout, /NOTE .*XIHE_EMBEDDING_MODEL kind=registered-env-overlap/);
  assert.match(r.stdout, /NOTE .*XIHE_JOB_TIMEOUT_MAX_SECS kind=registered-env-overlap/);
  assert.match(r.stdout, /RED：3 条违规/);
});

test("判据②：域前缀派生自 DOMAINS，且 DOMAINS 解析失败即抛（不猜域表）", () => {
  assert.deepEqual(domainKeyPrefixes(["llm-provider", "job-policy"]), ["XIHE_LLM_PROVIDER_", "XIHE_JOB_POLICY_"]);
  assert.deepEqual(parseDomains('Set<String> DOMAINS = Set.of(\n  "b-domain", "a-domain", "a-domain");'), ["a-domain", "b-domain"]);
  assert.throws(() => parseDomains("no domains here"), /DOMAINS 未解析出/);
  assert.throws(() => parseDomains("DOMAINS = Set.of();"), /DOMAINS 解析结果为空/);
});

test("判据②：裸域名 FQN（`XIHE_LLM_PROVIDER`）出 NOTE 不定违规（引导变量不误伤，但静默放行就是假绿）", () => {
  const r = runGate({ ".env.test": "XIHE_LLM_PROVIDER=mock\nXIHE_RAG_TOP_K=5\n" });
  assert.equal(r.exit, 1, r.stdout); // XIHE_RAG_TOP_K 才是违规
  assert.match(r.stdout, /NOTE .*XIHE_LLM_PROVIDER kind=business-domain-name-exact/);
  assert.match(r.stdout, /VIOLATION .*XIHE_RAG_TOP_K kind=business-domain-key-in-env/);
  assert.ok(!/VIOLATION .*XIHE_LLM_PROVIDER/.test(r.stdout), "已登记的引导变量不得被判违规（否则门在说谎）");
});

test("判据②元测试：白名单只许收缩 —— 条目数不增长且内容固定为 DEV-003 两组", () => {
  assert.ok(
    BIZ_KEY_WHITELIST_GROUPS.length <= BIZ_KEY_WHITELIST_CAP,
    `白名单组数 ${BIZ_KEY_WHITELIST_GROUPS.length} > 上限 ${BIZ_KEY_WHITELIST_CAP} ⇒ 有人在加豁免，本测试必须先红`,
  );
  assert.deepEqual([...BIZ_KEY_WHITELIST_GROUPS].sort(), ["XIHE_EMBEDDING_", "XIHE_JOB_TIMEOUT_"]);
  assert.equal(BIZ_KEY_WHITELIST_CAP, 2);
  assert.ok(
    BIZ_KEY_WHITELIST_GROUPS.every((g) => /^XIHE_[A-Z_]+_$/.test(g)),
    "白名单必须是前缀组（`XIHE_<GROUP>_`），不接受整键豁免",
  );
});

/* ── 4 判据③：禁止 .env.prod.local ─────────────────────────────────── */

test("判据③：tracked `.env.prod.local` ⇒ 违规（空文件也违规：判据看名字不看内容）", () => {
  const r = runGate({ ".env": "FX_ENV=dev\n", ".env.prod.local": "" }, { tracked: [".env", ".env.prod.local"] });
  assert.equal(r.exit, 1, r.stdout);
  assert.match(r.stdout, /\.env\.prod\.local:0 - kind=forbidden-file:tracked/);
});

test("判据③：`.env.prod.local` 只在磁盘上（未 tracked）也点名，形态标记不同", () => {
  const r = runGate({ ".env": "FX_ENV=dev\n", ".env.prod.local": "FX_ANY=1\n" }, { tracked: [".env"] });
  assert.equal(r.exit, 1, r.stdout);
  assert.match(r.stdout, /\.env\.prod\.local:0 - kind=forbidden-file:on-disk/);
  assert.ok(!r.stdout.includes("FX_ANY=1"), "磁盘夹具的值也不得回显");
});

/* ── 5 未知不等于安全：exit 2 三态 ─────────────────────────────────── */

test("git 不可用 ⇒ exit 2（既不是 0 也不是 1）", () => {
  const r = runGate({ ".env": "FX_A=1\n" }, { gitBin: "git-not-installed-xyz" });
  assert.equal(r.exit, 2, `期望 exit 2，实际 ${r.exit}\n${r.stdout}${r.stderr}`);
  assert.match(r.stdout, /INCONCLUSIVE/);
  assert.match(r.stdout, /ERROR git 不可用/);
});

test("tracked 清单里没有 `.env*` ⇒ exit 2「扫描面未知」，不放行", () => {
  const r = runGate({ "README.md": "no env here\n" }, { tracked: ["README.md"] });
  assert.equal(r.exit, 2, r.stdout);
  assert.match(r.stdout, /扫描面未知/);
});

test("ConfigService 缺失/DOMAINS 解析不出 ⇒ exit 2（走真实读取路径，不注入域表）", () => {
  const r = runGate({ ".env": "FX_A=1\n" }, { noConfigService: true });
  assert.equal(r.exit, 2, r.stdout);
  assert.match(r.stdout, /ERROR .*ConfigService\.java/);
});

test("--inventory 扫描面为空也走 exit 2（普查不是「只读」就免检）", () => {
  const r = runGate({ "README.md": "x\n" }, { tracked: ["README.md"], args: ["--inventory"] });
  assert.equal(r.exit, 2, r.stdout + r.stderr);
});

/* ── 6 反向探针：合取、计数、纯函数 ─────────────────────────────────── */

test("反向探针：同一夹具加一条违例即从 0 翻到 1（门不是恒绿）", () => {
  const clean = { ".env": "FX_ENV=dev\nLOG_LEVEL=info\n", ".env.dev": "FX_BASE_URL=http://localhost:8080\n" };
  const a = runGate(clean);
  assert.equal(a.exit, 0, a.stdout);
  assert.match(a.stdout, /PASS：0 违规/);
  assert.match(a.stdout, /SCAN \.env keys=2/);

  const dirty = runGate({ ...clean, ".env": `${clean[".env"]}FX_PG_DSN=postgresql://u:R4nD0mPassw0rdXy@db:5432/d\n` });
  assert.equal(dirty.exit, 1, dirty.stdout);
  assert.match(dirty.stdout, /FX_PG_DSN kind=url-embedded-credential/);
  assert.ok(a.stdout !== dirty.stdout, "两次读数必须不同，否则夹具没进扫描面");
});

test("不认识的行计数外露（静默跳过会把「没扫到」伪装成「干净」）", () => {
  const r = runGate({ ".env": "OK_KEY=1\nthis-is-not-an-assignment\n=missing-name\n" });
  assert.match(r.stdout, /SCAN \.env keys=1 skipped=2/);
});

test("跨文件同值 ⇒ 只打 dup-in 计数（出厂/模板线索），仍不回显值", () => {
  const r = runGate({ ".env": sentinelEnv(), ".env.dev": sentinelEnv() });
  assert.equal(r.exit, 1);
  assert.match(r.stdout, /dup-in=2/);
  for (const frag of LEAK_FRAGMENTS) assert.ok(!r.stdout.includes(frag), `dup 输出泄露哨兵片段：${JSON.stringify(frag)}`);
});

test("纯函数层：evaluateEnvFile 的外发记录不带值字段", () => {
  const { violations, notes } = evaluateEnvFile(".env", sentinelEnv(), { domains: FIXTURE_DOMAINS });
  assert.equal(violations.length, 1);
  for (const rec of [...violations, ...notes]) {
    assert.ok(!("value" in rec) && !("_value" in rec), `记录越界：${JSON.stringify(Object.keys(rec))}`);
  }
});

test("纯函数层：placeholderShape / shannon / parseEnvText 的行为钉住", () => {
  assert.equal(placeholderShape(""), "empty");
  assert.equal(placeholderShape("${XIHE_FROM_ENV}"), "interp");
  assert.equal(placeholderShape("xxxxxxxx"), "mask-repeat");
  assert.equal(placeholderShape("false"), "bool");
  assert.equal(placeholderShape("600"), "numeric");
  assert.equal(placeholderShape("dev-placeholder-please-replace"), "placeholder-word");
  assert.equal(placeholderShape(SENTINEL), null, "哨兵值不该被读成占位");
  assert.equal(shannon(""), 0);
  assert.equal(shannon("aaaa"), 0);
  assert.ok(shannon("aZ3!x9Qk") > 2.5);
  assert.deepEqual(parseEnvText("# c\n\nK=v\nBAD LINE\n"), { entries: [{ line: 3, key: "K", value: "v" }], skipped: 1 });
});

test("引号剥离与加载器同形（`KEY=\"v\"` 的值不参与引号判定）", () => {
  const r = runGate({ '.env': `FX_CP_SECRET="${SENTINEL}"\n` });
  assert.equal(r.exit, 1, r.stdout);
  assert.match(r.stdout, /shape=len=30/);
});

/* ── 7 真实树只读跑一次（不断言命中数，只断言「扫到东西」与「不回显」）── */

test("真实树：退出码 ∈ {0,1,2}；非 2 时扫描面非空且输出不含 KEY=VALUE 形态行", () => {
  const res = spawnSync(process.execPath, [SCRIPT], { encoding: "utf8" });
  const out = res.stdout ?? "";
  assert.ok([0, 1, 2].includes(res.status), `真实树退出码越界：${res.status}\n${out}${res.stderr}`);
  if (res.status === 2) {
    assert.match(out, /INCONCLUSIVE/);
    return;
  }
  assert.match(out, /tracked \.env\*=[1-9]/, "真实树必须扫到 ≥1 个 tracked .env*");
  assert.match(out, /键位=[1-9]/, "真实树必须扫到 ≥1 个键位");
  assert.match(out, /域=1[0-9] /, "域数应来自 ConfigService.DOMAINS（14 域附近），不是空表");
  for (const line of out.split(/\r?\n/)) {
    assert.ok(!/^\s*[A-Z][A-Z0-9_]*=/.test(line), `输出疑似直接回显 KEY=VALUE：${line.slice(0, 24)}`);
  }
});
