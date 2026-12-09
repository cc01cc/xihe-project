import test from "node:test";
import assert from "node:assert/strict";
import {
  existsSync,
  mkdtempSync,
  mkdirSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import {
  parseContract,
  runCli,
  checkW4,
  currentL2StageCommands,
  assertEvidenceHeadCurrent,
  readHeadState,
  HEAD_BINDING_KINDS,
  W3_HOST_STEPS,
  W3_REQUIRED_STEPS,
} from "../mvp-verify.mjs";
import {
  GATE_STAGES,
  HOST_STAGES,
  STAGE_COMMANDS,
  STAGE_ORDER,
} from "../../packages/xhkit/src/l2/stages.mts";

const IDS = ["A1", "A2", "A3", "A4", "A5", "W1", "W2", "W3", "W4", "W4'"];
const A2_CONTENT = "P1-RSI-20261122-3995b746\n";
const GOOD_RUN_LINE =
  "succeeded|scheduled|chain|1b9fb33a-1fb5-4d60-9f7f-cdb9d5f00d1a|14";
const FAKE_HEAD = "db7c7d56dffb59a06c9a0e67acd40113119bec31";
const W2_FACES = [
  "auth",
  "session-list",
  "chat",
  "to",
  "members",
  "settings",
  "approval",
  "run-status",
];

function w2Manifest(mode) {
  const faces = W2_FACES.map((face) => {
    if (mode === "missing-face" && face === "to") return null;
    return {
      face,
      status: mode === "face-fail" && face === "chat" ? "FAIL" : "PASS",
      shot1920: `shots/${face}-1920.png`,
      shot1366: `shots/${face}-1366.png`,
      assertion: `e2e/${face}.spec.ts`,
      assertionExit: 0,
    };
  }).filter(Boolean);
  return {
    a03Head: FAKE_HEAD,
    worktreeDirty: false,
    capturedAt: "2026-11-22T15:30:00.000Z",
    faces,
  };
}

// task-889：夹具必须照抄 runner 的产物形状，而不是自造。
// 旧 run-l2-stages.mjs 三处 steps.push 的实测键集 =
// name,exit,verdict,seconds,cached,command,log（**没有 key**）；
// 结果头含 headSource（opts.head ? "override" : "git"）。
// command 取 commandSummary 产物（非 shell spec = argv join " "），
// 由 currentL2StageCommands() 从 runner 源码现算，避免测试里硬编码命令。
const L2_COMMANDS = currentL2StageCommands();

function w3Step(name, exit, opts = {}) {
  const step = {
    name,
    exit,
    verdict: opts.verdict ?? (exit === 0 ? "PASS" : "FAIL"),
  };
  if (opts.verdict !== "NOT_RUN") {
    step.seconds = 10;
    step.log = `internal/A03-xihe/evidence/2026-11-22-l2-full/run6-${name}.log`;
  }
  if (opts.provenance !== false) {
    step.cached = opts.cached === true;
    step.command = opts.command ?? L2_COMMANDS?.get(name) ?? `fake ${name}`;
  }
  return step;
}

function w3Results(mode) {
  // legacy：run2–run12 的真实形状 —— 既无 headSource 也无 cached/command。
  if (mode === "legacy-no-provenance") {
    const legacy = (name, exit) => ({
      name,
      exit,
      verdict: exit === 0 ? "PASS" : "FAIL",
      seconds: 10,
      log: `internal/A03-xihe/evidence/2026-11-22-l2-full/run12-${name}.log`,
    });
    return {
      task: "task-743",
      run: 12,
      head: FAKE_HEAD,
      steps: [
        legacy("build", 0), legacy("test", 0), legacy("typecheck", 0), legacy("lint", 0),
        legacy("host-e2e", 0), legacy("host-approval", 0),
      ],
    };
  }
  // flags-only：headSource 正确、但步级 cached 缺失（不可证明来源）。
  if (mode === "missing-cached-flag") {
    const steps = [
      w3Step("build", 0), w3Step("test", 0), w3Step("typecheck", 0), w3Step("lint", 0),
      w3Step("host-e2e", 0), w3Step("host-approval", 0),
    ].map((step) => w3Step(step.name, step.exit, { provenance: false }));
    return { run: 13, head: FAKE_HEAD, headSource: "git", steps };
  }
  const pending = mode === "host-pending";
  const reusedGates =
    mode === "gates-cached" || mode === "all-cached" || mode === "cached-command-drift";
  const reusedHost = mode === "all-cached";
  const gate = (name) =>
    w3Step(name, 0, {
      cached: reusedGates,
      ...(mode === "cached-command-drift" && name === "lint"
        ? { command: "mise run lint --fix" }
        : {}),
    });
  const steps = [gate("build"), gate("test"), gate("typecheck"), gate("lint")];
  steps.push(
    pending
      ? { name: "host-e2e", exit: null, verdict: "NOT_RUN" }
      : w3Step("host-e2e", mode === "host-e2e-fail" ? 2 : 0, { cached: reusedHost }),
  );
  if (mode !== "missing-host-approval") {
    steps.push(
      pending
        ? { name: "host-approval", exit: null, verdict: "NOT_RUN" }
        : w3Step("host-approval", mode === "host-approval-fail" ? 2 : 0, {
            cached: reusedHost,
          }),
    );
  }
  if (mode === "lint-fail") steps[3] = w3Step("lint", 1);
  return {
    task: "task-743",
    run: 6,
    head: mode === "stale" ? "7906c70ab" : FAKE_HEAD,
    // override：runner 的 `--head <sha>` 反证钩子留下的痕迹（task-882 探针 C4）。
    headSource: mode === "head-override" ? "override" : "git",
    steps,
  };
}

function contractMarkdown(statuses = {}) {
  const effective = {
    A1: "PASS",
    A2: "PASS",
    A3: "PASS",
    A4: "PASS",
    A5: "PASS",
    W1: "UNMEASURED",
    W2: "UNMEASURED",
    W3: "IN_PROGRESS",
    W4: "SUPERSEDED",
    "W4'": "IN_PROGRESS",
    ...statuses,
  };
  const rows = IDS.map((id) => {
    if (id === "A5") {
      // 对齐真实合同：A5 的 evidence 路径写在“命令 / 期望值”列。
      return `| ${id} | 映射 | fixture | \`evidence/a5/\` | A03 fixture | fixture | ${effective[id]} |`;
    }
    // `W4'` 在文件系统上不能直接落成 `w4'/`；夹具目录与真实合同一致用 `w4-prime/`。
    const slug = id === "W4'" ? "w4-prime" : id.toLowerCase();
    const evidence = id.startsWith("W")
      ? `待建：\`evidence/${slug}/\``
      : `\`evidence/${slug}/\``;
    return `| ${id} | 映射 | fixture | fixture | ${evidence} | fixture | ${effective[id]} |`;
  });
  return [
    "# fixture contract",
    "",
    "## 2. 验收行",
    "",
    "| ID | 纲领映射 | 要证明什么 | 命令 / 期望值 | 证据 | Owner | 状态 |",
    "| --- | --- | --- | --- | --- | --- | --- |",
    ...rows,
    "",
    "## 3. 其它",
  ].join("\n");
}

function makeFixture(options = {}) {
  const root = mkdtempSync(join(tmpdir(), "xh-mvp-verify-"));
  const docs = join(root, "internal", "A03-xihe", "docs");
  const evidence = join(root, "internal", "A03-xihe", "evidence");
  mkdirSync(docs, { recursive: true });
  mkdirSync(evidence, { recursive: true });

  for (const id of IDS) {
    if (options.omit?.includes(id)) continue;
    const dir = join(evidence, id.toLowerCase());
    mkdirSync(dir, { recursive: true });
    writeFileSync(join(dir, "README.md"), `fixture ${id}\n`, "utf8");
    // task-1172：快照类行（A1/A4/A5）必须自带机器可读的 HEAD 绑定，否则只凭
    // 「目录非空」已不足以判 PASS。夹具照抄真盘应有的形状（head-binding.json）。
    if (id.startsWith("A")) {
      writeFileSync(
        join(dir, "head-binding.json"),
        JSON.stringify({ a03Head: options.aBindingHead ?? FAKE_HEAD, worktreeDirty: false }),
        "utf8",
      );
    }
  }

  if (!options.omit?.includes("A2")) {
    writeFileSync(
      join(evidence, "a2", "derived-artifact.md"),
      options.a2Content ?? A2_CONTENT,
      "utf8",
    );
  }

  if (!options.omit?.includes("W1")) {
    writeFileSync(
      join(evidence, "w1", "journey-result.json"),
      JSON.stringify({
        a03Head: options.w1Head === null ? undefined : (options.w1Head ?? FAKE_HEAD),
        worktreeDirty: false,
        failure: null,
        checks: [
          { name: "login reached workbench", pass: true },
          { name: "reply received", pass: true },
        ],
      }),
      "utf8",
    );
  }

  if (!options.omit?.includes("W3")) {
    writeFileSync(
      join(evidence, "w3", "run6-results.json"),
      JSON.stringify(w3Results(options.w3Mode ?? "host-pending")),
      "utf8",
    );
  }

  if (!options.omit?.includes("W2")) {
    const dir = join(evidence, "w2");
    const manifest = w2Manifest(options.w2Mode ?? "ok");
    writeFileSync(join(dir, "faces.json"), JSON.stringify(manifest), "utf8");
    mkdirSync(join(dir, "shots"), { recursive: true });
    for (const face of manifest.faces) {
      for (const shot of [face.shot1920, face.shot1366]) {
        if (options.w2Mode === "missing-shot" && face.face === "to" && shot === face.shot1366) continue;
        writeFileSync(join(dir, shot), "png\n", "utf8");
      }
    }
  }

  if (!options.omit?.includes("W4")) {
    const dir = join(evidence, "w4");
    mkdirSync(dir, { recursive: true });
    const manifest = {
      a03Head: options.w4Head ?? FAKE_HEAD,
      worktreeDirty: false,
      present: true,
      session: {
        present: true,
        by: "user",
        startedAt: "2026-11-27T10:00:00.000Z",
        endedAt: "2026-11-27T10:30:00.000Z",
        faces: W2_FACES.map((face) => ({ face, status: "reviewed" })),
      },
      reviewedFaces: W2_FACES,
      screenshots: W2_FACES.map((face) => ({
        face,
        path: `shots/${face}-user-review.png`,
        takenAt: "2026-11-27T10:15:00.000Z",
      })),
      issues: [],
    };
    writeFileSync(join(dir, "human-review.json"), JSON.stringify(manifest), "utf8");
    mkdirSync(join(dir, "shots"), { recursive: true });
    for (const face of W2_FACES) {
      writeFileSync(join(dir, "shots", `${face}-user-review.png`), "png\n", "utf8");
    }
  }

  if (!options.omit?.includes("W4'")) {
    const dir = join(evidence, "w4-prime");
    mkdirSync(dir, { recursive: true });
    const manifest = {
      a03Head: options.w4PrimeHead ?? FAKE_HEAD,
      worktreeDirty: false,
      reviewedBy: "lead",
      screenshots: W2_FACES.map((face) => ({
        face,
        path: `shots/${face}-agent-review.png`,
      })),
      faces: W2_FACES.map((face) => ({
        face,
        operation: `open ${face} → exercise primary action → observe result`,
        status: "pass",
      })),
      issues: [],
    };
    writeFileSync(join(dir, "human-review.json"), JSON.stringify(manifest), "utf8");
    mkdirSync(join(dir, "shots"), { recursive: true });
    for (const face of W2_FACES) {
      writeFileSync(join(dir, "shots", `${face}-agent-review.png`), "png\n", "utf8");
    }
  }

  const contractPath = join(docs, "xh-mvp-acceptance-contract-v1.md");
  writeFileSync(contractPath, contractMarkdown(options.statuses), "utf8");
  return { root, contractPath };
}

function fakePsql(options = {}) {
  return (sql) => {
    if (sql.includes("FROM chat_runs")) return options.runLine ?? GOOD_RUN_LINE;
    if (sql.includes("chat_run_provider_requests")) {
      return String(options.toolCount ?? 38);
    }
    throw new Error(`unexpected SQL: ${sql}`);
  };
}

function runJson(fixture, extraArgs = [], psqlOptions = {}, verifyOptions = {}) {
  let output = "";
  const result = runCli(
    [
      "--json",
      "--contract",
      fixture.contractPath,
      "--root",
      fixture.root,
      ...extraArgs,
    ],
    {
      psqlRunner: fakePsql(psqlOptions),
      headRunner: verifyOptions.headRunner ?? (() => `${FAKE_HEAD}\n`),
      // 漂移笔数由判定侧现算（git rev-list）。夹具注入固定值，避免单测依赖真仓历史。
      driftRunner: verifyOptions.driftRunner ?? (() => ({ total: 380, ui: 211 })),
      stdout: (text) => {
        output += text;
      },
      stderr: () => {},
    },
  );
  return { ...result, json: JSON.parse(output) };
}

test("解析合同 §2 表格：9 行、状态与证据路径", () => {
  const fixture = makeFixture();
  const parsed = parseContract(readFileSync(fixture.contractPath, "utf8"));
  assert.deepEqual(parsed.rows.map((row) => row.id), IDS);
  const a2 = parsed.rows.find((row) => row.id === "A2");
  assert.equal(a2.status, "PASS");
  assert.deepEqual(a2.evidencePaths, ["evidence/a2"]);
  const w3 = parsed.rows.find((row) => row.id === "W3");
  assert.equal(w3.status, "IN_PROGRESS");
  assert.deepEqual(w3.evidencePaths, ["evidence/w3"]);
  const a5 = parsed.rows.find((row) => row.id === "A5");
  assert.deepEqual(a5.evidencePaths, ["evidence/a5"]);
});

test("证据缺失：A 行 FAIL、W 行 UNMEASURED，整体 exit 1", () => {
  const fixture = makeFixture({ omit: ["A4", "W1"] });
  const { code, json } = runJson(fixture);
  assert.equal(code, 1);
  assert.equal(json.rows.find((row) => row.id === "A4").result, "FAIL");
  assert.equal(json.rows.find((row) => row.id === "W1").result, "UNMEASURED");
  assert.equal(json.rows.find((row) => row.id === "A1").result, "PASS");
});

test("A2 sha 不符：FAIL 且原因带实际 hash", () => {
  const fixture = makeFixture({ a2Content: "wrong artifact\n" });
  const { code, json } = runJson(fixture);
  assert.equal(code, 1);
  const a2 = json.rows.find((row) => row.id === "A2");
  assert.equal(a2.result, "FAIL");
  assert.match(a2.reason, /sha256 不符/);
});

test("--allow-in-progress 只放行 IN_PROGRESS", () => {
  const fixture = makeFixture({ statuses: { W1: "PASS", W2: "PASS" } });
  const strict = runJson(fixture);
  assert.equal(strict.code, 1);
  assert.equal(strict.json.rows.find((row) => row.id === "W3").result, "IN_PROGRESS");
  assert.equal(strict.json.rows.find((row) => row.id === "W3").blocking, true);

  const allowed = runJson(fixture, ["--allow-in-progress"]);
  assert.equal(allowed.code, 0);
  assert.equal(allowed.json.rows.find((row) => row.id === "W3").blocking, false);
  assert.equal(allowed.json.ok, true);

  const missingW3 = makeFixture({
    statuses: { W1: "PASS", W2: "PASS" },
    omit: ["W3"],
  });
  const stillRed = runJson(missingW3, ["--allow-in-progress"]);
  const w3 = stillRed.json.rows.find((row) => row.id === "W3");
  assert.equal(stillRed.code, 1);
  assert.equal(w3.result, "UNMEASURED");
  assert.equal(w3.blocking, true);
});

test("A3 tool_count 不符：注入 runner 返回 6 ⇒ FAIL", () => {
  const fixture = makeFixture({ statuses: { W1: "PASS", W2: "PASS" } });
  const { code, json } = runJson(fixture, [], { toolCount: 6 });
  assert.equal(code, 1);
  const a3 = json.rows.find((row) => row.id === "A3");
  assert.equal(a3.result, "FAIL");
  assert.match(a3.reason, /tool_count=6/);
});

test("W3：host 未跑记 IN_PROGRESS，host 全绿且同 HEAD 才 PASS", () => {
  const pending = makeFixture({ statuses: { W1: "PASS", W2: "PASS" } });
  const pendingRun = runJson(pending);
  assert.equal(pendingRun.json.rows.find((row) => row.id === "W3").result, "IN_PROGRESS");

  const green = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS", W4: "SUPERSEDED", "W4'": "PASS" },
    w3Mode: "all-pass",
  });
  const greenRun = runJson(green);
  assert.equal(greenRun.code, 0);
  assert.match(greenRun.json.rows.find((row) => row.id === "W3").reason, /四门 \+ host 全 exit 0/);
});

