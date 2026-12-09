import test from "node:test";
import assert from "node:assert/strict";
import { createHash } from "node:crypto";
import {
  existsSync,
  mkdirSync,
  mkdtempSync,
  readFileSync,
  rmSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { fileURLToPath } from "node:url";
import {
  HEAD_BINDING_KINDS,
  REQUIRED_DIMENSION_IDS,
  REQUIRED_GATE_IDS,
  REQUIRED_IDS,
  checkW5,
  findLatestDateEvidence,
  loadMilestoneState,
  parseMilestoneFrontmatter,
  parseContract,
  readHeadState,
  readWorktreeState,
  runCli,
  currentL2StageCommands,
  formatText,
  W3_HOST_STEPS,
  W3_REQUIRED_STEPS,
} from "../mvp-verify.mjs";
import {
  GATE_STAGES,
  HOST_STAGES,
  STAGE_COMMANDS,
  STAGE_ORDER,
} from "../../packages/xhkit/src/l2/stages.mts";

const IDS = REQUIRED_IDS;
const FAKE_HEAD = "db7c7d56dffb59a06c9a0e67acd40113119bec31";
const OTHER_HEAD = "787c2b835930a5f2f6eff3640f0e9e8e7a372cc9";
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
const DATE_DIR = "2026-12-09";

const L2_COMMANDS = currentL2StageCommands();

function w3Step(name, exit, opts = {}) {
  const step = { name, exit, verdict: opts.verdict ?? (exit === 0 ? "PASS" : "FAIL") };
  if (opts.verdict !== "NOT_RUN") {
    step.seconds = 10;
    step.log = `internal/A03-xihe/evidence/${DATE_DIR}-w3-keypath/run6-${name}.log`;
  }
  if (opts.provenance !== false) {
    step.cached = opts.cached === true;
    step.command = opts.command ?? L2_COMMANDS?.get(name) ?? `fake ${name}`;
  }
  return step;
}

function w3Results(mode = "all-pass") {
  const pending = mode === "host-pending";
  const reusedGates = mode === "gates-cached" || mode === "cached-command-drift";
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
      : w3Step("host-e2e", mode === "host-e2e-fail" ? 2 : 0),
  );
  steps.push(
    pending
      ? { name: "host-approval", exit: null, verdict: "NOT_RUN" }
      : w3Step("host-approval", mode === "host-approval-fail" ? 2 : 0),
  );
  return {
    task: "task-2168",
    run: 6,
    head: mode === "stale" ? OTHER_HEAD : FAKE_HEAD,
    headSource: mode === "head-override" ? "override" : "git",
    steps,
  };
}

function w2Manifest(mode = "ok") {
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
  return { a03Head: FAKE_HEAD, worktreeDirty: false, capturedAt: "2026-12-09T02:00:00.000Z", faces };
}

function w4Manifest(options = {}) {
  return {
    a03Head: options.head ?? FAKE_HEAD,
    worktreeDirty: options.dirty ?? false,
    executor: "acceptance lane",
    faces: W2_FACES.map((face) => ({ face, steps: `exercise ${face}`, status: "PASS" })),
    screenshots: W2_FACES.map((face) => ({ face, path: `shots/${face}.png` })),
    realRun: {
      runId: "16660125-a6b2-4ae0-be99-007078517300",
      provider: "deepseek",
      model: "deepseek-chat",
      assistantText: "real reply",
      terminalStatus: "succeeded",
    },
    issues: options.issues ?? [],
  };
}

function frontmatter(fields) {
  return ["---", ...Object.entries(fields).map(([key, value]) => `${key}: ${value}`), "---", ""].join(
    "\n",
  );
}

function milestoneMarkdown(status = "pending") {
  return (
    frontmatter({
      id: "MVP",
      record_type: "milestone",
      name: "XH MVP",
      status,
      owner: "lead",
      gates: "[M0, M1, M2, M3, M4]",
      acceptance_dimensions: "[W1, W2, W3, W4, W5]",
    }) +
    [
      "# XH MVP",
      "",
      "## 证据",
      "",
      `- \`internal/A03-xihe/evidence/${DATE_DIR}-w3-keypath/\``,
      "",
    ].join("\n")
  );
}

