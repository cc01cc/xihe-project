#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-env-file-hygiene.mjs
// sha256: 7137dea5613680fded54f6b29bf5ae359cdbbd20f48d3ead9bb7ee84d3a42d05  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-env-file-hygiene.mjs —— tracked `.env*` 卫生门（task-157，report-only）
 *
 * ## 它补的是哪个洞（可复现）
 * `A03-xihe/docs/i18n/zh-Hans/DEV-003-config-management.md:110-112` 已成文：`.env` / `.env.$XIHE_ENV` 入库文件
 * **只放非敏感占位值**，本机密钥归 `.env.local`（gitignore），`:114` **禁止 `.env.prod.local`**；
 * `:116` 业务域键禁入 env（决策 #22，注册表重合键只有两组）。但没有任何门执行这三条：
 * `A03-xihe/scripts/check-mise-env.mjs:53` 只收 `*.properties`，`scan-log-secrets.mjs:17` 默认根只有 `logs/`。
 * ⇒ 本门扫 **`git ls-files` 里的 tracked `.env*`**（不是目录遍历：untracked 的本机文件不是仓库事实）。
 *
 * ## 三条判据
 * ① tracked `.env*` 的**值**不得命中凭据形态：强结构（厂商前缀 / JWT / PEM / 十六进制不透明块）、URL 内嵌
 *    credential、或「secret 类键名 + 高熵长值」。secret 类键名按 **FQN 尾段序列**判定（`…_JWT_SECRET`、
 *    `…_API_TOKEN`、`…_DSN`），不用裸子串 ⇒ `…_PASSWORD_ALLOW_BLANK`、`TOKENIZER` 不该命中。
 *    **占位形态**（含 dev/example/replace 这类词、掩码重复、间接引用、空值、布尔、纯数字）不算命中，但必须出 NOTE 供逐条定性。
 * ② 键名不得落在 `ConfigService.DOMAINS` 派生的业务域键集合（`XIHE_<DOMAIN>_*`）；白名单只有 DEV-003 已登记的两组
 *    `XIHE_EMBEDDING_*`、`XIHE_JOB_TIMEOUT_*`，**只许收缩**，条目数由 `.test.mjs` 元测试钉住不增长。
 * ③ 仓库不得出现 `.env.prod.local`（tracked 任意层级；入库根若磁盘上存在也算，它就是被明令禁止的那一层）。
 *
 * ## 输出纪律（这条比门本身更重要）
 * **永不回显值**，连脱敏片段（前 4 后 2）都不打（`one/AGENTS.md` §凭据卫生）。每条发现只有
 * `文件:行号 键名 kind=… shape=…`，shape 里只有**派生标量**（长度、香农熵、形态标签、跨文件同值计数）。
 * `.test.mjs` 用哨兵值夹具正反钉这条：stdout 与 `--json` 都不许出现哨兵值或其前缀/后缀片段。
 *
 * ## 退出码
 * 0 = 无违规 / 1 = 命中违规 / 2 = **证据不可得（git 不可用、扫描面为空、DOMAINS 解析失败）⇒ 未知不等于安全**。
 *
 * ## 接线状态
 * report-only：不进 `xh-commit.mjs`、不进 `lint`/`validate`（注册面归 Lead 另卡）。盲区由脚本自己在输出里打印。
 *
 * ## 用法
 * ```
 * node internal/A03-xihe/scripts/check-env-file-hygiene.mjs                 # 门（人读）
 * node internal/A03-xihe/scripts/check-env-file-hygiene.mjs --json           # 机读
 * node internal/A03-xihe/scripts/check-env-file-hygiene.mjs --inventory      # 键位普查（键名+长度+形态，无值）
 * node internal/A03-xihe/scripts/check-env-file-hygiene.mjs --repo <path>    # 指定被扫仓库（夹具用）
 * node internal/A03-xihe/scripts/check-env-file-hygiene.mjs --file-list <p>  # 测试缝：绕开 git，直接给 tracked 清单
 * node internal/A03-xihe/scripts/check-env-file-hygiene.mjs --git-bin <name> # 测试缝：指定 git 可执行名（模拟 git 不可用）
 * ```
 *
 * @module check-env-file-hygiene
 */