test("W3：host-approval 红不再判 PASS（六步全绿才 PASS）", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
    w3Mode: "host-approval-fail",
  });
  const { code, json } = runJson(fixture);
  const w3 = json.rows.find((row) => row.id === "W3");
  assert.equal(code, 1);
  assert.notEqual(w3.result, "PASS");
  assert.equal(w3.result, "IN_PROGRESS");
  assert.match(w3.reason, /host-approval=FAIL exit=2/);
});

test("W3：缺 host-approval 步记 UNMEASURED（不得判 PASS）", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
    w3Mode: "missing-host-approval",
  });
  const { json } = runJson(fixture);
  const w3 = json.rows.find((row) => row.id === "W3");
  assert.equal(w3.result, "UNMEASURED");
  assert.match(w3.reason, /缺步骤记录：host-approval/);
});

test("W3：host-e2e 红但 host-approval 绿仍记 IN_PROGRESS", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
    w3Mode: "host-e2e-fail",
  });
  const { json } = runJson(fixture);
  const w3 = json.rows.find((row) => row.id === "W3");
  assert.equal(w3.result, "IN_PROGRESS");
  assert.match(w3.reason, /host-e2e=FAIL exit=2/);
});

test("W3：步骤名单与命令来自 xhkit 单一阶段源，不再自持副本", () => {
  // 这是 task-1209 的回归判据：名单只能存在于 stages.mts。mvp-verify 的
  // 导出是投影；任何一侧新增/删除/改名都会在这里断掉。
  assert.deepEqual([...W3_REQUIRED_STEPS], [...GATE_STAGES]);
  assert.deepEqual([...W3_HOST_STEPS], [...HOST_STAGES]);
  assert.deepEqual([...STAGE_ORDER], [...GATE_STAGES, ...HOST_STAGES]);
  assert.deepEqual(
    Object.keys(STAGE_COMMANDS).sort(),
    [...STAGE_ORDER].sort(),
    "STAGE_COMMANDS 与 STAGE_ORDER 分叉",
  );
});

