#!/usr/bin/env node
/**
 * xh-log 单测：全部用**合成日志夹具**，不依赖真实磁盘上的栈日志
 * （真栈日志会随时间轮转/清空，把测试绑在它上面等于让测试随机变红）。
 *
 * 合成夹具刻意复刻三种真实行格式（2026-11-26 实盘取样，见卡面「事实」段）：
 *   cp      2026-11-26 09:53:14.006 [scheduling-2] INFO  c.c.p.x.c.c.RuntimeHeartbeatController [rid=...] - [LIFECYCLE] ...
 *   agent   2026-11-26 09:54:25.172 | INFO     | xihe_agent.main:reload_runtime_config:263 - [LIFECYCLE] ...
 *   runtime 2026-11-26T01:51:52.588835Z  INFO request{request_id=...}:serve_inner: timeout: tool call wait: ... toolCallId=...
 */
import assert from "node:assert/strict";
import { mkdtempSync, mkdirSync, renameSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { gzipSync } from "node:zlib";
import { test } from "node:test";

import {
  buildTimeline,
  collectModule,
  dedupeAdjacent,
  exitCodeFor,
  extractKeys,
  localOffsetMinutes,
  moduleSources,
  offsetToMinutes,
  parseLogLine,
  parseTimestamp,
  run,
  stripAnsi,
} from "../src/log.mjs";

const TZ = 480; // +08:00 —— 显式钉住，避免测试随机器时区漂移
const RUN_ID = "3c58bebf-5602-4911-b084-f46327eba3e2";
const REQ_ID = "6c86d5a7-743d-433d-be8e-41655416504b";

function fixtureDir() {
  return mkdtempSync(join(tmpdir(), "xh-log-fixture-"));
}

/** 写一份三模块合成日志，时间刻意乱序。 */
function writeTriplet(dir, { runId = RUN_ID, requestId = REQ_ID } = {}) {
  mkdirSync(dir, { recursive: true });
  // cp 09:53:14.006 / agent 09:54:25.172 / runtime 01:51:52.588Z(=09:51:52+08)
  // 故意让 runtime 最晚写文件、时间最早 —— 排序不能靠文件顺序
  writeFileSync(
    join(dir, "cp.out.log"),
    [
      `2026-11-26 09:54:22.585 [tomcat-handler-75876] INFO  c.c.p.x.c.c.ChatController [rid=${requestId}] - [LIFECYCLE] service=cp event=chat_stream_end runId=${runId} outcome=ok`,
      `2026-11-26 09:52:00.000 [scheduling-2] INFO  c.c.p.x.c.s.ScheduledTaskScanService [rid=] - [LIFECYCLE] service=cp event=scheduled_task_scan_completed expired=0 due=0`,
    ].join("\n"),
    "utf8",
  );
  writeFileSync(
    join(dir, "agent.err.log"),
    [
      `2026-11-26 09:53:00.000 | INFO     | xihe_agent.api.chat:chat:536 - [LIFECYCLE] service=agent event=chat_stream_started requestId=${requestId} sessionId=s-1 runId=${runId} provider=fake`,
      `WARNING:  Unsupported upgrade request.`,
    ].join("\n"),
    "utf8",
  );
  writeFileSync(
    join(dir, "runtime.out.log"),
    [
      `2026-11-26T01:51:52.588835Z  INFO request{request_id=${requestId}}:serve_inner: timeout: tool call wait: layer=runtime_exec toolCallId=tc-1 runId=${runId} tool=list_directory`,
      `2026-11-26T01:51:53.100000Z  INFO xihe_runtime::heartbeat: heartbeat: sent deviceId=dev-1 status=ready`,
    ].join("\n"),
    "utf8",
  );
}

test("三模块行格式各自解析出模块、级别与关联键", () => {
  const cp = parseLogLine(
    "cp",
    `2026-11-26 09:54:22.585 [tomcat-handler-75876] INFO  c.c.p.x.c.c.ChatController [rid=${REQ_ID}] - event=chat_stream_end runId=${RUN_ID}`,
    { assumedOffsetMinutes: TZ },
  );
  assert.equal(cp.module, "cp");
  assert.equal(cp.level, "INFO");
  assert.equal(cp.zone, "assumed", "cp 控制台行无偏移量 ⇒ 必须标 assumed，不许假装精确");
  assert.equal(cp.keys.requestId, REQ_ID, "rid= 必须被认成 requestId");
  assert.equal(cp.keys.runId, RUN_ID);

  const agent = parseLogLine(
    "agent",
    `2026-11-26 09:53:00.000 | INFO     | xihe_agent.api.chat:chat:536 - requestId=${REQ_ID} runId=${RUN_ID}`,
    { assumedOffsetMinutes: TZ },
  );
  assert.equal(agent.module, "agent");
  assert.equal(agent.logger, "xihe_agent.api.chat:chat:536");
  assert.equal(agent.keys.runId, RUN_ID);

  const runtime = parseLogLine(
    "runtime",
    `2026-11-26T01:51:52.588835Z  INFO request{request_id=${REQ_ID}}:serve_inner: toolCallId=tc-1 tool=list_directory`,
    { assumedOffsetMinutes: TZ },
  );
  assert.equal(runtime.zone, "utc", "runtime 带 Z ⇒ 不许被当成 assumed");
  assert.equal(
    runtime.keys.requestId,
    REQ_ID,
    "关联键在 span 前缀里（request{request_id=...}）—— 只抽 message 段会静默丢键",
  );
  assert.equal(runtime.keys.toolCallId, "tc-1");
});

test("runtime UTC 与 cp/agent 本地时间归一后同一事件只差毫秒级", () => {
  const utcLine = parseLogLine("runtime", "2026-11-26T01:51:52.588835Z  INFO rt: msg", {
    assumedOffsetMinutes: TZ,
  });
  const localLine = parseLogLine(
    "cp",
    "2026-11-26 09:51:52.588 [t] INFO  c.X [rid=] - msg",
    { assumedOffsetMinutes: TZ },
  );
  assert.equal(utcLine.ms, localLine.ms, "同一时刻：runtime 的 UTC 与 cp 的 +08:00 必须落在同一 ms");
  // 反证：不假定时区就会差 8 小时 —— 这条守住「assumed 必须显式」
  const wrong = parseLogLine("cp", "2026-11-26 09:51:52.588 [t] INFO  c.X [rid=] - msg", {
    assumedOffsetMinutes: 0,
  });
  assert.equal(wrong.ms - utcLine.ms, 8 * 3600 * 1000);
});

test("跨日轮转 + gz 分片都能读，且按时间有序（乱序输入 ⇒ 有序输出）", () => {
  const dir = fixtureDir();
  // 文件名字典序与时间序相反：a-old.gz 最新、z-new.log 最旧 —— 只靠文件名排序必错
  writeFileSync(
    join(dir, "cp.out.log.2026-11-25.0.gz"),
    gzipSync(
      Buffer.from(
        `2026-11-26 09:55:00.000 [t] INFO  c.X [rid=${REQ_ID}] - late-line runId=${RUN_ID}\n`,
        "utf8",
      ),
    ),
  );
  writeFileSync(
    join(dir, "cp.out.log"),
    `2026-11-26 09:50:00.000 [t] INFO  c.X [rid=${REQ_ID}] - early-line runId=${RUN_ID}\n`,
    "utf8",
  );
  writeFileSync(
    join(dir, "runtime.out.log"),
    `2026-11-26T01:52:00.000000Z  INFO request{request_id=${REQ_ID}}: mid-line toolCallId=tc-1\n`,
    "utf8",
  );
  const sources = moduleSources("cp", { dir });
  assert.equal(sources.length, 2, `应当发现 .log 与 .log.*.gz 两个分片，实际 ${sources.join(",")}`);

  const cp = collectModule("cp", REQ_ID, sources, { assumedOffsetMinutes: TZ });
  assert.equal(cp.status, "ok");
  const runtime = collectModule(
    "runtime",
    REQ_ID,
    moduleSources("runtime", { dir }),
    { assumedOffsetMinutes: TZ },
  );
  const timeline = buildTimeline([cp, runtime]);
  const texts = timeline.map((e) => e.text.split("\n")[0]);
  assert.match(texts[0], /early-line/);
  assert.match(texts[1], /mid-line/);
  assert.match(texts[2], /late-line/);
});

test("--dir 模式给出三模块并有序；乱序行输入也排好", () => {
  const dir = fixtureDir();
  writeTriplet(dir);
  const captures = { out: [], err: [] };
  const code = run(["--dir", dir, "--run", RUN_ID, "--tz", "+08:00", "--json"], {
    stdout: (m) => captures.out.push(m),
    stderr: (m) => captures.err.push(m),
  });
  const payload = JSON.parse(captures.out.join(""));
  const modules = payload.modules.map((m) => `${m.module}:${m.status}`).sort();
  assert.deepEqual(modules, ["agent:ok", "cp:ok", "runtime:ok"], `实际 ${modules.join(",")}`);
  assert.equal(code, 0, `三模块全 ok ⇒ exit 0，实际 ${code}`);
  const stamps = payload.timeline.map((e) => e.ms);
  for (let i = 1; i < stamps.length; i += 1) {
    assert.ok(stamps[i] >= stamps[i - 1], `时间线必须升序，第 ${i} 条 ${stamps[i]} < ${stamps[i - 1]}`);
  }
  assert.equal(payload.timeline[0].module, "runtime", "runtime 01:51:52Z 最早（= 09:51:52+08）");
});

test("缺模块日志 ⇒ unknown 点名，绝不静默打 ok（反证：改名后必须红）", () => {
  const dir = fixtureDir();
  writeTriplet(dir);
  // 反证来源：卡面要求 4 —— 把某模块日志改名 ⇒ 必须点名缺哪个
  // 用 .bak 后缀（真实场景的「改名」）：工具不得把它当轮转分片偷偷读回来
  renameSync(join(dir, "runtime.out.log"), join(dir, "runtime.out.log.bak"));

  const captures = { out: [], err: [] };
  const code = run(["--dir", dir, "--request", REQ_ID, "--tz", "+08:00", "--json"], {
    stdout: (m) => captures.out.push(m),
    stderr: (m) => captures.err.push(m),
  });
  const payload = JSON.parse(captures.out.join(""));
  const runtime = payload.modules.find((m) => m.module === "runtime");
  assert.equal(runtime.status, "absent", `改名后 runtime 必须 absent，实际 ${runtime.status}`);
  assert.equal(code, 4, `有模块 unknown ⇒ exit 4（不许当 PASS），实际 ${code}`);
  const errText = captures.err.join("");
  assert.match(errText, /runtime:absent/, `stderr 必须点名缺哪个模块，实际：${errText}`);

  // 对照：三模块齐全时是 0，证明 4 不是恒定的
  renameSync(join(dir, "runtime.out.log.bak"), join(dir, "runtime.out.log"));
  const ok = run(["--dir", dir, "--request", REQ_ID, "--tz", "+08:00"], {
    stdout: () => {},
    stderr: () => {},
  });
  assert.equal(ok, 0);
});

test("unknown 与 0 命中必须分开：文件在但没这个 id ⇒ no-match(3)，不是 absent(4)", () => {
  const dir = fixtureDir();
  writeTriplet(dir);

  const captures = { out: [], err: [] };
  const code = run(["--dir", dir, "--run", "no-such-run-id", "--tz", "+08:00", "--json"], {
    stdout: (m) => captures.out.push(m),
    stderr: (m) => captures.err.push(m),
  });
  const payload = JSON.parse(captures.out.join(""));
  assert.deepEqual(
    payload.modules.map((m) => m.status),
    ["no-match", "no-match", "no-match"],
    "扫到了文件但 0 命中 ⇒ 三个都是 no-match",
  );
  assert.equal(code, 3, `真 0 命中 ⇒ exit 3，实际 ${code}`);
  assert.equal(payload.modules[0].scanned > 0, true, "no-match 必须带 scanned 数，证明真的扫过");
});

test("文件在但为空 ⇒ empty(unknown)，不是 no-match", () => {
  const dir = fixtureDir();
  mkdirSync(dir, { recursive: true });
  writeFileSync(join(dir, "cp.out.log"), "\n\n", "utf8");
  const c = collectModule("cp", REQ_ID, moduleSources("cp", { dir }), { assumedOffsetMinutes: TZ });
  assert.equal(c.status, "empty");
  assert.equal(exitCodeFor([c]), 4, "扫到空集属于 unknown，必须 4 不是 3");
});

test("一个文件都没有 ⇒ exit 2（整次查询无意义）", () => {
  const dir = fixtureDir();
  const code = run(["--dir", dir, "--run", RUN_ID], { stdout: () => {}, stderr: () => {} });
  assert.equal(code, 2);
});

test("堆栈续行挂到上一条，不被当成独立事件丢弃", () => {
  const dir = fixtureDir();
  writeFileSync(
    join(dir, "cp.out.log"),
    [
      `2026-11-26 09:54:22.585 [t] ERROR c.X [rid=${REQ_ID}] - boom runId=${RUN_ID}`,
      "\tat com.cc01cc.p.xihe.Something.run(Something.java:1)",
      "\tCaused by: java.lang.IllegalStateException",
    ].join("\n"),
    "utf8",
  );
  const c = collectModule("cp", REQ_ID, moduleSources("cp", { dir }), { assumedOffsetMinutes: TZ });
  assert.equal(c.matched, 1, "三行必须合成 1 条事件，而不是 1 条 + 2 条续行被丢");
  assert.match(c.entries[0].text, /Caused by:/);
});

test("JSONL 行（CP 文件侧）与文本行混排时都能解析", () => {
  const dir = fixtureDir();
  const jsonl = JSON.stringify({
    "@timestamp": "2026-11-26T01:50:00.000Z",
    level: "WARN",
    logger_name: "c.c.p.x.c.s.RunCheckpointService",
    message: "run_checkpoint_degraded",
    runId: RUN_ID,
    requestId: REQ_ID,
  });
  writeFileSync(
    join(dir, "cp.out.log"),
    [
      jsonl,
      `2026-11-26 09:52:00.000 [t] INFO  c.X [rid=${REQ_ID}] - text line runId=${RUN_ID}`,
    ].join("\n"),
    "utf8",
  );
  const c = collectModule("cp", RUN_ID, moduleSources("cp", { dir }), { assumedOffsetMinutes: TZ });
  assert.equal(c.status, "ok");
  const zones = c.entries.map((e) => e.zone).sort();
  assert.deepEqual(zones, ["assumed", "utc"], "JSONL 用 @timestamp（utc），文本行用 assumed");
});

test("键名差异：request_id/run_id 与 requestId/runId 归一到同一键", () => {
  const snake = extractKeys("request_id=abc run_id=def tool_call_id=ghi");
  assert.equal(snake.requestId, "abc");
  assert.equal(snake.runId, "def");
  assert.equal(snake.toolCallId, "ghi");
  const camel = extractKeys("requestId=abc runId=def toolCallId=ghi");
  assert.deepEqual(camel, snake, "两种写法必须得到同一结果");
});

test("时区工具：偏移解析与本地偏移", () => {
  assert.equal(offsetToMinutes("+08:00"), 480);
  assert.equal(offsetToMinutes("-05:30"), -330);
  assert.equal(offsetToMinutes("+0800"), 480);
  assert.ok(Math.abs(localOffsetMinutes()) <= 14 * 60, "本机偏移必须在 ±14h 内");
  assert.throws(() => offsetToMinutes("+8"), /bad tz/);
});

test("解析时间戳的三档来源必须可区分", () => {
  assert.equal(parseTimestamp("2026-11-26T01:51:52.588835Z", TZ).zone, "utc");
  assert.equal(parseTimestamp("2026-11-26T01:51:52.588+08:00", TZ).zone, "offset");
  assert.equal(parseTimestamp("2026-11-26 09:51:52.588", TZ).zone, "assumed");
  assert.equal(parseTimestamp("not-a-time", TZ), null);
  assert.equal(parseTimestamp(null, TZ), null);
});

test("--dedupe 只折叠相邻完全重复行，并把折叠数报出来（默认不折叠）", () => {
  const e = (ms, text) => ({ module: "agent", ms, level: "INFO", text });
  const input = [e(1, "a"), e(1, "a"), e(2, "b"), e(1, "a")];
  const { entries, dropped } = dedupeAdjacent(input);
  assert.equal(dropped, 1, "只折叠紧邻的那一条");
  assert.deepEqual(
    entries.map((x) => x.text + "@" + x.ms),
    ["a@1", "b@2", "a@1"],
    "非相邻的重复必须保留（顺序才是事实）",
  );

  const dir = fixtureDir();
  writeFileSync(
    join(dir, "agent.err.log"),
    [
      `2026-11-26 09:53:00.000 | INFO     | x.chat:535 - requestId=${REQ_ID} runId=${RUN_ID}`,
      `2026-11-26 09:53:00.000 | INFO     | x.chat:535 - requestId=${REQ_ID} runId=${RUN_ID}`,
    ].join("\n"),
    "utf8",
  );
  const plain = run(["--dir", dir, "--run", RUN_ID, "--tz", "+08:00", "--json"], {
    stdout: () => {},
    stderr: () => {},
  });
  const cNoDedupe = collectModule("agent", RUN_ID, moduleSources("agent", { dir }), { assumedOffsetMinutes: TZ });
  assert.equal(cNoDedupe.matched, 2, "默认不去重：两条都在");
  // 该夹具目录只有 agent 日志 ⇒ cp/runtime 是 absent ⇒ 4；这条不是本用例要验的，只确认不崩
  assert.equal(plain, 4, `只有 agent 日志时 cp/runtime 应 absent(4)，实际 ${plain}`);

  const captures = { out: [], err: [] };
  const code = run(["--dir", dir, "--run", RUN_ID, "--tz", "+08:00", "--json", "--dedupe"], {
    stdout: (m) => captures.out.push(m),
    stderr: (m) => captures.err.push(m),
  });
  const payload = JSON.parse(captures.out.join(""));
  assert.equal(code, 4, "同上：缺 cp/runtime 属 unknown");
  assert.equal(payload.meta.dedupeDropped, 1);
  assert.equal(payload.timeline.length, 1);
});

test("Agent 行带 ANSI 颜色码时仍必须解析（反证：不剥 ANSI ⇒ 整段失配、parsed=0）", () => {
  // 2026-11-26 实测原样：agent.err.log 行首是 ESC[32m
  const colored =
    "\u001b[32m2026-11-26 09:54:25.172\u001b[0m | \u001b[1mINFO    \u001b[0m | " +
    `\u001b[36mxihe_agent.main\u001b[0m:\u001b[36mreload_runtime_config\u001b[0m:263 - ` +
    `[LIFECYCLE] service=agent event=chat_stream_started requestId=${REQ_ID} runId=${RUN_ID}`;
  const parsed = parseLogLine("agent", colored, { assumedOffsetMinutes: TZ });
  assert.ok(parsed, "带 ANSI 的 agent 行必须被解析，不能被当续行丢掉");
  assert.equal(parsed.level, "INFO");
  assert.equal(parsed.keys.requestId, REQ_ID);
  assert.equal(parsed.ms, parseTimestamp("2026-11-26 09:54:25.172", TZ).ms);
  assert.equal(stripAnsi("\u001b[1mA\u001b[0m"), "A");

  // 反证：不做剥离的话 Anchored 正则 0 命中 —— 这条钉住「失明与通过同形」
  const naive = /^(\d{4}-\d{2}-\d{2} \d{2}:\d{2}:\d{2}\.\d{3}) \| (\w+)/.exec(colored);
  assert.equal(naive, null, "不剥 ANSI 时锚定正则会失配（这就是假绿的来源）");

  // 守住「真 0 不能当 unknown」的另一面：只有 ANSI、无内容的行也不许谎报命中
  const dir = fixtureDir();
  writeFileSync(join(dir, "agent.err.log"), `${colored}\n`, "utf8");
  const c = collectModule("agent", RUN_ID, moduleSources("agent", { dir }), { assumedOffsetMinutes: TZ });
  assert.equal(c.status, "ok");
  assert.equal(c.matched, 1, `带色行必须命中 1 条，实际 ${c.matched}`);
});

test("Agent 行带显式偏移量（`+08:00`）时必须按 offset 解析，不许落进兜底分支", () => {
  const line =
    `2026-11-26 10:05:48.046 +08:00 | INFO     | xihe_agent.main:lifespan:285 - ` +
    `[LIFECYCLE] service=agent event=chat_stream_started runId=${RUN_ID}`;
  const parsed = parseLogLine("agent", line, { assumedOffsetMinutes: TZ });
  assert.ok(parsed, "带偏移量的 agent 行必须被专用分支解析");
  // 反证：落进兜底分支时 level/logger 都是 null，且 zone 会被误标 assumed
  assert.equal(parsed.level, "INFO", `level 丢了说明落进兜底分支，实际 ${parsed.level}`);
  assert.equal(parsed.logger, "xihe_agent.main:lifespan:285");
  assert.equal(parsed.zone, "offset", `带显式偏移量不该是 assumed，实际 ${parsed.zone}`);
  assert.equal(parsed.keys.runId, RUN_ID);
  // 同一时刻用 assumed 偏移解释应得到同样的 ms（证明两种写法语义一致）
  const assumedSame = parseLogLine("agent", "2026-11-26 10:05:48.046", { assumedOffsetMinutes: TZ });
  assert.equal(parsed.ms, parseTimestamp("2026-11-26 10:05:48.046", TZ).ms);
  // 若把偏移量误当成本地时间，会差 8 小时
  assert.equal(parsed.ms - parseTimestamp("2026-11-26 10:05:48.046", TZ).ms, 0);
  assert.ok(parsed.ms !== null && assumedSame !== null);
});