import { existsSync, readFileSync } from "node:fs";
import { dirname, join, relative, resolve } from "node:path";
import { spawnSync } from "node:child_process";
import { fileURLToPath } from "node:url";

const HERE = dirname(fileURLToPath(import.meta.url));
const ONE = resolve(HERE, "..", "..", "..");
const DEFAULT_REPO = join(ONE, "A03-xihe");

/** 业务域唯一权威（AGENTS.md：14 域；schema 文件集合不是权威）。 */
const CONFIG_SERVICE_REL =
  "packages/control-plane/src/main/java/com/cc01cc/p/xihe/cp/config/ConfigService.java";

const EXIT = Object.freeze({ CLEAN: 0, VIOLATION: 1, INCONCLUSIVE: 2 });

/** 展示用仓库标签：优先相对 one 根的 POSIX 路径（Windows 的 `relative` 会产出反斜杠，输出里两种分隔符混排无法比较）。 */
export function repoLabel(repo) {
  const rel = relative(ONE, repo) || repo;
  const norm = rel.split(/[\\/]+/).join("/");
  // 夹具/临时目录在 one 根之外时 `relative` 产出 `../..` —— 那种情况下绝对路径更可读。
  return norm.startsWith("..") ? repo.split(/[\\/]+/).join("/") : norm;
}

/** 判据②白名单：DEV-003 §2 已登记的两组重合键（前缀组）。**只许收缩**。 */
export const BIZ_KEY_WHITELIST_GROUPS = Object.freeze(["XIHE_EMBEDDING_", "XIHE_JOB_TIMEOUT_"]);
/** 元测试用：条目数上限（= 登记时实测 2 组）。加第三组必须先改这里 ⇒ diff 可见。 */
export const BIZ_KEY_WHITELIST_CAP = 2;

/** secret 类键名 = FQN 尾段序列命中下表（比较前统一大写、剥 `XIHE_` 前缀）。 */
const SECRET_SUFFIXES = Object.freeze([
  ["SECRET"],
  ["SECRET", "KEY"],
  ["TOKEN"],
  ["API", "KEY"],
  ["ACCESS", "KEY"],
  ["AUTH", "KEY"],
  ["ENCRYPTION", "KEY"],
  ["MASTER", "KEY"],
  ["SIGNING", "KEY"],
  ["PRIVATE", "KEY"],
  ["PASSWORD"],
  ["PASSPHRASE"],
  ["CREDENTIAL"],
  ["CREDENTIALS"],
  ["DSN"],
]);