function gateMarkdown(id, status, dependsOn, evidencePath) {
  return (
    frontmatter({
      id,
      record_type: "gate",
      milestone: "MVP",
      name: `${id} gate`,
      status,
      owner: "lead",
      depends_on: `[${dependsOn.join(", ")}]`,
    }) +
    [`# ${id}`, "", "## 证据", "", evidencePath ? `- \`${evidencePath}\`` : "", ""].join("\n")
  );
}

function makeFixture(options = {}) {
  const root = mkdtempSync(join(tmpdir(), "xh-mvp-verify-"));
  const base = join(root, "internal", "A03-xihe");
  const milestones = join(base, "milestones");
  const evidence = join(base, "evidence");
  mkdirSync(milestones, { recursive: true });
  mkdirSync(evidence, { recursive: true });
  writeFileSync(join(base, "mvp-scope.yaml"), "scope: fixture\n", "utf8");

  const gateStatus = {
    M0: options.m0Status ?? "passed",
    M1: options.m1Status ?? "passed",
    M2: options.m2Status ?? "passed",
    M3: options.m3Status ?? "passed",
    M4: options.m4Status ?? "passed",
  };
  const gates = [
    ["M0", [], null],
    ["M1", ["M0"], `internal/A03-xihe/evidence/${DATE_DIR}-w3-keypath/`],
    ["M2", ["M1"], `internal/A03-xihe/evidence/${DATE_DIR}-w3-keypath/`],
    ["M3", ["M2"], `internal/A03-xihe/evidence/${DATE_DIR}-w5-human-accept/`],
    ["M4", ["M3"], `internal/A03-xihe/evidence/${DATE_DIR}-mvp-release/`],
  ];
  for (const [id, dependsOn, evidencePath] of gates) {
    writeFileSync(
      join(milestones, `${id}.md`),
      gateMarkdown(id, gateStatus[id], dependsOn, evidencePath),
      "utf8",
    );
  }
  writeFileSync(join(milestones, "MVP.md"), milestoneMarkdown(options.mvpStatus ?? "pending"), "utf8");
  writeFileSync(
    join(milestones, "index.json"),
    `${JSON.stringify(
      {
        schema: "xh-mvp-milestone-index-v2",
        generated_by: "onekit a03 milestones rebuild-index",
        milestone: {
          id: "MVP",
          name: "XH MVP",
          status: options.mvpStatus ?? "pending",
          owner: "lead",
          gates: ["M0", "M1", "M2", "M3", "M4"],
          acceptance_dimensions: ["W1", "W2", "W3", "W4", "W5"],
          path: "internal/A03-xihe/milestones/MVP.md",
        },
        gates: gates.map(([id, dependsOn]) => ({
          id,
          name: `${id} gate`,
          status: gateStatus[id],
          owner: "lead",
          depends_on: dependsOn,
          path: `internal/A03-xihe/milestones/${id}.md`,
        })),
      },
      null,
      2,
    )}\n`,
    "utf8",
  );

  if (!options.omit?.includes("W1")) {
    const dir = join(evidence, `${DATE_DIR}-w1-journey`);
    mkdirSync(dir, { recursive: true });
    writeFileSync(
      join(dir, "journey-result.json"),
      JSON.stringify({
        a03Head: options.w1Head ?? FAKE_HEAD,
        worktreeDirty: options.w1Dirty ?? false,
        failure: null,
        checks: [{ name: "login reached workbench", pass: true }],
      }),
      "utf8",
    );
  }

  if (!options.omit?.includes("W2")) {
    const dir = join(evidence, `${DATE_DIR}-w2-core`);
    mkdirSync(join(dir, "shots"), { recursive: true });
    const manifest = w2Manifest(options.w2Mode);
    writeFileSync(join(dir, "faces.json"), JSON.stringify(manifest), "utf8");
    for (const face of manifest.faces) {
      for (const shot of [face.shot1920, face.shot1366]) {
        if (options.w2Mode === "missing-shot" && face.face === "to" && shot === face.shot1366) continue;
        writeFileSync(join(dir, shot), "png\n", "utf8");
      }
    }
  }

  if (!options.omit?.includes("W3")) {
    const dir = join(evidence, `${DATE_DIR}-w3-keypath`);
    mkdirSync(dir, { recursive: true });
    writeFileSync(join(dir, "run6-results.json"), JSON.stringify(w3Results(options.w3Mode)), "utf8");
  }

  if (!options.omit?.includes("W4")) {
    const dir = join(evidence, `${DATE_DIR}-w4-agent-runtime`);
    mkdirSync(join(dir, "shots"), { recursive: true });
    const manifest = w4Manifest({ dirty: options.w4Dirty, head: options.w4Head, issues: options.w4Issues });
    writeFileSync(join(dir, "human-review.json"), JSON.stringify(manifest), "utf8");
    for (const face of W2_FACES) writeFileSync(join(dir, "shots", `${face}.png`), "png\n", "utf8");
  }

  if (!options.omit?.includes("W5")) {
    const dir = join(evidence, `${DATE_DIR}-w5-human-accept`);
    mkdirSync(dir, { recursive: true });
    const w4Path = join(evidence, `${DATE_DIR}-w4-agent-runtime`, "human-review.json");
    const sha256 = options.w5Sha ?? createHash("sha256").update(readFileSync(w4Path)).digest("hex");
    writeFileSync(
      join(dir, "human-review.json"),
      JSON.stringify({
        a03Head: options.w5Head ?? FAKE_HEAD,
        worktreeDirty: false,
        present: true,
        session: {
          present: true,
          startedAt: "2026-12-09T03:00:00.000Z",
          endedAt: "2026-12-09T03:20:00.000Z",
        },
        reviewedFaces: W2_FACES,
        w4Evidence: {
          path: `internal/A03-xihe/evidence/${DATE_DIR}-w4-agent-runtime/human-review.json`,
          sha256,
        },
        issues: [],
      }),
      "utf8",
    );
  }

  for (const dirName of [`${DATE_DIR}-w5-human-accept`, `${DATE_DIR}-mvp-release`]) {
    const dir = join(evidence, dirName);
    if (!existsSync(dir)) mkdirSync(dir, { recursive: true });
    if (!existsSync(join(dir, "README.md"))) writeFileSync(join(dir, "README.md"), "fixture\n", "utf8");
  }

  return { root, milestones };
}