// ── task-889：步级 provenance（headSource / cached）必须被 W3 消费 ──────────────
const maybeTest = test;

function w3Row(fixture, extraArgs = []) {
  const { json } = runJson(fixture, extraArgs);
  return json.rows.find((row) => row.id === "W3");
}

test("W3：headSource=override 不得判 PASS（task-882 探针 C4）", () => {
  const row = w3Row(
    makeFixture({
      statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
      w3Mode: "head-override",
    }),
  );
  assert.notEqual(row.result, "PASS");
  assert.equal(row.result, "UNMEASURED");
  assert.match(row.reason, /非 git 实测/);
});

test("W3：headSource 字段缺失（run2–run12 真实形状）记 UNMEASURED", () => {
  const row = w3Row(
    makeFixture({
      statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
      w3Mode: "legacy-no-provenance",
    }),
  );
  assert.equal(row.result, "UNMEASURED");
  assert.match(row.reason, /未记录 headSource/);
});

test("W3：headSource 正确但步级 cached 缺失 ⇒ 不可证明来源，记 UNMEASURED", () => {
  const row = w3Row(
    makeFixture({
      statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
      w3Mode: "missing-cached-flag",
    }),
  );
  assert.equal(row.result, "UNMEASURED");
  assert.match(row.reason, /未记录 cached 来源/);
});