/** 强结构凭据形态：不看键名，值命中即违规（credential 可以藏在任何键名下面）。 */
const CREDENTIAL_PATTERNS = Object.freeze([
  ["pem-private-key", /-----BEGIN [A-Z ]*PRIVATE KEY-----/],
  ["jwt", /^eyJ[A-Za-z0-9_-]{6,}\.[A-Za-z0-9_-]{4,}\.[A-Za-z0-9_-]{4,}$/],
  ["openai-style-key", /^sk-(?:ant-|proj-)?[A-Za-z0-9_-]{16,}$/],
  ["github-token", /^gh[pousr]_[A-Za-z0-9]{20,}$/],
  ["slack-token", /^xox[baprs]-[A-Za-z0-9-]{10,}$/],
  ["aws-key-id", /^(?:AKIA|ASIA|AGIA|AROA)[0-9A-Z]{16}$/],
  ["google-api-key", /^AIza[0-9A-Za-z_-]{30,50}$/],
  ["gitlab-pat", /^glpat-[A-Za-z0-9_-]{16,}$/],
  ["npm-token", /^npm_[A-Za-z0-9]{30,}$/],
  ["huggingface-token", /^hf_[A-Za-z0-9]{30,}$/],
  ["sentry-token", /^pt-[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{20,}$/],
  ["gcp-oauth-refresh", /^1\/\/[A-Za-z0-9_-]{20,}$/],
  ["hex-blob", /^[0-9a-f]{32,}$/],
]);

/** 明显「非密钥」占位词（整词匹配）：值里出现即视为占位形态 ⇒ 不判违规，但出 NOTE 让人复核。 */
const PLACEHOLDER_ATOMS = new Set([
  "dev", "devel", "develop", "development", "local", "localhost", "example", "samples", "sample",
  "changeme", "change", "changed", "replace", "replaced", "todo", "tbd", "dummy", "fake", "test",
  "tests", "placeholder", "override", "unset", "notset", "none", "template", "please", "insert",
  "xxxx", "yyyy", "aaaaaaaa", "aaaaaaaaaaaaaaaa",
]);

const OPAQUE_MIN_LEN = 16;
const OPAQUE_MIN_ENTROPY = 3.0;

/* ── 解析 ─────────────────────────────────────────────────────────────── */

/**
 * `.env` 行解析。语法刻意与 A03 侧唯一加载器对齐（`A03-xihe/scripts/lib/env-file.mjs` 的 `parseEnvFile`
 * = `DotenvLoader` 语义）：`KEY=VALUE`、`#` 注释、可选成对引号剥离。与那边不同处只在：这里保留行号与原始值
 * 供形态判定，且把「跳过的行」计数外露（§3.2 假绿形态：静默跳过会让「0 命中」被读成「干净」）。
 * @returns {{entries: Array<{line:number,key:string,value:string}>, skipped: number}}
 */
export function parseEnvText(text) {
  const entries = [];
  let skipped = 0;
  const lines = String(text).split(/\r?\n/);
  for (let i = 0; i < lines.length; i += 1) {
    const line = lines[i].trim();
    if (!line || line.startsWith("#")) continue; // 注释/空行：加载器同样忽略，不计入 skipped
    const eq = line.indexOf("=");
    const key = eq <= 0 ? "" : line.slice(0, eq).trim();
    if (!/^[A-Za-z_][A-Za-z0-9_]*$/.test(key)) {
      skipped += 1;
      continue;
    }
    let value = line.slice(eq + 1).trim();
    if (
      value.length >= 2 &&
      ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith("'") && value.endsWith("'")))
    ) {
      value = value.slice(1, -1);
    }
    entries.push({ line: i + 1, key, value });
  }
  return { entries, skipped };
}

/** 从 `ConfigService.java` 解析 `DOMAINS`。解析不出 ⇒ 抛错（上层翻成 exit 2，不猜域集合）。 */
export function parseDomains(javaText) {
  const m = /DOMAINS\s*=\s*Set\.of\s*\(([^)]*)\)/.exec(String(javaText));
  if (!m) throw new Error("DOMAINS 未解析出（形态与预期不符）");
  const domains = [...m[1].matchAll(/"([^"]+)"/g)].map((x) => x[1]).filter(Boolean);
  if (domains.length === 0) throw new Error("DOMAINS 解析结果为空（扫描面为空不等于安全）");
  return [...new Set(domains)].sort();
}

/* ── 形态判定（纯函数，可单测）────────────────────────────────────────── */

/** 香农熵（bits/char）。派生标量，不回显值。 */
export function shannon(value) {
  if (!value) return 0;
  const counts = new Map();
  for (const ch of value) counts.set(ch, (counts.get(ch) ?? 0) + 1);
  let ent = 0;
  for (const n of counts.values()) {
    const p = n / value.length;
    ent -= p * Math.log2(p);
  }
  return Math.round(ent * 100) / 100;
}