function runJson(fixture, extraArgs = [], verifyOptions = {}) {
  let output = "";
  const result = runCli(["--json", "--root", fixture.root, ...extraArgs], {
    headRunner: verifyOptions.headRunner ?? (() => `${FAKE_HEAD}\n`),
    driftRunner: verifyOptions.driftRunner ?? (() => ({ total: 380, ui: 211 })),
    worktreeRunner: verifyOptions.worktreeRunner ?? (() => ""),
    coverageRunner:
      verifyOptions.coverageRunner ??
      (() => ({ bookCount: { count: 1, total: 1, percent: 100 }, missingOnEn: [] })),
    stdout: (text) => {
      output += text;
    },
    stderr: () => {},
  });
  return { ...result, json: JSON.parse(output) };
}

function rowById(json, id) {
  return json.rows.find((row) => row.id === id);
}

test("milestones 索引与 frontmatter：唯一 MVP + M0-M4 + W1-W5", () => {
  const fixture = makeFixture();
  const parsed = parseMilestoneFrontmatter(readFileSync(join(fixture.milestones, "MVP.md"), "utf8"));
  assert.equal(parsed.id, "MVP");
  assert.equal(parsed.record_type, "milestone");
  assert.deepEqual(parsed.gates, ["M0", "M1", "M2", "M3", "M4"]);
  assert.deepEqual(parsed.acceptance_dimensions, ["W1", "W2", "W3", "W4", "W5"]);
  assert.deepEqual(Object.keys(HEAD_BINDING_KINDS).sort(), [...REQUIRED_DIMENSION_IDS].sort());
});