test("W3：host 步走缓存复用不得判 PASS（task-882 探针 C3）", () => {
  const row = w3Row(
    makeFixture({
      statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
      w3Mode: "all-cached",
    }),
  );
  assert.notEqual(row.result, "PASS");
  assert.equal(row.result, "UNMEASURED");
  assert.match(row.reason, /host 步走缓存复用（host-e2e\/host-approval）/);
});

maybeTest("W3：正例 headSource=git + 六步真跑 + 全绿 ⇒ 仍须 PASS（防空转过严）", () => {
  const row = w3Row(
    makeFixture({
      statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
      w3Mode: "all-pass",
    }),
  );
  assert.equal(row.result, "PASS");
  assert.match(row.reason, /head 来源 git 实测/);
  assert.doesNotMatch(row.reason, /复用步/);
});

maybeTest("W3：四门复用 + host 真跑 ⇒ 仍须 PASS 且 reason 点名复用步（RUNBOOK 合法优化）", () => {
  const row = w3Row(
    makeFixture({
      statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
      w3Mode: "gates-cached",
    }),
  );
  assert.equal(row.result, "PASS");
  assert.match(row.reason, /复用步 build\/test\/typecheck\/lint/);
});

maybeTest("W3：复用步命令摘要与现行配置不一致 ⇒ IN_PROGRESS（缓存来自别的命令）", () => {
  const row = w3Row(
    makeFixture({
      statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
      w3Mode: "cached-command-drift",
    }),
  );
  assert.notEqual(row.result, "PASS");
  assert.equal(row.result, "IN_PROGRESS");
  assert.match(row.reason, /命令摘要与现行配置不一致/);
  assert.match(row.reason, /lint/);
});

