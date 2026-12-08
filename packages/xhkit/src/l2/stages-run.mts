#!/usr/bin/env node
/**
 * W3 six-stage runner.
 *
 * The old `scripts/run-l2-stages.mjs` runner was retired with the xhkit
 * migration. This runner reads the current stage table from `stages.mts` and
 * writes the `run<N>-results.json` shape `mvp-verify.mjs` accepts.
 *
 * Safety rules:
 *   - a canonical `<run>-results.json` is written only when all six stages ran
 *     in this invocation; a failing last stage is still canonical with
 *     `complete:false`, so the latest run always describes the current tree;
 *   - `--only` / `--from` are implementation aids and can only produce
 *     `<run>-partial-<slug>.json`;
 *   - step-level caching is deliberately absent, so a past run can never be
 *     mistaken for a current stack reading;
 *   - `--head` answers "does the cache invalidation reject a foreign head?",
 *     not "is this tree the target?"; evidence runs must use git HEAD.
 */
import { spawnSync } from "node:child_process";
import {
    closeSync,
    existsSync,
    mkdirSync,
    openSync,
    readFileSync,
    readdirSync,
    writeFileSync,
} from "node:fs";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

import {
    HOST_STAGES,
    STAGE_COMMANDS,
    STAGE_ORDER,
    type StageName,
    stageCommandSummary,
} from "./stages.mts";

const TASK = "task-1209";
const DEFAULT_RUN_DIR = "G:/zeotmp/l2-runs";
const CHEAP_STAGE_TIMEOUT_MS = 20 * 60 * 1000;
const DEFAULT_HOST_STAGE_TIMEOUT_MINUTES = 120;

export function resolveHostStageTimeoutMs(raw = process.env.XIHE_HOST_STAGE_TIMEOUT_MINUTES): number {
    if (raw === undefined || raw.trim() === "") {
        return DEFAULT_HOST_STAGE_TIMEOUT_MINUTES * 60 * 1000;
    }
    const minutes = Number(raw);
    if (!Number.isFinite(minutes) || minutes <= 0) {
        return DEFAULT_HOST_STAGE_TIMEOUT_MINUTES * 60 * 1000;
    }
    return Math.round(minutes * 60 * 1000);
}

const HOST_STAGE_TIMEOUT_MS = resolveHostStageTimeoutMs();

export interface StageStep {
    name: string;
    exit: number | null;
    verdict: "PASS" | "FAIL" | "NOT_RUN";
    seconds: number;
    cached: false;
    command: string;
    log: string;
}

export interface StageRunResult {
    task: string;
    run: number;
    head: string;
    headSource: "git" | "override";
    command: string;
    mode: { only: StageName[] | null; from: StageName | null };
    partial: boolean;
    stageSet: StageName[];
    startedAt: string;
    finishedAt: string;
    worktreeAtStart: string;
    worktreeAtEnd: string;
    complete: boolean;
    nextFrom: StageName | null;
    failedStages: string[];
    stagesCompleted: StageName[];
    steps: StageStep[];
}

export interface RunCommandOutcome {
    exit: number;
    seconds: number;
}

export interface StageRunDependencies {
    run: (stage: StageName, command: readonly string[], options: {
        timeoutMs: number;
        logPath: string;
    }) => RunCommandOutcome;
    probeStack: (stackId: string) => { healthy: boolean; detail: string };
    startStack: (stackId: string, logPath: string) => RunCommandOutcome;
    checkResidual: (phase: "before-host" | "after-host") => { ok: boolean; detail: string };
}

export interface StageRunOptions {
    runDir: string;
    run: number;
    stages: StageName[];
    only: StageName[] | null;
    from: StageName | null;
    stack: string | null;
    head: string;
    headSource: "git" | "override";
    requireClean: boolean;
}

export interface PreparedStageRun {
    options: StageRunOptions;
    preflightError: string | null;
    worktreeAtStart: string;
}

interface CliOptions {
    runDir: string;
    only: StageName[] | null;
    from: StageName | null;
    stack: string | null;
    head: string | null;
    requireClean: boolean;
    dryRun: boolean;
    json: boolean;
}