function words(value) {
  return String(value)
    .toLowerCase()
    .split(/[^a-z0-9]+/)
    .filter(Boolean);
}

/** 键名是否属 secret 类：尾段序列命中 `SECRET_SUFFIXES`（FQN 判定，非裸子串）。 */
export function secretClassOf(key) {
  const parts = String(key).toUpperCase().replace(/^XIHE_/, "").split("_").filter(Boolean);
  for (const suffix of SECRET_SUFFIXES) {
    if (parts.length < suffix.length) continue;
    const tail = parts.slice(parts.length - suffix.length);
    if (tail.every((seg, i) => seg === suffix[i])) return tail.join("_").toLowerCase();
  }
  return null;
}

/** 值是否呈「占位/非密钥」形态（返回标签；null = 不像占位）。 */
export function placeholderShape(value) {
  if (value === "") return "empty";
  if (value.includes("${")) return "interp";
  if (/^([*x\-_.#])\1{3,}$/i.test(value)) return "mask-repeat";
  if (/^(true|false)$/i.test(value)) return "bool";
  if (/^-?\d+(\.\d+)?$/.test(value)) return "numeric";
  if (words(value).some((w) => PLACEHOLDER_ATOMS.has(w))) return "placeholder-word";
  return null;
}

function urlParts(value) {
  // authority 段 = `scheme://` 之后、第一个 `/` 或 `?` 之前；`@` 必须留在捕获组里，
  // 否则 userinfo 永远不含 `@` ⇒ 下面的 lastIndexOf 恒为 -1 ⇒ URL 内嵌口令判据整体空转
  // （夹具实测过一次：DSN 被判成 opaque-value 而不是 url-embedded-credential）。
  const m = /^[a-z][a-z0-9+.-]*:\/\/([^/?]*)/i.exec(value);
  if (!m) return null;
  const at = m[1].lastIndexOf("@");
  if (at === -1) return null;
  const userinfo = m[1].slice(0, at);
  const colon = userinfo.indexOf(":");
  return colon === -1 ? { user: userinfo, pass: "" } : { user: userinfo.slice(0, colon), pass: userinfo.slice(colon + 1) };
}

/**
 * 值的形态标签（长度 + 熵 + 结构标记 + 跨文件同值计数占位）。**只返回派生标签，任何分支都不许把值本身放进返回。**
 * @returns {{len:number, ent:number, flags:string[], strong:string|null, urlCred:string|null}}
 */
export function shapeOf(value) {
  const flags = [];
  let strong = null;
  for (const [label, re] of CREDENTIAL_PATTERNS) {
    if (re.test(value)) {
      strong = label;
      flags.push(label);
      break;
    }
  }
  const ph = placeholderShape(value);
  if (ph) flags.push(ph);
  let urlCred = null;
  const up = urlParts(value);
  if (up) {
    const inner = placeholderShape(up.pass);
    if (up.pass === up.user && up.pass !== "") {
      urlCred = "same-as-user";
    } else if (inner) {
      urlCred = inner;
    } else if (up.pass === "") {
      urlCred = "empty-pass";
    } else if (words(up.pass).some((w) => PLACEHOLDER_ATOMS.has(w))) {
      urlCred = "placeholder-word";
    } else {
      urlCred = shannon(up.pass) >= 3.0 && up.pass.length >= 8 ? "high-entropy" : "opaque";
    }
    flags.push(`url-cred:${urlCred}`);
  }
  if (/^[a-z][a-z0-9+.-]*:\/\//i.test(value)) flags.push("url");
  if (value !== "" && /^[a-z0-9]+([._-][a-z0-9]+)*$/.test(value) && !/[A-Z]/.test(value)) flags.push("readable-lower");
  const ent = shannon(value);
  if (value.length >= OPAQUE_MIN_LEN && ent >= OPAQUE_MIN_ENTROPY && !ph && !strong && !up) flags.push("opaque-blob");
  return { len: value.length, ent, flags, strong, urlCred };
}

/** `file:line KEY kind=… shape=…` —— 全门只经此函数出「值相关」行，守住不回显值。 */
export function formatFinding(f) {
  return `${f.file}:${f.line} ${f.key} kind=${f.kind} shape=len=${f.len},ent=${f.ent}${
    f.flags.length ? "," + f.flags.join("+") : ""
  }`;
}

/* ── 三门判据 ─────────────────────────────────────────────────────────── */

/** 域 → env 键前缀（`job-policy` → `XIHE_JOB_POLICY_`）。 */
export function domainKeyPrefixes(domains) {
  return domains.map((d) => "XIHE_" + d.toUpperCase().replace(/-/g, "_") + "_");
}

/**
 * 单文件评估（纯计算，不读盘、不打印）。跨文件同值计数由 `runGate` 事后补 flag（`dupFiles`）。
 * @param {string} relFile 相对仓库根的路径（只用相对路径，禁把机器绝对路径打进输出）
 * @param {string} text
 * @param {{domains:string[]}} policy
 */
export function evaluateEnvFile(relFile, text, policy) {
  const { entries, skipped } = parseEnvText(text);
  const violations = [];
  const notes = [];
  const prefixes = domainKeyPrefixes(policy.domains);

  for (const e of entries) {
    const cls = secretClassOf(e.key);
    const sh = shapeOf(e.value);
    const mk = (kind, extraFlags = []) => ({
      file: relFile,
      line: e.line,
      key: e.key,
      kind,
      len: sh.len,
      ent: sh.ent,
      flags: [...sh.flags, ...extraFlags],
    });

    if (sh.strong) {
      violations.push(mk(`credential-structure:${sh.strong}`));
    } else if (sh.urlCred) {
      if (sh.urlCred === "high-entropy" || sh.urlCred === "opaque") {
        violations.push(mk("url-embedded-credential"));
      } else {
        notes.push(mk(`url-credential-placeholder:${sh.urlCred}`));
      }
    } else if (cls) {
      if (sh.flags.includes("opaque-blob")) {
        violations.push(mk(`opaque-value-on-secret-key:${cls}`));
      } else if (placeholderShape(e.value)) {
        notes.push(mk(`secret-key-placeholder-shape:${cls}`));
      } else {
        notes.push(mk(`literal-on-secret-key:${cls}`));
      }
    }

    const upper = e.key.toUpperCase();
    const biz = prefixes.some((p) => upper.startsWith(p));
    const whitelisted = BIZ_KEY_WHITELIST_GROUPS.some((p) => upper.startsWith(p));
    if (biz && !whitelisted) {
      violations.push(mk("business-domain-key-in-env"));
    } else if (whitelisted) {
      notes.push(mk("registered-env-overlap"));
    } else {
      // 裸域名 FQN（`XIHE_<DOMAIN>` 本体，无后缀）：形态上「落在业务域名上」，但 EnvOverlayRegistry
      // 可能根本没登记它（实测 `XIHE_LLM_PROVIDER` = Agent 侧离线兜底选择器，USER-001/DEV-002 已登记为引导变量）。
      // ⇒ 不定为违规（避免把已登记的引导变量误判成业务键），但必须出 NOTE 交人定性 —— 静默放行就是假绿。
      const bare = domainKeyPrefixes(policy.domains).map((p) => p.slice(0, -1));
      if (bare.includes(upper)) notes.push(mk("business-domain-name-exact"));
    }
  }
  return { violations, notes, entries, keyCount: entries.length, skipped };
}

/* ── 扫描面（git / 夹具缝）────────────────────────────────────────────── */

function isEnvBaseName(name) {
  return /^\.env(\.[^/\\]*)?$/.test(name);
}

/** tracked `.env*` 清单（仓库相对、正斜杠）。git 不可用 ⇒ 抛错（上层 exit 2）。 */
export function listTrackedEnvFiles(repo, gitBin = "git") {
  const res = spawnSync(gitBin, ["-C", repo, "ls-files", "-z"], { encoding: "utf8" });
  if (res.error) throw new Error(`git 不可用：${res.error.message ?? res.error}`);
  if (res.status !== 0) throw new Error(`git ls-files 退出 ${res.status}：${String(res.stderr ?? "").trim().slice(0, 160)}`);
  return String(res.stdout ?? "")
    .split("\0")
    .filter(Boolean)
    .map((p) => p.replace(/\\/g, "/"))
    .filter((p) => isEnvBaseName(p.split("/").pop()))
    .sort();
}

export function readTrackedFileList(path) {
  return String(readFileSync(path, "utf8"))
    .split(/\r?\n/)
    .map((s) => s.trim())
    .filter((s) => s && !s.startsWith("#"))
    .map((p) => p.replace(/\\/g, "/"))
    .sort();
}

/**
 * 同一 key+value 在几个 tracked `.env*` 里出现（出厂/模板占位的线索）。
 * 值只活在这张临时表里：对外只暴露 `(file,line) → 计数`，**任何返回记录都不携带值**。
 * 不返回哈希（避免给离线爆破留素材）。
 */
function dupCountsAcrossFiles(filesEntries) {
  const seen = new Map();
  for (const { file, entries } of filesEntries) {
    for (const e of entries) {
      const id = `${e.key}\u0000${e.value}`;
      const set = seen.get(id) ?? new Set();
      set.add(file);
      seen.set(id, set);
    }
  }
  const byPos = new Map();
  for (const { file, entries } of filesEntries) {
    for (const e of entries) {
      byPos.set(`${file}\u0000${e.line}`, seen.get(`${e.key}\u0000${e.value}`)?.size ?? 1);
    }
  }
  return (file, line) => byPos.get(`${file}\u0000${line}`) ?? 1;
}

function inconclusive(errors, repo) {
  return {
    exit: EXIT.INCONCLUSIVE,
    violations: [],
    notes: [],
    errors,
    blindspots: [],
    stats: { repo, trackedCount: 0 },
  };
}

/**
 * 门主体（纯编排：注入 repo/policy/read 以便自测复用同一路径）。
 * @returns {{exit:number, violations:object[], notes:object[], errors:string[], blindspots:string[], stats:object}}
 */
export function runGate({ repo = DEFAULT_REPO, fileLists = null, domains, readText, gitBin = "git" }) {
  const read = readText ?? ((abs) => readFileSync(abs, "utf8"));
  let tracked;
  try {
    tracked = fileLists ?? listTrackedEnvFiles(repo, gitBin);
  } catch (e) {
    return inconclusive([String(e.message ?? e)], repo);
  }
  const envFiles = tracked.filter(isEnvBaseName);
  if (envFiles.length === 0) {
    // §3.2：「什么也没扫到」不许读成「干净」
    return inconclusive(["tracked .env* 清单为空 ⇒ 扫描面未知（不是安全）"], repo);
  }

  let doms = domains;
  if (!doms) {
    try {
      doms = parseDomains(read(join(repo, CONFIG_SERVICE_REL)));
    } catch (e) {
      return inconclusive([`${CONFIG_SERVICE_REL}: ${String(e.message ?? e)}`], repo);
    }
  }

  const violations = [];
  const notes = [];
  const perFile = [];
  const filesEntries = [];
  let keyCount = 0;
  let skipped = 0;
  for (const rel of envFiles) {
    let text;
    try {
      text = read(join(repo, rel));
    } catch (e) {
      return inconclusive([`读 ${rel} 失败：${String((e && e.code) ?? e)}`], repo);
    }
    const r = evaluateEnvFile(rel, text, { domains: doms });
    violations.push(...r.violations);
    notes.push(...r.notes);
    filesEntries.push({ file: rel, entries: r.entries });
    keyCount += r.keyCount;
    skipped += r.skipped;
    perFile.push({ file: rel, keys: r.keyCount, skipped: r.skipped, violations: r.violations.length, notes: r.notes.length });
  }

  // 跨文件同值 ⇒ 更像「模板/出厂占位」而非本机真凭据（只有计数进输出）
  const dup = dupCountsAcrossFiles(filesEntries);
  for (const f of [...violations, ...notes]) {
    const n = dup(f.file, f.line);
    if (n > 1) f.flags.push(`dup-in=${n}`);
  }

  // 判据③：只看文件名存在性，与内容无关（空文件也违规）
  if (envFiles.includes(".env.prod.local")) {
    violations.push({ file: ".env.prod.local", line: 0, key: "-", kind: "forbidden-file:tracked", len: 0, ent: 0, flags: [] });
  } else if (existsSync(join(repo, ".env.prod.local"))) {
    violations.push({ file: ".env.prod.local", line: 0, key: "-", kind: "forbidden-file:on-disk", len: 0, ent: 0, flags: [] });
  }

  const blindspots = [
    "只扫 tracked `.env*`（`git ls-files`）：git 历史里的旧值、其他 tracked 文件的凭据不在本门面（日志面归 scan-log-secrets.mjs）",
    "`.env.local` 若被 tracked 不单独判违规，其值仍受判据①覆盖",
    "形态判定是启发式：占位形态/低熵字面量只出 NOTE，不定性为安全（定性看证据 README）",
  ];

  return {
    exit: violations.length ? EXIT.VIOLATION : EXIT.CLEAN,
    violations,
    notes,
    errors: [],
    blindspots,
    stats: {
      repo,
      trackedCount: envFiles.length,
      domainCount: doms.length,
      whitelistGroups: BIZ_KEY_WHITELIST_GROUPS.length,
      keyCount,
      skippedLines: skipped,
      files: perFile,
    },
  };
}

/* ── 真实树入口 ───────────────────────────────────────────────────────── */

function collectInventory(repo, tracked) {
  const filesEntries = [];
  const rows = [];
  for (const rel of tracked) {
    const { entries } = parseEnvText(readFileSync(join(repo, rel), "utf8"));
    filesEntries.push({ file: rel, entries });
    for (const e of entries) {
      const sh = shapeOf(e.value);
      rows.push({
        file: rel,
        line: e.line,
        key: e.key,
        secretClass: secretClassOf(e.key),
        len: sh.len,
        ent: sh.ent,
        flags: sh.flags,
        _value: e.value,
      });
    }
  }
  const dup = dupCountsAcrossFiles(filesEntries);
  for (const r of rows) {
    const n = dup(r.file, r.line);
    if (n > 1) r.flags.push(`dup-in=${n}`);
  }
  return rows;
}

function main() {
  const argv = process.argv.slice(2);
  const flagVal = (name) => {
    const i = argv.indexOf(name);
    if (i !== -1 && argv[i + 1] !== undefined) return argv[i + 1];
    const eq = argv.find((a) => a.startsWith(name + "="));
    return eq ? eq.slice(name.length + 1) : undefined; // --flag=v 与 --flag v 都认（task-121）
  };
  const has = (f) => argv.includes(f);

  if (has("--help") || has("-h")) {
    process.stdout.write(
      [
        "check-env-file-hygiene.mjs — tracked .env* 卫生门（task-157, report-only）",
        "",
        "用法: node internal/A03-xihe/scripts/check-env-file-hygiene.mjs [--json] [--inventory]",
        "                [--repo <path>] [--file-list <path>] [--git-bin <name>]",
        "",
        "退出码: 0 无违规 / 1 命中违规 / 2 git 不可用或扫描面不可解析（未知不等于安全）",
        "输出纪律: 永不回显值（含脱敏片段），只打 文件:行号 键名 kind=… shape=…",
      ].join("\n") + "\n",
    );
    return;
  }

  const repo = resolve(flagVal("--repo") ?? DEFAULT_REPO);
  const fileList = flagVal("--file-list");
  const gitBin = flagVal("--git-bin") ?? "git";
  const fileLists = fileList ? readTrackedFileList(resolve(fileList)) : null;

  if (has("--inventory")) {
    let tracked;
    try {
      tracked = fileLists ? fileLists.filter(isEnvBaseName) : listTrackedEnvFiles(repo, gitBin);
    } catch (e) {
      process.stderr.write(`[check-env-file-hygiene] INCONCLUSIVE: ${String(e.message ?? e)}\n`);
      process.exitCode = EXIT.INCONCLUSIVE;
      return;
    }
    if (tracked.length === 0) {
      process.stderr.write("[check-env-file-hygiene] INCONCLUSIVE: tracked .env* 清单为空 ⇒ 扫描面未知\n");
      process.exitCode = EXIT.INCONCLUSIVE;
      return;
    }
    const rows = collectInventory(repo, tracked);
    if (has("--json")) {
      process.stdout.write(JSON.stringify({ repo: repoLabel(repo), files: tracked, rows }, null, 2) + "\n");
    } else {
      process.stdout.write(`[check-env-file-hygiene] 键位普查（无值）：${tracked.length} 文件 / ${rows.length} 键\n`);
      for (const r of rows) {
        process.stdout.write(
          `  ${r.file}:${r.line} ${r.key} secret=${r.secretClass ?? "-"} shape=len=${r.len},ent=${r.ent}${
            r.flags.length ? "," + r.flags.join("+") : ""
          }\n`,
        );
      }
    }
    return;
  }

  const result = runGate({ repo, fileLists, gitBin });
  if (has("--json")) {
    process.stdout.write(JSON.stringify({ exit: result.exit, ...result }, null, 2) + "\n");
  } else {
    const s = result.stats;
    process.stdout.write(
      `[check-env-file-hygiene] repo=${repoLabel(s.repo ?? repo)} tracked .env*=${s.trackedCount ?? 0} 域=${
        s.domainCount ?? "-"
      } 白名单组=${BIZ_KEY_WHITELIST_GROUPS.length} 键位=${s.keyCount ?? 0} 跳过行=${s.skippedLines ?? 0}\n`,
    );
    for (const f of s.files ?? []) {
      process.stdout.write(`  SCAN ${f.file} keys=${f.keys} skipped=${f.skipped} violations=${f.violations} notes=${f.notes}\n`);
    }
    for (const e of result.errors) process.stdout.write(`  ERROR ${e}\n`);
    for (const v of result.violations) process.stdout.write(`  VIOLATION ${formatFinding(v)}\n`);
    for (const n of result.notes) process.stdout.write(`  NOTE ${formatFinding(n)}\n`);
    for (const b of result.blindspots) process.stdout.write(`  BLINDSPOT ${b}\n`);
    process.stdout.write(
      result.exit === EXIT.CLEAN
        ? `[check-env-file-hygiene] PASS：0 违规（NOTE ${result.notes.length} 条；NOTE 不是违规，但须逐条定性）\n`
        : result.exit === EXIT.VIOLATION
          ? `[check-env-file-hygiene] RED：${result.violations.length} 条违规 ⇒ exit 1\n`
          : `[check-env-file-hygiene] INCONCLUSIVE：证据不可得 ⇒ exit 2（未知不等于安全）\n`,
    );
  }
  process.exitCode = result.exit;
}

function isMainModule() {
  try {
    const self = resolve(decodeURIComponent(new URL(import.meta.url).pathname).replace(/^\/([A-Za-z]:)/, "$1"));
    return self.toLowerCase() === resolve(process.argv[1] ?? "").toLowerCase();
  } catch {
    return false;
  }
}

if (isMainModule()) main();