test("生产 milestones 目录：index.json 与 frontmatter 可被同一解析器消费", () => {
  const oneRoot = fileURLToPath(new URL("../../..", import.meta.url));
  const state = loadMilestoneState(oneRoot);
  assert.equal(state.milestone.id, "MVP");
  assert.deepEqual(state.gates.map((gate) => gate.id), [...REQUIRED_GATE_IDS]);
  assert.deepEqual(state.milestone.acceptance_dimensions, [...REQUIRED_DIMENSION_IDS]);
});

test("旧合同解析器仍可供 webui-face-audit 使用（不在 verifier 判定链里）", () => {
  const parsed = parseContract(
    [
      "# fixture",
      "",
      "## 2. 验收行",
      "",
      "| ID | 证据 | 状态 |",
      "| --- | --- | --- |",
      "| W2 | `evidence/w2/` | PASS |",
      "",
    ].join("\n"),
  );
  assert.deepEqual(parsed.rows.map((row) => row.id), ["W2"]);
  assert.deepEqual(parsed.rows[0].evidencePaths, ["internal/A03-xihe/evidence/w2"]);
});

test("缺证据 = UNMEASURED，不是崩溃", () => {
  const fixture = makeFixture({ omit: ["W2", "W3", "W5"] });
  const { code, json } = runJson(fixture);
  assert.equal(code, 1);
  for (const id of ["W2", "W3", "W5"]) {
    assert.equal(rowById(json, id).result, "UNMEASURED", `${id} 实际 ${rowById(json, id).result}`);
  }
});

test("dirty tree 不得判 PASS：证据 PASS 也降级", () => {
  const fixture = makeFixture();
  const { code, json } = runJson(fixture, [], {
    worktreeRunner: () => " M packages/ui/src/app.vue\n?? packages/ui/e2e/x.spec.ts\n",
  });
  assert.equal(code, 1);
  assert.equal(json.worktree.clean, false);
  for (const id of ["M1", "M2", "M3", "M4", "W1", "W2", "W3", "W4", "W5"]) {
    const row = rowById(json, id);
    assert.notEqual(row.result, "PASS", `${id} 在 dirty tree 下不得 PASS`);
    assert.match(row.reason, /dirty/);
  }
});

test("退役 id 不在输出里：A1-A5 / W4' / M5 都不出现", () => {
  const { json } = runJson(makeFixture());
  const ids = json.rows.map((row) => row.id);
  assert.deepEqual(ids, ["MVP", "M0", "M1", "M2", "M3", "M4", "W1", "W2", "W3", "W4", "W5"]);
  for (const retired of ["A1", "A2", "A3", "A4", "A5", "W4'"]) {
    assert.ok(!ids.includes(retired), `退役 ${retired} 仍出现`);
  }
});

test("milestone 全 passed 才 PASS；任一 gate 未 passed 都 IN_PROGRESS", () => {
  const green = makeFixture({ mvpStatus: "passed" });
  const greenRun = runJson(green);
  assert.equal(greenRun.code, 0);
  assert.equal(greenRun.json.ok, true);
  for (const id of IDS) assert.equal(rowById(greenRun.json, id).result, "PASS", id);

  const pendingGate = makeFixture({ mvpStatus: "pending", m2Status: "pending" });
  const pendingRun = runJson(pendingGate);
  assert.equal(pendingRun.code, 1);
  assert.equal(rowById(pendingRun.json, "MVP").result, "IN_PROGRESS");
  assert.equal(rowById(pendingRun.json, "M2").result, "IN_PROGRESS");
  assert.equal(rowById(pendingRun.json, "M3").result, "IN_PROGRESS");
});

test("W3 六步全绿才 PASS；host 未跑 = IN_PROGRESS，host 红 = IN_PROGRESS", () => {
  const pending = makeFixture({ mvpStatus: "passed", w3Mode: "host-pending" });
  assert.equal(rowById(runJson(pending).json, "W3").result, "IN_PROGRESS");

  const hostFail = makeFixture({ mvpStatus: "passed", w3Mode: "host-e2e-fail" });
  const { json } = runJson(hostFail);
  assert.equal(rowById(json, "W3").result, "IN_PROGRESS");
  assert.match(rowById(json, "W3").reason, /host-e2e=FAIL exit=2/);
});

