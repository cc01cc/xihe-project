#!/usr/bin/env node
/**
 * xh-log — 跨模块日志关联查询（只读）。
 *
 * 把 cp / agent / runtime（+ 可选 ui）的日志合并成一条按时间排序的时间线。
 * 存在意义：同一个 run 的痕迹散在三种互不兼容的行格式里 ——
 *
 *   cp      `2026-11-26 09:53:14.006 [thread] INFO  logger [rid=<uuid>] - msg`   （本机时区，无偏移量）
 *   agent   `2026-11-26 09:54:25.172 | INFO     | mod:func:line - msg`            （本机时区，无偏移量）
 *   runtime `2026-11-26T01:51:52.588835Z  INFO xihe_runtime::heartbeat: msg`      （UTC，带 Z）
 *   cp-json `{"@timestamp":"...Z","requestId":"...","runId":"..."}`               （JSONL，仅文件侧）
 *
 * 关联键字段名也不一致：CP/Agent 用 `requestId`/`runId`（camel），Agent 的 python 变量是
 * `request_id`，Runtime 的 `Correlation::render()` 追加的是 `requestId=`/`runId=`/`toolCallId=`。
 * 所以本工具**不做字段名假设**，一律从行文本里按已知键名抽，键名清单集中在 KEY_NAMES。
 *
 * 三条硬规矩（task-1152）：
 *   1. 缺模块日志 ⇒ 该模块报 `unknown` 并点名原因，**绝不**静默少一个模块还打 ok；
 *   2. `unknown`（扫不到东西）与 `0 命中`（扫到了但没有这个 id）必须是两种状态；
 *   3. 无时区的时间戳是**假定时区**，输出头必须写明 assumption，不许假装精确。
 *
 * 用法：
 *   node scripts/xh-log.mjs --run <runId>              [--stack 7] [--repo <path>] [--json]
 *   node scripts/xh-log.mjs --request <requestId>      ...
 *   node scripts/xh-log.mjs --session <sessionId>      [--with-ui]
 *   node scripts/xh-log.mjs --dir <logsDir> --run <id>    # 直接指一个日志目录（测试用）
 *   --tz +08:00   无时区行的假定偏移（默认本机偏移）
 *
 * 退出码：0 = 全部模块都有命中
 *         3 = 有模块 no-match（扫到了 0 条，属于「真 0」，不是 unknown）
 *         4 = 至少一个模块 unknown（文件缺失/不可读）—— 有读数也不许当 PASS
 *         2 = 一个模块都没扫到（整次查询无意义）
 */
import { existsSync, readdirSync, readFileSync, statSync } from "node:fs";
import { basename, join, resolve } from "node:path";
import { gunzipSync } from "node:zlib";

/** 三模块的键名清单（互不相同的字段名都在这里，别在解析分支里再写死一份）。 */
export const KEY_NAMES = [
  "requestId",
  "request_id",
  "runId",
  "run_id",
  "sessionId",
  "session_id",
  "workspaceId",
  "workspace_id",
  "toolCallId",
  "tool_call_id",
  "connectionGeneration",
  "connection_generation",
  "invocationId",
  "invocation_id",
  "jobId",
  "job_id",
  "parentRunId",
  "parent_run_id",
  "deviceId",
  "device_id",
];

/** 规范化键名（把 snake_case 折叠到 camel，只用于匹配，不改输出）。 */
export function canonicalKey(name) {
  return name.replace(/_([a-z])/g, (_, c) => c.toUpperCase());
}

/** 一个 query 的三种模式。 */
export const QUERY_KINDS = ["request", "run", "session"];

const MODULE_ORDER = { cp: 0, agent: 1, runtime: 2, ui: 3 };

/**
 * 解析带偏移量的时间戳。
 * 返回 { ms, zone: "utc" | "offset" | "assumed", raw }。
 * 无时区的行按 assumedOffsetMinutes 解释，并明确标记 zone="assumed"。
 */