function parseStageList(value: string): StageName[] {
    const stages = value
        .split(",")
        .map((part) => part.trim())
        .filter(Boolean);
    if (stages.length === 0) throw new Error("--only 需要至少一个阶段");
    for (const stage of stages) {
        if (!STAGE_ORDER.includes(stage as StageName)) {
            throw new Error(`未知阶段：${stage}（可选：${STAGE_ORDER.join("/")}）`);
        }
    }
    return stages as StageName[];
}

function parseStage(value: string): StageName {
    if (!STAGE_ORDER.includes(value as StageName)) {
        throw new Error(`未知阶段：${value}（可选：${STAGE_ORDER.join("/")}）`);
    }
    return value as StageName;
}

function parseCli(argv: string[]): CliOptions {
    const need = (index: number, name: string): string => {
        const value = argv[index + 1];
        if (value === undefined || value.startsWith("--")) {
            throw new Error(`${name} 需要参数`);
        }
        return value;
    };
    const options: CliOptions = {
        runDir: DEFAULT_RUN_DIR,
        only: null,
        from: null,
        stack: null,
        head: null,
        requireClean: true,
        dryRun: false,
        json: false,
    };
    for (let index = 0; index < argv.length; index += 1) {
        const arg = argv[index];
        if (arg === "--run-dir") {
            options.runDir = need(index, arg);
            index += 1;
        } else if (arg === "--only") {
            options.only = parseStageList(need(index, arg));
            index += 1;
        } else if (arg === "--from") {
            options.from = parseStage(need(index, arg));
            index += 1;
        } else if (arg === "--stack") {
            options.stack = need(index, arg);
            if (!/^[A-Za-z0-9._-]+$/u.test(options.stack)) {
                throw new Error("--stack 只接受非空的栈标识（字母、数字、点、下划线或连字符）");
            }
            index += 1;
        } else if (arg === "--head") {
            options.head = need(index, arg);
            if (!/^[0-9a-f]{7,40}$/iu.test(options.head)) {
                throw new Error("--head 需要 7–40 位十六进制 commit");
            }
            index += 1;
        } else if (arg === "--no-require-clean") {
            options.requireClean = false;
        } else if (arg === "--dry-run") {
            options.dryRun = true;
        } else if (arg === "--json") {
            options.json = true;
        } else {
            throw new Error(`未知参数：${arg}`);
        }
    }
    if (options.only !== null && options.from !== null) {
        throw new Error("--only 与 --from 不能同时使用");
    }
    return options;
}

function git(args: string[], cwd: string): { exit: number; stdout: string; stderr: string } {
    const result = spawnSync("git", ["-C", cwd, ...args], {
        encoding: "utf8",
        windowsHide: true,
        timeout: 30_000,
    });
    return {
        exit: result.status ?? 2,
        stdout: String(result.stdout ?? "").trim(),
        stderr: String(result.stderr ?? "").trim(),
    };
}

function resolveHead(root: string, override: string | null): {
    head: string;
    headSource: "git" | "override";
} {
    if (override !== null) return { head: override, headSource: "override" };
    const result = git(["rev-parse", "HEAD"], root);
    if (result.exit !== 0 || result.stdout === "") {
        throw new Error(`无法读取 git HEAD：${result.stderr || `exit=${result.exit}`}`);
    }
    return { head: result.stdout, headSource: "git" };
}

function countDirtyEntries(root: string): string[] {
    const result = git(["status", "--porcelain=v1", "--untracked-files=all"], root);
    if (result.exit !== 0) {
        throw new Error(`无法读取 git status：${result.stderr || `exit=${result.exit}`}`);
    }
    return result.stdout === "" ? [] : result.stdout.split("\n").filter(Boolean);
}

function nextRunNumber(runDir: string): number {
    if (!existsSync(runDir)) return 1;
    const numbers = readdirSync(runDir)
        .map((name) => /^run(\d+)-results\.json$/u.exec(name))
        .filter((match): match is RegExpExecArray => match !== null)
        .map((match) => Number.parseInt(match[1] ?? "0", 10))
        .filter((value) => Number.isInteger(value) && value > 0);
    return numbers.length === 0 ? 1 : Math.max(...numbers) + 1;
}

function selectStages(options: CliOptions): {
    stages: StageName[];
    only: StageName[] | null;
    from: StageName | null;
} {
    if (options.only !== null) {
        return { stages: [...options.only], only: options.only, from: null };
    }
    if (options.from !== null) {
        const start = STAGE_ORDER.indexOf(options.from);
        return { stages: STAGE_ORDER.slice(start), only: null, from: options.from };
    }
    return { stages: [...STAGE_ORDER], only: null, from: null };
}