maybeTest("currentL2StageCommands：六步齐全且与 commandSummary 同形", () => {
  const commands = currentL2StageCommands();
  assert.ok(commands, "读不到 STAGE_COMMANDS");
  assert.equal(commands.size, STAGE_ORDER.length);
  for (const name of STAGE_ORDER) {
    const value = commands.get(name);
    assert.ok(value, `STAGE_COMMANDS 缺 ${name}`);
    assert.equal(value, STAGE_COMMANDS[name].join(" "), `${name} 命令摘要分叉`);
    // commandSummary 的产物是单空格连接的 argv：不得残留引号/逗号/换行
    assert.doesNotMatch(value, /["',\n]/);
    assert.match(value, /^mise run /);
  }
});

test("W3：判定器只认 check-dev-i18n-drift 新落点，且仍消费 step provenance", () => {
  const verifierSource = readFileSync(
    fileURLToPath(new URL("../mvp-verify.mjs", import.meta.url)),
    "utf8",
  );
  // 只禁「读取历史实现」的代码路径，不禁注释里说明旧脚本已退役：
  // 正则按 git show / 历史路径常量定向，避免文本散文误伤。
  assert.doesNotMatch(verifierSource, /execFileSync\([\s\S]{0,200}"show"/);
  assert.doesNotMatch(verifierSource, /L2_STAGE_SOURCE_PATH/);
  assert.doesNotMatch(verifierSource, /adcd7edc4/);
  assert.match(
    verifierSource,
    /packages\/xhkit\/src\/l2\/stages\.mts/,
    "mvp-verify 必须直连 xhkit 单一阶段源",
  );
  // 判定器侧的读取必须落在 checkW3 函数体内，写在别处不算数。
  const checkW3Body = /function checkW3\([\s\S]*?\n\}/.exec(verifierSource);
  assert.ok(checkW3Body, "mvp-verify.mjs 未找到 checkW3 函数体");
  const body = checkW3Body[0];
  assert.match(body, /data\.headSource\b/, "checkW3 未读取 headSource");
  assert.match(body, /\.cached\b/, "checkW3 未读取 cached");
});

test("W3：HEAD 漂移记 IN_PROGRESS，非 host 步失败记 FAIL", () => {
  const stale = makeFixture({ statuses: { W1: "PASS", W2: "PASS", W3: "PASS" }, w3Mode: "stale" });
  const staleRun = runJson(stale);
  const staleW3 = staleRun.json.rows.find((row) => row.id === "W3");
  assert.equal(staleW3.result, "IN_PROGRESS");
  assert.match(staleW3.reason, /证据过期/);

  const lintFail = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
    w3Mode: "lint-fail",
  });
  const lintRun = runJson(lintFail);
  const lintW3 = lintRun.json.rows.find((row) => row.id === "W3");
  assert.equal(lintW3.result, "FAIL");
  assert.match(lintW3.reason, /lint=exit1/);
});

test("W1：journey 有失败 check 即 FAIL", () => {
  const fixture = makeFixture({ statuses: { W1: "PASS", W2: "PASS" } });
  writeFileSync(
    join(fixture.root, "internal", "A03-xihe", "evidence", "w1", "journey-result.json"),
    JSON.stringify({ failure: null, checks: [{ name: "reply received", pass: false }] }),
    "utf8",
  );
  const { json } = runJson(fixture);
  const w1 = json.rows.find((row) => row.id === "W1");
  assert.equal(w1.result, "FAIL");
  assert.match(w1.reason, /1\/1 checks 未通过/);
});

test("W2：缺面清单 UNMEASURED，面状态 FAIL 记 FAIL", () => {
  const ok = makeFixture({ statuses: { W1: "PASS", W2: "PASS", W3: "PASS" }, w3Mode: "all-pass" });
  const okRun = runJson(ok);
  assert.equal(okRun.json.rows.find((row) => row.id === "W2").result, "PASS");

  const missingFace = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
    w3Mode: "all-pass",
    w2Mode: "missing-face",
  });
  const missingRun = runJson(missingFace);
  const missingW2 = missingRun.json.rows.find((row) => row.id === "W2");
  assert.equal(missingW2.result, "UNMEASURED");
  assert.match(missingW2.reason, /缺核心面：to/);

  const faceFail = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
    w3Mode: "all-pass",
    w2Mode: "face-fail",
  });
  const failRun = runJson(faceFail);
  const failW2 = failRun.json.rows.find((row) => row.id === "W2");
  assert.equal(failW2.result, "FAIL");
  assert.match(failW2.reason, /chat=FAIL/);
});