export function parseTimestamp(raw, assumedOffsetMinutes) {
  if (!raw) return null;
  const text = String(raw).trim();
  // 2026-11-26T01:51:52.588835Z / 2026-11-26T01:51:52,588Z
  const isoZ = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:[.,](\d+))?Z$/.exec(text);
  if (isoZ) {
    const ms = fractionToMs(isoZ[7]);
    return {
      ms: Date.UTC(+isoZ[1], +isoZ[2] - 1, +isoZ[3], +isoZ[4], +isoZ[5], +isoZ[6], ms),
      zone: "utc",
      raw: text,
    };
  }
  // 2026-11-26T01:51:52.588+08:00
  const isoOffset =
    /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2}):(\d{2})(?:[.,](\d+))?([+-]\d{2}:\d{2})$/.exec(text);
  if (isoOffset) {
    const ms = fractionToMs(isoOffset[7]);
    const offsetMin = offsetToMinutes(isoOffset[8]);
    return {
      ms:
        Date.UTC(
          +isoOffset[1],
          +isoOffset[2] - 1,
          +isoOffset[3],
          +isoOffset[4],
          +isoOffset[5],
          +isoOffset[6],
          ms,
        ) -
        offsetMin * 60_000,
      zone: "offset",
      raw: text,
    };
  }
  // 2026-11-26 09:53:14.006 +08:00  （logrus 显式偏移量：空格分隔，不是 ISO 'T'）
  const localWithOffset =
    /^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2}):(\d{2})(?:[.,](\d+))? ([+-]\d{2}:\d{2})$/.exec(text);
  if (localWithOffset) {
    const ms = fractionToMs(localWithOffset[7]);
    const offsetMin = offsetToMinutes(localWithOffset[8]);
    return {
      ms:
        Date.UTC(
          +localWithOffset[1],
          +localWithOffset[2] - 1,
          +localWithOffset[3],
          +localWithOffset[4],
          +localWithOffset[5],
          +localWithOffset[6],
          ms,
        ) -
        offsetMin * 60_000,
      zone: "offset",
      raw: text,
    };
  }
  // 2026-11-26 09:53:14.006  （cp / agent 的控制台 pattern：本机时区，无偏移量）
  // 2026-11-26 09:53:14.006 +08:00  （Agent 近期版本把偏移量显式打出来了）
  const local = /^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2}):(\d{2})(?:[.,](\d+))?$/.exec(text);
  if (local) {
    const ms = fractionToMs(local[7]);
    return {
      ms:
        Date.UTC(+local[1], +local[2] - 1, +local[3], +local[4], +local[5], +local[6], ms) -
        assumedOffsetMinutes * 60_000,
      zone: "assumed",
      raw: text,
    };
  }
  return null;
}

function fractionToMs(fraction) {
  if (!fraction) return 0;
  return Number((fraction + "00").slice(0, 3));
}

/** `+08:00` / `-0530` → 分钟。 */
export function offsetToMinutes(text) {
  const m = /^([+-])(\d{2}):?(\d{2})$/.exec(String(text).trim());
  if (!m) throw new Error(`bad tz offset: ${text}`);
  const minutes = Number(m[2]) * 60 + Number(m[3]);
  return m[1] === "-" ? -minutes : minutes;
}

/** 本机时区偏移（分钟，东为正）。 */
export function localOffsetMinutes(date = new Date()) {
  return -date.getTimezoneOffset();
}

/**
 * 从任意行文本抽关联键。返回 plain object（camel 规范化）。
 * 同时认 `key=value` 与 `"key":"value"` 两种写法（后者为 JSONL）。
 */