function partialSlug(stages: StageName[]): string {
    return stages.join("-") || "empty";
}

function writeJson(path: string, payload: unknown): void {
    writeFileSync(path, `${JSON.stringify(payload, null, 2)}\n`, "utf8");
}

function isTimeoutError(error: Error | undefined): boolean {
    return (error as NodeJS.ErrnoException | undefined)?.code === "ETIMEDOUT";
}

function defaultRun(
    stage: StageName,
    command: readonly string[],
    options: { timeoutMs: number; logPath: string },
    root: string,
): RunCommandOutcome {
    const started = Date.now();
    mkdirSync(dirname(options.logPath), { recursive: true });
    const fd = openSync(options.logPath, "w");
    const output = spawnSync(command[0] ?? "", command.slice(1), {
        cwd: root,
        shell: process.platform === "win32",
        windowsHide: true,
        timeout: options.timeoutMs,
        stdio: ["ignore", fd, fd],
        env: process.env,
    });
    closeSync(fd);
    const seconds = Math.round((Date.now() - started) / 1000);
    if (isTimeoutError(output.error)) {
        // The shell wrapper dies on timeout, but the runner tree (node -> playwright ->
        // chrome) can survive on Windows. Kill the whole tree before returning so the
        // next stage does not race a still-live stack.
        if (output.pid && process.platform === "win32") {
            spawnSync("taskkill", ["/PID", String(output.pid), "/T", "/F"], {
                windowsHide: true,
                stdio: "ignore",
                timeout: 30_000,
            });
        }
        return { exit: 124, seconds };
    }
    return { exit: output.status ?? 2, seconds };
}

function defaultProbeStack(stackId: string): { healthy: boolean; detail: string } {
    let parsed: unknown;
    const root = resolve(fileURLToPath(new URL(".", import.meta.url)), "../../../..");
    const result = spawnSync(
        process.execPath,
        ["packages/xhkit/src/dev-stack.mts", "status", "--stack", stackId, "--json"],
        {
            cwd: root,
            windowsHide: true,
            encoding: "utf8",
            timeout: 90_000,
        },
    );
    if (result.status !== 0) {
        return {
            healthy: false,
            detail: `status exit=${result.status ?? "?"}: ${String(result.stderr ?? "").trim().slice(0, 300)}`,
        };
    }
    try {
        parsed = JSON.parse(String(result.stdout ?? ""));
    } catch (error) {
        return {
            healthy: false,
            detail: `status JSON 解析失败：${error instanceof Error ? error.message : String(error)}`,
        };
    }
    const state = parsed as {
        ok?: unknown;
        factsOk?: unknown;
        verdict?: unknown;
        buildCommit?: { commit?: unknown };
    };
    const healthy = state.ok === true && state.factsOk === true
        && String(state.verdict ?? "") === "healthy"
        ? [state]
        : [];
    if (healthy.length === 0) {
        return { healthy: false, detail: "no healthy stack found; starting a fresh one" };
    }
    const head = git(["rev-parse", "HEAD"], root);
    const fresh = healthy.every((stack) => {
        const buildCommit = stack.buildCommit?.commit;
        return head.exit === 0
            && typeof buildCommit === "string"
            && buildCommit.startsWith(head.stdout.slice(0, 12));
    });
    return fresh
        ? { healthy: true, detail: `reusing ${healthy.length} fresh healthy stack(s)` }
        : { healthy: false, detail: "healthy stack is stale for this HEAD; starting a fresh one" };
}