test("W2：面自称 PASS 但截图缺失 ⇒ 记 FAIL（不算 UNMEASURED）", () => {
  const missingShot = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS" },
    w3Mode: "all-pass",
    w2Mode: "missing-shot",
  });
  const { json } = runJson(missingShot);
  const w2 = json.rows.find((row) => row.id === "W2");
  assert.equal(w2.result, "FAIL");
  assert.match(w2.reason, /to:缺 shots\/to-1366\.png/);
});

// ── task-1172：合同 §0-1「任一行必须绑定 HEAD」的统一判据 ────────────────────────
// 前例（task-887）：同一文件里 W3 曾因「只校验证据形状、不校验归属」被判假绿。
// 本组用例按同一做法交付：夹具探针 + 反证，覆盖「缺失 / 陈旧 / 读不出 HEAD / 形态未登记」。

test("task-1172 ③ W1 缺 a03Head ⇒ UNMEASURED（不得因 checks 全过判 PASS）", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS" },
    w1Head: null,
  });
  const { json } = runJson(fixture);
  const w1 = json.rows.find((row) => row.id === "W1");
  assert.equal(w1.result, "UNMEASURED");
  assert.match(w1.reason, /未绑定 HEAD：缺 a03Head/);
  // 前缀保留了「checks 全过」这一事实（便于指路），但结果必须是 UNMEASURED 而不是 PASS。
  assert.match(w1.reason, /2\/2 checks 通过/);
});