test("W3 provenance：headSource=override / 四门复用都不得 PASS", () => {
  const override = makeFixture({ mvpStatus: "passed", w3Mode: "head-override" });
  const overrideRun = runJson(override);
  assert.equal(rowById(overrideRun.json, "W3").result, "UNMEASURED");
  assert.match(rowById(overrideRun.json, "W3").reason, /非 git 实测/);

  const cached = makeFixture({ mvpStatus: "passed", w3Mode: "gates-cached" });
  const cachedRun = runJson(cached);
  assert.equal(rowById(cachedRun.json, "W3").result, "PASS");
  assert.match(rowById(cachedRun.json, "W3").reason, /复用步/);
});

test("W2：缺 faces.json = UNMEASURED；缺面 = UNMEASURED；面 FAIL = FAIL", () => {
  const noManifest = makeFixture({ mvpStatus: "passed", omit: ["W2"] });
  assert.equal(rowById(runJson(noManifest).json, "W2").result, "UNMEASURED");

  const missingFace = makeFixture({ mvpStatus: "passed", w2Mode: "missing-face" });
  const missingRun = runJson(missingFace);
  assert.equal(rowById(missingRun.json, "W2").result, "UNMEASURED");
  assert.match(rowById(missingRun.json, "W2").reason, /缺核心面：to/);

  const faceFail = makeFixture({ mvpStatus: "passed", w2Mode: "face-fail" });
  assert.equal(rowById(runJson(faceFail).json, "W2").result, "FAIL");
});

test("W4：8 面 + 真实 run + clean HEAD 才 PASS；dirty / 缺 run / 问题无去向都不得 PASS", () => {
  const dirty = makeFixture({ mvpStatus: "passed", w4Dirty: true });
  assert.equal(rowById(runJson(dirty).json, "W4").result, "IN_PROGRESS");

  const noRun = makeFixture({ mvpStatus: "passed" });
  const manifestPath = join(
    noRun.root,
    "internal",
    "A03-xihe",
    "evidence",
    `${DATE_DIR}-w4-agent-runtime`,
    "human-review.json",
  );
  const manifest = JSON.parse(readFileSync(manifestPath, "utf8"));
  manifest.realRun = {};
  writeFileSync(manifestPath, JSON.stringify(manifest), "utf8");
  assert.equal(rowById(runJson(noRun).json, "W4").result, "FAIL");

  const badIssue = makeFixture({ mvpStatus: "passed", w4Issues: [{ id: "w4-1", disposition: {} }] });
  assert.equal(rowById(runJson(badIssue).json, "W4").result, "FAIL");
});

test("W5：引用同一 HEAD + SHA-256 才 PASS；缺签字 / 错 SHA / 错 HEAD 都不得 PASS", () => {
  const green = makeFixture({ mvpStatus: "passed" });
  assert.equal(rowById(runJson(green).json, "W5").result, "PASS");

  const noW5 = makeFixture({ mvpStatus: "passed", omit: ["W5"] });
  assert.equal(rowById(runJson(noW5).json, "W5").result, "UNMEASURED");

  const badSha = makeFixture({ mvpStatus: "passed", w5Sha: "0".repeat(64) });
  assert.equal(rowById(runJson(badSha).json, "W5").result, "FAIL");

  const wrongHead = makeFixture({ mvpStatus: "passed", w5Head: OTHER_HEAD });
  const staleW5 = runJson(wrongHead, ["--allow-in-progress"]);
  assert.equal(rowById(staleW5.json, "W5").result, "FAIL");
});