export function extractKeys(text) {
  const keys = {};
  const keyAlt = KEY_NAMES.join("|");
  const eqRe = new RegExp(`\\b(${keyAlt})\\s*=\\s*([^\\s,;\\]}"]+)`, "g");
  for (const m of String(text).matchAll(eqRe)) {
    keys[canonicalKey(m[1])] = m[2];
  }
  const jsonRe = new RegExp(`"(${keyAlt})"\\s*:\\s*"([^"]+)"`, "g");
  for (const m of String(text).matchAll(jsonRe)) {
    keys[canonicalKey(m[1])] = m[2];
  }
  // logback MDC 前缀 [rid=<uuid>] —— CP 控制台行的 requestId 不在 key=value 位置
  const ridRe = /\[rid=([^\]]+)\]/g;
  for (const m of String(text).matchAll(ridRe)) {
    const id = m[1].trim();
    if (id) keys.requestId = keys.requestId || id;
  }
  return keys;
}

/**
 * 解析一行日志。
 * 返回 null 表示这是续行（调用方应挂到上一条）。
 * 返回 { module, ms, zone, level, logger, text, keys, source }
 */
export function parseLogLine(module, rawLine, options = {}) {
  // Agent 用 logrus 彩色输出，stderr 被重定向后**仍带 ANSI 转义**（2026-11-26 实测：
  // 行首是 \x1b[32m）。不剥掉的话锚定 `^\d{4}-` 的正则会整段失配，
  // 表现是「文件很大但 parsed=0」——门看起来 ok、实际全失明。
  const line = stripAnsi(String(rawLine)).replace(/\r$/, "");
  if (!line.trim()) return null;

  // ---- CP 控制台 pattern ----
  // 2026-11-26 09:53:14.006 [thread] INFO  c.c.p.x.c.c.X [rid=] - msg
  const cpPattern =
    /^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) \[([^\]]*)\] (\w+)\s+(\S+) \[rid=([^\]]*)\] - (.*)$/.exec(
      line,
    );
  if (cpPattern) {
    return finish(
      module,
      cpPattern[1],
      cpPattern[3],
      cpPattern[4],
      cpPattern[6],
      cpPattern[5],
      options,
      line,
    );
  }

  // ---- Agent (logrus) ----
  // 2026-11-26 09:54:25.172 | INFO     | xihe_agent.main:reload_runtime_config:263 - msg
  // 2026-11-26 10:05:48.046 +08:00 | INFO     | ...   （新版带显式偏移量）
  const agentPattern =
    /^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}(?: \+\d{2}:\d{2}|\s-\d{2}:\d{2}|Z)?) \| (\w+)\s+\| ([^|]+?) - (.*)$/.exec(
      line,
    );
  if (agentPattern) {
    return finish(
      module,
      agentPattern[1],
      agentPattern[2],
      agentPattern[3].trim(),
      agentPattern[4],
      null,
      options,
      line,
    );
  }

  // ---- Runtime (tracing, UTC + Z) ----
  // 2026-11-26T01:51:52.588835Z  INFO xihe_runtime::heartbeat: msg
  const runtimePattern =
    /^(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:[.,]\d+)?Z)\s+(TRACE|DEBUG|INFO|WARN|ERROR)\s+([^:]+):\s*(.*)$/.exec(
      line,
    );
  if (runtimePattern) {
    return finish(
      module,
      runtimePattern[1],
      runtimePattern[2],
      runtimePattern[3].trim(),
      runtimePattern[4],
      null,
      options,
      line,
    );
  }

  // ---- JSONL（CP 文件侧 RedactingLogstashEncoder） ----
  if (line.startsWith("{")) {
    try {
      const obj = JSON.parse(line);
      const ts = obj["@timestamp"] ?? obj.timestamp ?? obj.time ?? null;
      const level = obj.level ?? obj["@level"] ?? obj.severity ?? "INFO";
      const logger = obj.logger_name ?? obj.logger ?? "";
      const text = obj.message ?? obj.msg ?? line;
      const keys = extractKeys(line);
      const parsed = ts
        ? parseTimestamp(String(ts), options.assumedOffsetMinutes ?? localOffsetMinutes())
        : null;
      return {
        module,
        ms: parsed ? parsed.ms : null,
        zone: parsed ? parsed.zone : "none",
        tsRaw: ts ? String(ts) : null,
        level: String(level).toUpperCase(),
        logger: String(logger),
        text: String(text),
        keys,
        source: options.source ?? null,
      };
    } catch {
      // 坏 JSON 落回纯文本分支，不丢行
    }
  }

  // ---- Agent uvicorn access log（无时间戳） ----
  const uvicorn = /^(INFO|WARNING|ERROR|CRITICAL):\s+(.*)$/.exec(line);
  if (uvicorn) {
    return finish(module, null, uvicorn[1], "uvicorn", uvicorn[2], null, options, line);
  }

  // ---- 兜底：带时间戳但格式未知的行（保留，level 标 null） ----
  const anyTs =
    /^(\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}:\d{2}(?:[.,]\d+)?(?:Z|[+-]\d{2}:?\d{2})?)/.exec(line);
  if (anyTs) {
    return finish(module, anyTs[1], null, null, line.slice(anyTs[1].length).trim(), null, options, line);
  }

  return null; // 续行（traceback / 堆栈）
}