function defaultStartStack(
    stackId: string,
    logPath: string,
    root: string,
): RunCommandOutcome {
    const started = Date.now();
    mkdirSync(dirname(logPath), { recursive: true });
    const stop = spawnSync(
        process.execPath,
        ["packages/xhkit/src/cli.mts", "dev", "stack", "stop", "--stack", stackId],
        {
            cwd: root,
            shell: false,
            windowsHide: true,
            encoding: "utf8",
            timeout: HOST_STAGE_TIMEOUT_MS,
            maxBuffer: 64 * 1024 * 1024,
        },
    );
    const stopText = String(stop.stdout ?? "") + String(stop.stderr ?? "");
    writeFileSync(logPath, `$ dev stack stop --stack ${stackId}\n${stopText}\n`, "utf8");
    if (stop.status !== 0) return { exit: stop.status ?? 2, seconds: 0 };
    const result = spawnSync(
        process.execPath,
        [
            "packages/xhkit/src/cli.mts",
            "dev",
            "stack",
            "start",
            "--stack",
            stackId,
            "--with-pg",
            "--timeout",
            "900",
        ],
        {
            cwd: root,
            shell: false,
            windowsHide: true,
            encoding: "utf8",
            timeout: HOST_STAGE_TIMEOUT_MS,
            maxBuffer: 64 * 1024 * 1024,
        },
    );
    const seconds = Math.round((Date.now() - started) / 1000);
    const text = String(result.stdout ?? "") + String(result.stderr ?? "");
    const head = `$ dev stack start --stack ${stackId} --with-pg --timeout 900\n`;
    const prior = String(readFileSync(logPath, "utf8") ?? "");
    writeFileSync(logPath, `${prior}${head}${text}`, "utf8");
    if (isTimeoutError(result.error)) return { exit: 124, seconds };
    return { exit: result.status ?? 2, seconds };
}

function defaultCheckResidual(
    root: string,
    phase: "before-host" | "after-host",
): { ok: boolean; detail: string } {
    const docker = (args: string[]) =>
        spawnSync("docker", args, {
            cwd: root,
            windowsHide: true,
            encoding: "utf8",
            timeout: 60_000,
        });
    const containers = docker(["ps", "-a", "--format", "{{.Names}}"]);
    const volumes = docker(["volume", "ls", "--format", "{{.Name}}"]);
    const networks = docker(["network", "ls", "--format", "{{.Name}}"]);
    const lines = (result: ReturnType<typeof docker>): string[] =>
        result.status === 0
            ? String(result.stdout ?? "").split(/\r?\n/u).map((line) => line.trim()).filter(Boolean)
            : [];
    const residue = [
        ...lines(containers),
        ...lines(volumes),
        ...lines(networks),
    ].filter((name) => name.startsWith("xihe-e2e-"));
    const dockerError = [containers, volumes, networks]
        .filter((result) => result.status !== 0)
        .map((result) => String(result.stderr ?? "").trim())
        .filter(Boolean);
    if (dockerError.length > 0) {
        return { ok: false, detail: `docker 不可读：${dockerError.join(" | ").slice(0, 200)}` };
    }
    return residue.length === 0
        ? { ok: true, detail: `no xihe-e2e-* residue (${phase})` }
        : {
            ok: false,
            detail: `${phase}: ${residue.length} xihe-e2e-* residue: ${residue.slice(0, 6).join(",")}`,
        };
}