test("task-1172 ④ 读不出当前 HEAD ⇒ UNMEASURED 且 exit≠0（与漂移可区分）", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS", W4: "SUPERSEDED", "W4'": "PASS" },
    w3Mode: "all-pass",
  });
  const { code, json } = runJson(fixture, [], {}, {
    headRunner: () => {
      throw new Error("git not available");
    },
  });
  assert.equal(code, 1);
  for (const id of ["A1", "A4", "A5", "W1", "W2", "W3"]) {
    const row = json.rows.find((item) => item.id === id);
    assert.equal(row.result, "UNMEASURED", `${id} 应 UNMEASURED，实际 ${row.result}`);
    assert.match(row.reason, /读不出 A03 当前 HEAD/);
    assert.doesNotMatch(row.reason, /证据过期/);
  }
});

test("task-1172 ① A1/A4/A5 无机器可读绑定 ⇒ UNMEASURED（不再凭目录非空 PASS）", () => {
  const fixture = makeFixture({ statuses: { W1: "PASS", W2: "PASS" } });
  rmSync(join(fixture.root, "internal", "A03-xihe", "evidence", "a4", "head-binding.json"));
  const { json } = runJson(fixture);
  const a4 = json.rows.find((row) => row.id === "A4");
  assert.equal(a4.result, "UNMEASURED");
  assert.match(a4.reason, /未绑定 HEAD/);
  assert.equal(json.rows.find((row) => row.id === "A1").result, "PASS");
});

test("task-1172 ② A 行绑定合法但陈旧 ⇒ IN_PROGRESS 且点名漂移笔数", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS" },
    aBindingHead: "787c2b835930a5f2f6eff3640f0e9e8e7a372cc9",
  });
  const { json } = runJson(fixture);
  for (const id of ["A1", "A4", "A5"]) {
    const row = json.rows.find((item) => item.id === id);
    assert.equal(row.result, "IN_PROGRESS", `${id} 实际 ${row.result}`);
    assert.match(row.reason, /证据HEAD=787c2b83/);
    assert.match(row.reason, /漂移=380 笔（ui=211）/);
    assert.match(row.reason, /证据过期/);
  }
});

test("task-1172 W2 绑定与现行 HEAD 一致 ⇒ PASS（收严后仍可绿）", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS", W4: "SUPERSEDED", "W4'": "PASS" },
    w3Mode: "all-pass",
  });
  const { code, json } = runJson(fixture);
  assert.equal(code, 0);
  const w2 = json.rows.find((row) => row.id === "W2");
  assert.equal(w2.result, "PASS");
  assert.match(w2.reason, /现行HEAD一致/);
});

test("task-1172 判据本身：未登记绑定形态 ⇒ UNBOUND；缺字段 ⇒ UNBOUND", () => {
  const unregistered = assertEvidenceHeadCurrent({
    rowId: "Z9",
    kind: undefined,
    capturedHead: "aaaaaaaa",
    currentHead: "bbbbbbbb",
  });
  assert.equal(unregistered.verdict, "UNBOUND");

  const missing = assertEvidenceHeadCurrent({
    rowId: "A1",
    kind: "snapshot",
    capturedHead: "",
    currentHead: "bbbbbbbb",
  });
  assert.equal(missing.verdict, "UNBOUND");
  assert.match(missing.reason, /a03Head/);
});

test("task-1172 每个合同行都登记了绑定形态（防新增行漏判）", () => {
  assert.deepEqual(Object.keys(HEAD_BINDING_KINDS).sort(), [...IDS].sort());
  for (const id of IDS) {
    assert.ok(
      ["snapshot", "content", "live"].includes(HEAD_BINDING_KINDS[id]),
      `${id} 绑定形态非法：${HEAD_BINDING_KINDS[id]}`,
    );
  }
});

test("task-1172 readHeadState：非法输出不得当成干净 HEAD", () => {
  assert.equal(readHeadState(() => "").head, null);
  assert.equal(readHeadState(() => "not-a-sha").head, null);
  assert.equal(readHeadState(() => FAKE_HEAD).head, FAKE_HEAD);
  assert.match(
    readHeadState(() => {
      throw new Error("boom");
    }).error,
    /boom/,
  );
});

// ── task-1342：旧 W4 人机协同（用户在场 + 逐面看过 + 问题去向 + HEAD 绑定）
//    v1.9 已由 W4' 取代；下列用例保留旧 W4 的内容判据，防止 `checkW4` 退化。