/** 剥离 ANSI SGR / 光标序列。共用一份，别在解析分支里各写一套。 */
export function stripAnsi(text) {
  // eslint-disable-next-line no-control-regex
  return text.replace(/\u001b\[[0-9;]*[A-Za-z]/g, "");
}

function finish(module, tsRaw, level, logger, text, rid, options, rawLine) {
  const ts = parseTimestamp(tsRaw, options.assumedOffsetMinutes ?? localOffsetMinutes());
  // 关联键可能在 span/trace 前缀里（runtime: `request{request_id=...}:serve_inner:`），
  // 所以必须从**整行**抽，不能只抽 message 段 —— 只抽 text 会静默丢键（2026-11-26 实测）。
  const keys = extractKeys(`${rid ? `requestId=${rid} ` : ""}${rawLine ?? text}`);
  if (rid && !keys.requestId) keys.requestId = rid;
  return {
    module,
    ms: ts ? ts.ms : null,
    zone: ts ? ts.zone : "none",
    tsRaw: tsRaw ?? null,
    level: level ? String(level).toUpperCase() : null,
    logger: logger ?? null,
    text: text ?? "",
    keys,
    source: options.source ?? null,
  };
}

/**
 * 列出一个目录下的日志文件（含轮转与 gz）。
 * 跨日轮转的形态：cp.log、cp.log.2026-11-25.0.gz、agent.out.log.1
 */
export function discoverLogFiles(dir) {
  if (!existsSync(dir)) return [];
  const out = [];
  let names;
  try {
    names = readdirSync(dir);
  } catch {
    return [];
  }
  for (const name of names) {
    // 只认「当前文件 + 真正的轮转分片」：.log、.log.gz、.log.<数字>、.log.<日期>.<数字>(.gz)。
    // **不认 .log.bak / .log.old 之类**——2026-11-26 实测：宽松匹配会让「改名即缺失」的反证失效，
    // 因为备份文件仍被读进来，工具照样报 ok（这正是禁区「静默少模块还打 PASS」）。
    const isLog =
      name.endsWith(".log") ||
      name.endsWith(".log.gz") ||
      /\.log\.\d+(\.gz)?$/.test(name) ||
      /\.log\.\d{4}-\d{2}-\d{2}\.\d+(\.gz)?$/.test(name);
    if (!isLog) continue;
    const full = join(dir, name);
    try {
      if (!statSync(full).isFile()) continue;
    } catch {
      continue;
    }
    out.push(full);
  }
  // 按名字排序：轮转名的日期/序号保证分片顺序稳定，输出可复现
  return out.sort();
}

/** 读一个文件（自动 gunzip）。 */
export function readLogFile(full) {
  const buf = readFileSync(full);
  if (full.endsWith(".gz")) return gunzipSync(buf).toString("utf8");
  return buf.toString("utf8");
}

/**
 * 指定模块在哪些目录下找。
 * 约定（来自实盘布局，2026-11-26 实测）：
 *   cp      <stackRoot>/logs/cp.{out,err}.log + <repo>/logs/cp.log*
 *   runtime <stackRoot>/logs/runtime.{out,err}.log
 *   agent   <stackRoot>/logs/agent.{out,err}.log
 *   ui      <stackRoot>/logs/ui.log
 * 测试可以直接给 --dir，此时四模块共用一个目录。
 */
export function moduleSources(module, { dir, stackRoot, repoRoot }) {
  const patterns = {
    cp: [/(^|[\\/])cp[^\\/]*\.log/, /(^|[\\/])cp\.log/],
    runtime: [/runtime[^\\/]*\.log/],
    agent: [/agent[^\\/]*\.log/],
    ui: [/(^|[\\/])ui[^\\/]*\.log/],
  };
  const matchAny = (file) => patterns[module].some((re) => re.test(file));
  if (dir) return discoverLogFiles(dir).filter(matchAny);

  const sources = [];
  if (stackRoot) {
    const logs = join(stackRoot, "logs");
    if (module === "cp") {
      sources.push(join(logs, "cp.out.log"), join(logs, "cp.err.log"));
      sources.push(...discoverLogFiles(logs).filter((f) => /(^|[\\/])cp\.log/.test(f)));
    } else if (module === "runtime") {
      sources.push(join(logs, "runtime.out.log"), join(logs, "runtime.err.log"));
      sources.push(...discoverLogFiles(logs).filter((f) => /runtime\.log/.test(f)));
    } else if (module === "agent") {
      sources.push(join(logs, "agent.out.log"), join(logs, "agent.err.log"));
      sources.push(...discoverLogFiles(logs).filter((f) => /agent\.log/.test(f)));
    } else if (module === "ui") {
      sources.push(join(logs, "ui.log"));
    }
  }
  if (repoRoot && module === "cp") {
    const logs = join(repoRoot, "logs");
    sources.push(...discoverLogFiles(logs).filter((f) => /(^|[\\/])cp\.log/.test(f)));
  }
  return [...new Set(sources)].filter((f) => existsSync(f));
}

/**
 * 收集一个模块的所有条目，并记录该模块的「读数状态」。
 * 状态是五种，不可互相顶替：
 *   ok         —— 读到 N 条其中有命中
 *   no-match   —— 读到 N 条但 0 条命中（真 0，不是 unknown）
 *   empty      —— 文件在，但没有一行可解析（未知的一种：扫到空集）
 *   absent     —— 一个文件都不存在（unknown）
 *   unreadable —— 文件存在但全部读失败（unknown）
 */
export function collectModule(module, queryId, sources, options = {}) {
  if (sources.length === 0) {
    return {
      module,
      status: "absent",
      lines: 0,
      matched: 0,
      sources: [],
      detail: "no log file found",
      entries: [],
    };
  }
  const entries = [];
  let scanned = 0;
  const failures = [];
  for (const file of sources) {
    let content;
    try {
      content = readLogFile(file);
    } catch (error) {
      failures.push({ file, error: String(error.message ?? error) });
      continue;
    }
    let lineNo = 0;
    for (const line of content.split("\n")) {
      lineNo += 1;
      if (!line.trim()) continue;
      scanned += 1;
      const parsed = parseLogLine(module, line, { ...options, source: file });
      if (parsed) {
        parsed.lineIndex = lineNo;
        entries.push(parsed);
      } else if (entries.length > 0) {
        // 续行：挂到上一条，保住 traceback/堆栈上下文
        const last = entries[entries.length - 1];
        last.text = `${last.text}\n${line}`;
      }
    }
  }
  if (failures.length === sources.length) {
    return {
      module,
      status: "unreadable",
      lines: 0,
      matched: 0,
      sources,
      detail: `all reads failed: ${failures
        .map((f) => `${basename(f.file)}:${f.error}`)
        .join("; ")}`,
      entries: [],
    };
  }
  if (scanned === 0) {
    return {
      module,
      status: "empty",
      lines: 0,
      matched: 0,
      sources,
      detail: "files exist but contain no lines",
      entries: [],
      failures,
    };
  }
  const matched = entries.filter((e) => matchesQuery(e, queryId));
  return {
    module,
    status: matched.length > 0 ? "ok" : "no-match",
    lines: entries.length,
    scanned,
    matched: matched.length,
    sources,
    entries: matched,
    failures,
  };
}

/** 命中判据：优先精确键值比对；退化为子串（并在结果里标明匹配方式）。 */
export function matchesQuery(entry, queryId) {
  for (const value of Object.values(entry.keys)) {
    if (value === queryId) {
      entry.matchVia = "key";
      return true;
    }
  }
  if (entry.text.includes(queryId)) {
    entry.matchVia = entry.matchVia ?? "substr";
    return true;
  }
  return false;
}

/**
 * 合并时间线。乱序输入 ⇒ 有序输出：按 ms 升序，ms 缺失的排末尾；
 * 同 ms 按模块序（cp→agent→runtime→ui）+ 文件名 + 行号，保证同一输入两次运行结果一致。
 */
export function buildTimeline(collections) {
  const all = [];
  for (const c of collections) {
    for (const e of c.entries ?? []) all.push(e);
  }
  all.sort((a, b) => {
    if (a.ms === null && b.ms === null) return compareTie(a, b);
    if (a.ms === null) return 1;
    if (b.ms === null) return -1;
    if (a.ms !== b.ms) return a.ms - b.ms;
    return compareTie(a, b);
  });
  return all;
}

/**
 * 去掉相邻完全重复的行（同一模块、同一毫秒、同一文本）。
 * 背景：2026-11-26 实测 stack-2 的 agent.err.log 相邻相同行占 51.9%（672 行里 349 行），
 * 是因为 logrus 双 handler 把同一记录写了两次。不去重会让时间线里每个事件出现两遍，
 * 看起来像「跑了两次」。**默认不去重**（保真），只有显式 --dedupe 才折叠。
 */
export function dedupeAdjacent(entries) {
  const out = [];
  let dropped = 0;
  for (const e of entries) {
    const prev = out[out.length - 1];
    if (
      prev &&
      prev.module === e.module &&
      prev.ms === e.ms &&
      prev.level === e.level &&
      prev.text === e.text
    ) {
      dropped += 1;
      continue;
    }
    out.push(e);
  }
  return { entries: out, dropped };
}

function compareTie(a, b) {
  const om = (MODULE_ORDER[a.module] ?? 9) - (MODULE_ORDER[b.module] ?? 9);
  if (om !== 0) return om;
  const bySource = String(a.source ?? "").localeCompare(String(b.source ?? ""));
  if (bySource !== 0) return bySource;
  return (a.lineIndex ?? 0) - (b.lineIndex ?? 0);
}

/** 状态汇总：哪些模块 unknown / no-match / ok。 */
export function summarize(collections) {
  return {
    unknown: collections.filter((c) => ["absent", "empty", "unreadable"].includes(c.status)),
    noMatch: collections.filter((c) => c.status === "no-match"),
    ok: collections.filter((c) => c.status === "ok"),
    absent: collections.filter((c) => c.status === "absent"),
  };
}

export function exitCodeFor(collections) {
  const { unknown, noMatch, ok, absent } = summarize(collections);
  if (absent.length === collections.length) return 2; // 一条文件都没有：整次查询无意义
  if (unknown.length > 0) return 4; // 有模块不知道 —— 不许当 PASS
  if (noMatch.length > 0) return 3; // 扫到了但 0 命中，这是真 0
  if (ok.length === 0) return 2;
  return 0;
}

function formatTime(ms, zone) {
  if (ms === null) return "-----------------------";
  const iso = new Date(ms).toISOString();
  return zone === "assumed" ? iso.replace("Z", "Z?") : iso;
}

/** 人类可读的时间线（机器可读走 --json）。 */
export function formatTimeline(collections, meta) {
  const lines = [];
  lines.push(
    `# xh-log query=${meta.kind}:${meta.id} tz=${meta.tz} (${meta.tzSource}) modules=${meta.modules.join(",")}`,
  );
  for (const c of collections) {
    const srcs = c.sources.map((s) => basename(s)).join(",");
    if (c.status === "ok") {
      lines.push(
        `# ${c.module}: ok matched=${c.matched} scanned=${c.scanned} files=${c.sources.length} [${srcs}]`,
      );
    } else if (c.status === "no-match") {
      lines.push(
        `# ${c.module}: no-match matched=0 scanned=${c.scanned} files=${c.sources.length} [${srcs}]`,
      );
    } else {
      lines.push(`# ${c.module}: UNKNOWN reason=${c.status} detail=${c.detail}`);
    }
  }
  if (meta.zoneAssumed) {
    lines.push("# note: 无偏移量的行按假定偏移解释（时间带 ? 后缀），不视为精确时刻");
  }
  if (meta.dedupe) {
    lines.push(`# note: --dedupe 折叠了 ${meta.dedupeDropped} 条相邻重复行（Agent 双 handler 造成）`);
  }
  lines.push("");
  const timeline = buildTimeline(collections);
  if (timeline.length === 0) {
    lines.push("(no matching lines)");
    return lines.join("\n");
  }
  for (const e of timeline) {
    const level = e.level ?? "?";
    const logger = e.logger ? ` ${e.logger}` : "";
    const via = e.matchVia === "substr" ? " [via=substr]" : "";
    const firstLine = e.text.split("\n")[0];
    lines.push(
      `${formatTime(e.ms, e.zone)} ${e.module.padEnd(7)} ${level.padEnd(5)}${logger}${via} ${firstLine}`,
    );
  }
  return lines.join("\n");
}

/** CLI 参数（不引第三方库）。 */
export function parseArgs(argv) {
  const args = { _: [] };
  for (let i = 0; i < argv.length; i += 1) {
    const token = argv[i];
    if (!token.startsWith("--")) {
      args._.push(token);
      continue;
    }
    const key = token.slice(2);
    if (key === "json" || key === "with-ui" || key === "help" || key === "dedupe") {
      args[key === "with-ui" ? "withUi" : key] = true;
      continue;
    }
    const value = argv[i + 1];
    if (value === undefined || value.startsWith("--")) throw new Error(`--${key} needs a value`);
    args[key] = value;
    i += 1;
  }
  return args;
}

function pickQuery(args) {
  for (const kind of QUERY_KINDS) {
    if (args[kind]) return { kind, id: String(args[kind]) };
  }
  return null;
}

function resolveStackRoot(args) {
  const repoRoot = args.repo ? resolve(args.repo) : null;
  if (args.stack && repoRoot) return join(repoRoot, ".xihe-stacks", String(args.stack));
  if (args["stack-root"]) return resolve(args["stack-root"]);
  return null;
}

function offsetToText(minutes) {
  const sign = minutes < 0 ? "-" : "+";
  const abs = Math.abs(minutes);
  return `${sign}${String(Math.floor(abs / 60)).padStart(2, "0")}:${String(abs % 60).padStart(2, "0")}`;
}

export function run(argv, io = { stdout: (m) => console.log(m), stderr: (m) => console.error(m) }) {
  let args;
  try {
    args = parseArgs(argv);
  } catch (error) {
    io.stderr(`xh-log: ${error.message}`);
    return 1;
  }
  if (args.help) {
    io.stdout(HELP);
    return 0;
  }
  const query = pickQuery(args);
  if (!query) {
    io.stderr("xh-log: need one of --request <id> / --run <id> / --session <id>");
    return 1;
  }
  const tzText = args.tz ?? process.env.XIHE_LOG_TZ ?? offsetToText(localOffsetMinutes());
  const tzSource = args.tz ? "explicit" : process.env.XIHE_LOG_TZ ? "env" : "local";
  let assumedOffsetMinutes;
  try {
    assumedOffsetMinutes = offsetToMinutes(tzText);
  } catch (error) {
    io.stderr(`xh-log: ${error.message}`);
    return 1;
  }
  const dir = args.dir ? resolve(args.dir) : null;
  const stackRoot = resolveStackRoot(args);
  const repoRoot = args.repo ? resolve(args.repo) : null;
  if (!dir && !stackRoot) {
    io.stderr("xh-log: need --dir <logsDir> or --stack <n> --repo <repoRoot>");
    return 1;
  }
  const modules = args.withUi ? ["cp", "agent", "runtime", "ui"] : ["cp", "agent", "runtime"];
  const options = { assumedOffsetMinutes };
  const collections = modules.map((module) =>
    collectModule(module, query.id, moduleSources(module, { dir, stackRoot, repoRoot }), options),
  );
  // --dedupe：只在用户显式要求时折叠相邻重复，且必须把折叠数报出来（不静默丢行）
  let dedupeDropped = 0;
  if (args.dedupe) {
    for (const c of collections) {
      const r = dedupeAdjacent(c.entries ?? []);
      dedupeDropped += r.dropped;
      c.entries = r.entries;
      c.matched = r.entries.length;
    }
  }
  // 只有真正出现「假定偏移」的行，才在头里声明假设 —— 否则声明会变成噪音/误导
  const zoneAssumed = collections.some((c) => (c.entries ?? []).some((e) => e.zone === "assumed"));
  const meta = {
    kind: query.kind,
    id: query.id,
    tz: tzText,
    tzSource,
    modules,
    zoneAssumed,
    dedupeDropped: args.dedupe ? dedupeDropped : 0,
    dedupe: Boolean(args.dedupe),
  };
  const code = exitCodeFor(collections);
  if (args.json) {
    io.stdout(
      JSON.stringify(
        {
          meta,
          modules: collections.map((c) => ({
            module: c.module,
            status: c.status,
            matched: c.matched ?? 0,
            scanned: c.scanned ?? 0,
            detail: c.detail ?? null,
            sources: c.sources.map((s) => basename(s)),
          })),
          timeline: buildTimeline(collections).map((e) => ({
            ms: e.ms,
            zone: e.zone,
            module: e.module,
            level: e.level,
            logger: e.logger,
            text: e.text,
            matchVia: e.matchVia ?? null,
          })),
          exit: code,
        },
        null,
        2,
      ),
    );
  } else {
    io.stdout(formatTimeline(collections, meta));
  }
  // 不论 --json 与否都把「结果不完整」报到 stderr：机器消费者只看 stdout 的 JSON，
 //  但它不会读 exit code 之外的信号；少模块必须在两路都可见（2026-11-26 实测的盲区）。
  const { unknown, noMatch } = summarize(collections);
  if (unknown.length > 0) {
    io.stderr(
      `xh-log: UNKNOWN modules (${unknown
        .map((c) => `${c.module}:${c.status}`)
        .join(", ")}) — 结果不完整，退出码 ${code}`,
    );
  } else if (noMatch.length > 0) {
    io.stderr(`xh-log: no matching line in ${noMatch.map((c) => c.module).join(", ")} (真 0 命中)`);
  }
  return code;
}

export const HELP = `xh-log — 跨模块日志关联查询（只读）

  node scripts/xh-log.mjs --run <runId>        --stack 7 --repo <A03 root>
  node scripts/xh-log.mjs --request <uuid>     --stack 7 --repo <A03 root>
  node scripts/xh-log.mjs --session <id>       --stack 7 --repo <A03 root> --with-ui
  node scripts/xh-log.mjs --dir <logsDir> --run <id>     # 直接指目录

选项：
  --tz +08:00     无偏移量行的假定时区（默认本机偏移；输出头标注 assumed）
  --json          机器可读
  --stack-root P  直接给 .xihe-stacks/<n> 路径（替代 --stack/--repo）

退出码 0 ok / 3 no-match / 4 unknown（有模块缺日志）/ 2 什么都没扫到`;

if (process.argv[1] && basename(process.argv[1]) === "xh-log.mjs") {
  process.exit(run(process.argv.slice(2)));
}