export function executeStages(
    root: string,
    options: StageRunOptions,
    dependencies: StageRunDependencies,
): StageRunResult {
    const startedAt = new Date().toISOString();
    const dirty = countDirtyEntries(root);
    if (options.requireClean && dirty.length > 0) {
        throw new Error(`工作树不干净（${dirty.length} 项）；W3 取证必须 clean：${dirty.slice(0, 4).join(" | ")}`);
    }
    const worktreeAtStart = dirty.length === 0 ? "clean" : `dirty:${dirty.length}`;
    const steps: StageStep[] = [];
    const failedStages: string[] = [];
    let stackChecked = false;
    let complete = true;
    let runDirReady = false;
    const ensureRunDir = (): void => {
        if (runDirReady) return;
        mkdirSync(options.runDir, { recursive: true });
        runDirReady = true;
    };

    const recordAux = (name: string, detail: string, ok: boolean, command: string): boolean => {
        ensureRunDir();
        const log = join(options.runDir, `run${options.run}-${name}.log`);
        mkdirSync(dirname(log), { recursive: true });
        writeFileSync(log, `${detail}\n`, "utf8");
        steps.push({
            name,
            exit: ok ? 0 : 1,
            verdict: ok ? "PASS" : "FAIL",
            seconds: 0,
            cached: false,
            command,
            log,
        });
        if (!ok) failedStages.push(name);
        return ok;
    };

    const recordStage = (stage: StageName, outcome: RunCommandOutcome): boolean => {
        ensureRunDir();
        const passed = outcome.exit === 0;
        steps.push({
            name: stage,
            exit: passed ? 0 : outcome.exit,
            verdict: passed ? "PASS" : "FAIL",
            seconds: outcome.seconds,
            cached: false,
            command: stageCommandSummary(stage),
            log: join(options.runDir, `run${options.run}-${stage}.log`),
        });
        if (!passed) failedStages.push(stage);
        return passed;
    };

    for (const stage of options.stages) {
        const forHost = HOST_STAGES.has(stage);
        if (forHost) {
            if (options.stack !== null && !stackChecked) {
                stackChecked = true;
                const probe = dependencies.probeStack(options.stack);
                let outcome: RunCommandOutcome;
                let detail = `${probe.detail}\nreuse=existing-stack\n`;
                if (probe.healthy) {
                    outcome = { exit: 0, seconds: 0 };
                } else {
                    outcome = dependencies.startStack(
                        options.stack,
                        join(options.runDir, `run${options.run}-stack.log`),
                    );
                    detail = `started fresh stack; exit=${outcome.exit} seconds=${outcome.seconds}\n`;
                }
                const stackOk = outcome.exit === 0;
                const stackLog = join(options.runDir, `run${options.run}-stack.log`);
                ensureRunDir();
                if (probe.healthy) writeFileSync(stackLog, detail, "utf8");
                steps.push({
                    name: "stack",
                    exit: stackOk ? 0 : outcome.exit,
                    verdict: stackOk ? "PASS" : "FAIL",
                    seconds: outcome.seconds,
                    cached: false,
                    command:
                        probe.healthy
                            ? `reuse existing dev stack ${options.stack}`
                            : `node packages/xhkit/src/cli.mts dev stack start --stack ${options.stack} --with-pg --timeout 900`,
                    log: stackLog,
                });
                if (!stackOk) {
                    failedStages.push("stack");
                    complete = false;
                    break;
                }
            }
            const before = dependencies.checkResidual("before-host");
            if (!recordAux("residual-before-host", before.detail, before.ok, "docker ps -a / volume ls / network ls")) {
                complete = false;
                break;
            }
        }
        const outcome = dependencies.run(stage, STAGE_COMMANDS[stage], {
            timeoutMs: forHost ? HOST_STAGE_TIMEOUT_MS : CHEAP_STAGE_TIMEOUT_MS,
            logPath: join(options.runDir, `run${options.run}-${stage}.log`),
        });
        const stageOk = recordStage(stage, outcome);
        if (forHost) {
            const after = dependencies.checkResidual("after-host");
            if (!recordAux("residual-after-host", after.detail, after.ok, "docker ps -a / volume ls / network ls")) {
                complete = false;
                break;
            }
        }
        if (!stageOk) {
            complete = false;
            break;
        }
    }
    const executedStages = steps
        .filter((step) => STAGE_ORDER.includes(step.name as StageName))
        .map((step) => step.name as StageName);
    // A canonical run is "this invocation was asked to run the whole stage set", not "all six
    // reported a result". A full-plan run that stops at host-e2e must still replace the previous
    // canonical: leaving the older green run in place would make the latest evidence describe an
    // older tree, which is exactly the stale-green failure W3 exists to prevent.
    const canonicalPlan = options.only === null && options.from === null
        && STAGE_ORDER.every((stage) => options.stages.includes(stage));
    if (!canonicalPlan) complete = false;
    if (canonicalPlan && executedStages.length < STAGE_ORDER.length) complete = false;
    const firstFailedStage =
        STAGE_ORDER.find((stage) => failedStages.includes(stage)) ?? null;

    const finishedAt = new Date().toISOString();
    const dirtyAfter = countDirtyEntries(root);
    const executedStagesFinal = steps
        .map((step) => step.name)
        .filter((name): name is StageName => STAGE_ORDER.includes(name as StageName));
    const payload: StageRunResult = {
        task: TASK,
        run: options.run,
        head: options.head,
        headSource: options.headSource,
        command: STAGE_ORDER.map((stage) => stageCommandSummary(stage)).join(" && "),
        mode: { only: options.only, from: options.from },
        partial: !canonicalPlan,
        stageSet: [...options.stages],
        startedAt,
        finishedAt,
        worktreeAtStart,
        worktreeAtEnd: dirtyAfter.length === 0 ? "clean" : `dirty:${dirtyAfter.length}`,
        complete,
        nextFrom: complete ? null : firstFailedStage,
        failedStages: [...failedStages],
        stagesCompleted: executedStagesFinal,
        steps,
    };
    if (canonicalPlan) {
        writeJson(join(options.runDir, `run${options.run}-results.json`), payload);
    } else {
        writeJson(
            join(options.runDir, `run${options.run}-partial-${partialSlug(executedStages)}.json`),
            payload,
        );
    }
    return payload;
}