test("W4 四条齐全 ⇒ PASS", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS", W4: "SUPERSEDED", "W4'": "PASS" },
    w3Mode: "all-pass",
  });
  const { code, json } = runJson(fixture);
  const w4 = json.rows.find((row) => row.id === "W4'");
  assert.equal(code, 0);
  assert.equal(w4.result, "PASS");
  assert.match(w4.reason, /8 个核心面真实截图/);
});

test("W4 缺用户在场会话记录 ⇒ FAIL", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS", W4: "SUPERSEDED", "W4'": "PASS" },
    w3Mode: "all-pass",
  });
  const manifestPath = join(fixture.root, "internal", "A03-xihe", "evidence", "w4-prime", "human-review.json");
  const manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
  manifest.faces[0].operation = "";
  writeFileSync(manifestPath, JSON.stringify(manifest), "utf8");
  const { code, json } = runJson(fixture);
  const w4 = json.rows.find((row) => row.id === "W4'");
  assert.equal(code, 1);
  assert.equal(w4.result, "FAIL");
  assert.match(w4.reason, /走查记录不足|真实截图不足/);
});

test("W4 有问题未处置 ⇒ FAIL", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS", W4: "SUPERSEDED", "W4'": "PASS" },
    w3Mode: "all-pass",
  });
  const manifestPath = join(fixture.root, "internal", "A03-xihe", "evidence", "w4-prime", "human-review.json");
  const manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
  manifest.issues = [{ id: "w4-finding-1", face: "chat", disposition: {} }];
  writeFileSync(manifestPath, JSON.stringify(manifest), "utf8");
  const { code, json } = runJson(fixture);
  const w4 = json.rows.find((row) => row.id === "W4'");
  assert.equal(code, 1);
  assert.equal(w4.result, "FAIL");
  assert.match(w4.reason, /发现问题未处置/);
});

test("W4 HEAD 不一致 ⇒ IN_PROGRESS（不是 FAIL）", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS", W4: "SUPERSEDED", "W4'": "PASS" },
    w3Mode: "all-pass",
    w4PrimeHead: "787c2b835930a5f2f6eff3640f0e9e8e7a372cc9",
  });
  const { code, json } = runJson(fixture, ["--allow-in-progress"]);
  const w4 = json.rows.find((row) => row.id === "W4'");
  assert.equal(code, 0);
  assert.equal(w4.result, "IN_PROGRESS");
  assert.notEqual(w4.result, "FAIL");
  assert.match(w4.reason, /证据过期/);
  assert.equal(w4.blocking, false);
});

test("W4 尚未留痕 ⇒ 默认 IN_PROGRESS（不是 FAIL/PASS）", () => {
  const fixture = makeFixture({ omit: ["W4'"] });
  const { json } = runJson(fixture);
  const w4 = json.rows.find((row) => row.id === "W4'");
  assert.equal(w4.result, "IN_PROGRESS");
  assert.match(w4.reason, /W4' 尚未留痕/);
});

test("W4 截图不在用户在场窗口 ⇒ FAIL", () => {
  const fixture = makeFixture({
    statuses: { W1: "PASS", W2: "PASS", W3: "PASS", W4: "SUPERSEDED", "W4'": "PASS" },
    w3Mode: "all-pass",
  });
  const manifestPath = join(fixture.root, "internal", "A03-xihe", "evidence", "w4", "human-review.json");
  const manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
  manifest.screenshots[0].takenAt = "2026-11-27T09:00:00.000Z";
  writeFileSync(manifestPath, JSON.stringify(manifest), "utf8");
  const row = { id: "W4", status: "PASS", evidencePaths: ["evidence/w4"] };
  const check = checkW4(
    row,
    fixture.root,
    { head: FAKE_HEAD },
    () => ({ total: 0, ui: 0 }),
  );
  assert.equal(check.result, "FAIL");
  assert.match(check.reason, /截图时间不在用户在场窗口/);
});

test("A1–W4' 十行都进判定链：每行都有明确 result 与 reason（不静默丢行）", () => {
  const fixture = makeFixture({
    statuses: {
      W1: "PASS",
      W2: "PASS",
      W3: "PASS",
      W4: "SUPERSEDED",
      "W4'": "PASS",
    },
    w3Mode: "all-pass",
  });
  const { json } = runJson(fixture);
  const ids = json.rows.map((row) => row.id);
  assert.deepEqual(ids, ["A1", "A2", "A3", "A4", "A5", "W1", "W2", "W3", "W4", "W4'"]);
  for (const row of json.rows) {
    assert.ok(["PASS", "FAIL", "UNMEASURED", "IN_PROGRESS"].includes(row.result), row.id);
    assert.ok(row.reason && row.reason.length > 0, `${row.id} 缺 reason`);
  }
});
