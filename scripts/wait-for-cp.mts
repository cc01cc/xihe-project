#!/usr/bin/env node
import { request } from "node:http";
import { resolve } from "node:path";

import { cpTargetDir, evaluateCpFreshness, gitHead } from "./lib/cp-build-info.mts";
import { resolveCpTargetDir } from "./lib/cp-build-dir.mts";
import {
    DEFAULT_STACK_ID,
    deriveStack,
    normalizeStackArg,
} from "./lib/stack-ports.mts";
import { describeBudget, selectWaitBudget } from "./lib/wait-for-cp-budget.mts";

const projectRoot = resolve(process.cwd());
const derived = deriveStack(normalizeStackArg(process.env.XIHE_STACK_ID ?? DEFAULT_STACK_ID));

const host = process.env.XIHE_WAIT_FOR_CP_HOST ?? "127.0.0.1";
const port = Number(process.env.XIHE_CP_PORT ?? derived.ports.cp);
const cpLog = process.env.XIHE_CP_LOG ?? "logs/cp.out.log";
const pollMs = 250;

function probeFreshness() {
    try {
        const head = gitHead({ cwd: projectRoot });
        const layout = resolveCpTargetDir({
            stackId: derived.stackId,
            env: process.env,
            commit: head.commit,
            dirty: head.dirty,
        });
        const targetDir = layout.targetDir ?? cpTargetDir({ projectRoot, env: process.env });
        return { freshness: evaluateCpFreshness({ targetDir, headCommit: head.commit }), targetDir };
    } catch (error) {
        return {
            freshness: { status: "unknown", reason: `freshness probe failed: ${error?.message ?? error}` },
            targetDir: null,
        };
    }
}

const { freshness } = probeFreshness();
let budget;
try {
    budget = selectWaitBudget({ env: process.env, freshness });
} catch (error) {
    console.error(`[wait-for-cp] ERROR: ${error.message}`);
    console.error(
        "[wait-for-cp] 拒绝用非法预算等待；修正环境变量后重跑 `mise run dev`（"
            + "两路径覆盖 = XIHE_WAIT_FOR_CP_TIMEOUT，仅重建路径 = XIHE_WAIT_FOR_CP_REBUILD_TIMEOUT）。",
    );
    process.exit(2);
}
const timeoutMs = budget.timeoutMs;
console.error(`[wait-for-cp] ${describeBudget(budget, freshness)}`);

const startedAt = Date.now();
let lastObserved = "no-answer";

function probe() {
    return new Promise((resolve) => {
        const req = request(
            { host, port, path: "/actuator/health", timeout: 2_000 },
            (res) => {
                res.resume(); // 只要状态码，正文丢弃
                lastObserved = `HTTP ${res.statusCode}`;
                resolve(res.statusCode === 200);
            },
        );
        req.on("timeout", () => {
            lastObserved = "timeout";
            req.destroy();
            resolve(false);
        });
        req.on("error", (error) => {
            lastObserved = error.code ?? error.message;
            resolve(false);
        });
        req.end();
    });
}

const sleep = (ms) => new Promise((resolve) => setTimeout(resolve, ms));

while (Date.now() - startedAt < timeoutMs) {
    if (await probe()) {
        const elapsed = (Date.now() - startedAt) / 1000;
        console.log(
            `[wait-for-cp] CP ready on ${host}:${port} after ${elapsed.toFixed(2)}s`
                + ` (budget ${budget.seconds.toFixed(1)}s, ${budget.path} path)`,
        );
        process.exit(0);
    }
    await sleep(pollMs);
}

console.error(
    `[wait-for-cp] CP NOT ready on ${host}:${port} after ${(timeoutMs / 1000).toFixed(1)}s `
        + `(last observed: ${lastObserved}; budget = ${budget.seconds.toFixed(1)}s, `
        + `${budget.path} path, source = ${budget.source}).`,
);
console.error(
    "[wait-for-cp] Agent 未启动（依赖失败即中止）。先看 CP 日志：" +
        `${cpLog}` + `；栈/端口可用 \`mise run dev:status\` 核对` +
        `（budget 覆盖：XIHE_WAIT_FOR_CP_TIMEOUT 或 XIHE_WAIT_FOR_CP_REBUILD_TIMEOUT，单位秒）。`,
);
process.exit(1);