export function prepareStageRun(
    root: string,
    cli: CliOptions,
): PreparedStageRun {
    const selected = selectStages(cli);
    const head = resolveHead(root, cli.head);
    const dirty = countDirtyEntries(root);
    const preflightError =
        cli.requireClean && dirty.length > 0
            ? `工作树不干净（${dirty.length} 项）；W3 取证必须 clean：${dirty.slice(0, 4).join(" | ")}`
            : null;
    const worktreeAtStart = dirty.length === 0 ? "clean" : `dirty:${dirty.length}`;
    return {
        options: {
            runDir: resolve(cli.runDir),
            run: nextRunNumber(resolve(cli.runDir)),
            stages: selected.stages,
            only: selected.only,
            from: selected.from,
            stack: cli.stack,
            head: head.head,
            headSource: head.headSource,
            requireClean: cli.requireClean,
        },
        preflightError,
        worktreeAtStart,
    };
}

function usage(): string {
    return (
        "usage: node packages/xhkit/src/l2/stages-run.mts [options]\n" +
        "  --run-dir <dir>      result/log directory (default: G:/zeotmp/l2-runs)\n" +
        "  --only <a,b,c>       implementation subset; never writes canonical results\n" +
        "  --from <stage>       run from the named stage onward; never writes canonical results\n" +
        "  --stack <id>         opt-in: reuse or start the named dev stack before host stages\n" +
        "  --head <sha>         explicit override (headSource=override); evidence runs must omit it\n" +
        "  --no-require-clean   allow a dirty worktree (implementation only)\n" +
        "  --dry-run            print the six commands without starting anything\n" +
        "  --json               print the planned/result payload\n"
    );
}

function printDryRun(options: StageRunOptions, root: string, worktreeAtStart: string): void {
    void root;
    const payload = {
        task: TASK,
        run: options.run,
        head: options.head,
        headSource: options.headSource,
        runDir: options.runDir,
        stack: options.stack,
        worktreeAtStart,
        stages: options.stages.map((stage) => ({
            name: stage,
            command: STAGE_COMMANDS[stage],
        })),
        completeWouldBeWritten: false,
    };
    process.stdout.write(`${JSON.stringify(payload, null, 2)}\n`);
}

const isMain =
    process.argv[1] !== undefined &&
    resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
    const root = resolve(fileURLToPath(new URL(".", import.meta.url)), "../../../..");
    const argv = process.argv.slice(2);
    if (argv.includes("--help") || argv.includes("-h")) {
        process.stdout.write(usage());
    } else {
        try {
            const cli = parseCli(argv);
            const prepared = prepareStageRun(root, cli);
            if (cli.dryRun) {
                printDryRun(prepared.options, root, prepared.worktreeAtStart);
            } else if (prepared.preflightError !== null) {
                process.stderr.write(`xhkit l2 stages-run: ${prepared.preflightError}\n`);
                process.exitCode = 3;
            } else {
                const result = executeStages(root, prepared.options, {
                    run: (stage, command, runOptions) => defaultRun(stage, command, runOptions, root),
                    probeStack: (stackId) => defaultProbeStack(stackId),
                    startStack: (stackId, logPath) => defaultStartStack(stackId, logPath, root),
                    checkResidual: (phase) => defaultCheckResidual(root, phase),
                });
                if (cli.json) process.stdout.write(`${JSON.stringify(result, null, 2)}\n`);
                else {
                    for (const step of result.steps) {
                        process.stdout.write(
                            `${step.name}\t${step.verdict}\texit=${step.exit ?? "-"}\t${step.seconds}s\t${step.log}\n`,
                        );
                    }
                    process.stdout.write(`run=${result.run} complete=${result.complete}\n`);
                }
                if (!result.complete) process.exitCode = 1;
            }
        } catch (error) {
            process.stderr.write(`xhkit l2 stages-run: ${error instanceof Error ? error.message : String(error)}\n`);
            process.exitCode = 2;
        }
    }
}