test("W5 日期目录不写死：换日期仍被同一条匹配抓到", () => {
  const fixture = makeFixture();
  const oldDir = join(fixture.root, "internal", "A03-xihe", "evidence", `${DATE_DIR}-w2-core`);
  const newDir = join(fixture.root, "internal", "A03-xihe", "evidence", "2026-12-10-w2-core");
  rmSync(oldDir, { recursive: true, force: true });
  mkdirSync(join(newDir, "shots"), { recursive: true });
  writeFileSync(join(newDir, "faces.json"), JSON.stringify(w2Manifest("ok")), "utf8");
  for (const face of W2_FACES) {
    writeFileSync(join(newDir, "shots", `${face}-1920.png`), "png\n", "utf8");
    writeFileSync(join(newDir, "shots", `${face}-1366.png`), "png\n", "utf8");
  }
  assert.equal(
    findLatestDateEvidence(
      join(fixture.root, "internal", "A03-xihe"),
      "internal/A03-xihe/evidence/2026-12-09-w2-core",
    ),
    "2026-12-10-w2-core",
  );
  assert.equal(rowById(runJson(fixture).json, "W2").result, "PASS");
});

test("--json 与文本摘要读同一 rows：计数一致", () => {
  const fixture = makeFixture({ mvpStatus: "passed", w3Mode: "host-pending" });
  const { json } = runJson(fixture);
  const text = formatText(json);
  const counts = json.rows.reduce((acc, row) => {
    acc[row.result] = (acc[row.result] || 0) + 1;
    return acc;
  }, {});
  assert.match(
    text,
    new RegExp(
      `SUMMARY ok=${json.ok} exit=${json.exitCode} pass=${counts.PASS || 0} ` +
        `fail=${counts.FAIL || 0} unmeasured=${counts.UNMEASURED || 0} ` +
        `in_progress=${counts.IN_PROGRESS || 0}`,
    ),
  );
});

test("--allow-in-progress 只放行 IN_PROGRESS，不放行 UNMEASURED", () => {
  const fixture = makeFixture({ mvpStatus: "passed", omit: ["W2"] });
  assert.equal(runJson(fixture).code, 1);
  const allowed = runJson(fixture, ["--allow-in-progress"]);
  assert.equal(allowed.code, 1);
  assert.equal(rowById(allowed.json, "W2").blocking, true);
});

test("--contract 已退役：CLI 报未知参数而不是回读旧合同", () => {
  let stderr = "";
  const result = runCli(["--contract", "internal/A03-xihe/docs/history/standards/xh-mvp-acceptance-contract-v1.md"], {
    stderr: (text) => {
      stderr += text;
    },
  });
  assert.equal(result.code, 2);
  assert.match(stderr, /--contract 不再接受/);
});

test("W3 步骤名单与命令仍直接来自 xhkit 单一阶段源", () => {
  assert.deepEqual([...W3_REQUIRED_STEPS], [...GATE_STAGES]);
  assert.deepEqual([...W3_HOST_STEPS], [...HOST_STAGES]);
  assert.deepEqual([...STAGE_ORDER], [...GATE_STAGES, ...HOST_STAGES]);
  assert.deepEqual(Object.keys(STAGE_COMMANDS).sort(), [...STAGE_ORDER].sort());
  for (const name of STAGE_ORDER) {
    assert.equal(L2_COMMANDS.get(name), STAGE_COMMANDS[name].join(" "));
  }
});

test("readHeadState / readWorktreeState：读不出不得当 clean", () => {
  assert.equal(readHeadState(() => "").head, null);
  assert.equal(readHeadState(() => "not-a-sha").head, null);
  assert.equal(readHeadState(() => FAKE_HEAD).head, FAKE_HEAD);
  assert.equal(
    readWorktreeState("/tmp", () => {
      throw new Error("git missing");
    }).clean,
    null,
  );
});

test("MVP 自己没 passed 时，即使 gate/维度全绿也不判 PASS", () => {
  const fixture = makeFixture({ mvpStatus: "pending" });
  const { code, json } = runJson(fixture);
  assert.equal(code, 1);
  assert.equal(rowById(json, "MVP").result, "IN_PROGRESS");
});

test("checkW5 可直接调用：clean HEAD + 正确 SHA 为 PASS", () => {
  const fixture = makeFixture();
  const result = checkW5(
    {
      id: "W5",
      evidencePaths: [`internal/A03-xihe/evidence/${DATE_DIR}-w5-human-accept`],
    },
    fixture.root,
    { head: FAKE_HEAD, error: null },
    () => ({ total: 0, ui: 0 }),
  );
  assert.equal(result.result, "PASS");
});
