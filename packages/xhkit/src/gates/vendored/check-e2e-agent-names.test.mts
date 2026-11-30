#!/usr/bin/env node
// vendored — 禁止手改
// upstream: internal/A03-xihe/scripts/check-e2e-agent-names.test.mjs
// sha256: 88050b25100682dc49198522193fa4f39cedd6d5bea74c0cce987f1e7d99f019  synced: 2026-11-27
// 改上游后重跑: task-1322 vendor-copy2.mjs ｜ 正文与上游逐字节相同
/**
 * check-e2e-agent-names.test.mjs —— task-883 判据执行者级测试（卡面要求 3 的两条反证
 * 做成可重跑用例，而不是一次性手工验证）。
 *
 * 覆盖：
 *   T1 反证①：夹具里出现含空格 name ⇒ 守卫 exit 1，并打印 `文件:行号 + 取值`；
 *   T2 反证②：同一非法串只在注释 / 非 POST 的 `name:` 位置 ⇒ exit 0（判据只看真实 POST body）；
 *   T3 helper 形参回溯：`createBoundAgent({ name: agentName(...) })` ⇒ 计为合法，不误报；
 *   T4 不可静态求解 ⇒ exit 1（零容忍，不降级成 warning）。
 *
 * 夹具全部建在 %TEMP%，用例结束即删（`rmSync`，可重建）。
 *
 * @module check-e2e-agent-names.test
 */
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { test } from "node:test";
import { fileURLToPath } from "node:url";

import { scan } from "./check-e2e-agent-names.mts";

const HERE = dirname(fileURLToPath(import.meta.url));
const GATE = join(HERE, "check-e2e-agent-names.mts");
const E2E = "A03-xihe/packages/ui/e2e";
const HELPER = `${E2E}/real/helpers/agent-name.ts`;

const HELPER_SRC = `export const AGENT_NAME_PATTERN = /^[A-Za-z\\u4e00-\\u9fff][A-Za-z0-9\\u4e00-\\u9fff]*$/;
`;

function makeRoot(files) {
    const root = mkdtempSync(join(tmpdir(), "xh-e2e-agent-names-"));
    const helperAbs = join(root, HELPER);
    mkdirSync(dirname(helperAbs), { recursive: true });
    writeFileSync(helperAbs, HELPER_SRC, "utf8");
    for (const [rel, content] of Object.entries(files)) {
        const abs = join(root, rel);
        mkdirSync(dirname(abs), { recursive: true });
        writeFileSync(abs, content, { encoding: "utf8" });
    }
    return root;
}

function cleanup(root) {
    rmSync(root, { recursive: true, force: true });
}

function runGate(root) {
    const res = spawnSync(process.execPath, [GATE, "--root", root], {
        encoding: "utf8",
        windowsHide: true,
        timeout: 60_000,
    });
    return { status: res.status, out: `${res.stdout ?? ""}${res.stderr ?? ""}` };
}

const CP = "const CP_URL = `http://localhost:12631`;\n";

test("T1 反证①：真实 POST 里含空格 name ⇒ exit 1 并点名文件:行号+取值", () => {
    const root = makeRoot({
        [`${E2E}/real/bad.spec.ts`]: `${CP}
async function createPrincipal(request: any) {
    const res = await request.post(\`\${CP_URL}/api/v1/agent-principals\`, {
        data: { name: "Approval Agent" },
    });
    return res;
}
`,
    });
    try {
        const ran = runGate(root);
        assert.equal(ran.status, 1, "非法 name 必须 exit 1：" + ran.out);
        assert.match(ran.out, /E_E2E_AGENT_NAME_INVALID: .*bad\.spec\.ts:\d+ "Approval Agent"/);
        assert.match(ran.out, /invalid=1 unresolved=0/);
    } finally {
        cleanup(root);
    }
});

test("T2 反证②：非法串只在注释/非 POST 位置 ⇒ exit 0（不是文本匹配）", () => {
    const root = makeRoot({
        [`${E2E}/real/ok.spec.ts`]: `${CP}
// 这条注释里的 "Approval Agent" 不该被判：它不是 POST body。
const templateFixture = { name: "Approval Agent", description: "not a principal" };
/* 块注释里的 POST 也会被遮罩：
   request.post(\`\${CP_URL}/api/v1/agent-principals\`, { data: { name: "Approval Agent" } });
*/
async function createPrincipal(request: any) {
    const res = await request.post(\`\${CP_URL}/api/v1/agent-principals\`, {
        data: { name: "ApprovalAgent" },
    });
    return res;
}
`,
    });
    try {
        const ran = runGate(root);
        assert.equal(ran.status, 0, "非 POST 位置不得判红：" + ran.out);
        assert.match(ran.out, /names=1 valid=1 invalid=0 unresolved=0/);
    } finally {
        cleanup(root);
    }
});

test("T3 helper 形参回溯：createBoundAgent({ name: agentName(...) }) 计为合法", () => {
    const root = makeRoot({
        [`${E2E}/real/helper.spec.ts`]: `${CP}
async function createBoundAgent(
    request: any,
    options: { name: string; templateId: string },
) {
    const { name, templateId } = options;
    return request.post(\`\${CP_URL}/api/v1/agent-principals\`, { data: { name, templateId } });
}

async function main(request: any) {
    return createBoundAgent(request, { name: agentName("Approval", 1), templateId: "t" });
}
`,
    });
    try {
        const ran = runGate(root);
        assert.equal(ran.status, 0, "agentName() 产物由 helper 自证，不应误报：" + ran.out);
        const result = scan(root);
        assert.equal(result.names.length, 1, "一个调用点 = 一个真实 name");
        assert.equal(result.names[0].status, "valid");
        assert.equal(result.names[0].value, "agentName(...)");
        assert.equal(result.names[0].line, 12, "行号应指向调用点");
    } finally {
        cleanup(root);
    }
});

test("T4 不可静态求解 ⇒ exit 1（fail-closed，不降级为 warning）", () => {
    const root = makeRoot({
        [`${E2E}/real/dynamic.spec.ts`]: `${CP}
async function createPrincipal(request: any, payload: { name: string }) {
    return request.post(\`\${CP_URL}/api/v1/agent-principals\`, { data: { name: payload.name } });
}
`,
    });
    try {
        const ran = runGate(root);
        assert.equal(ran.status, 1, "追不到取值必须红：" + ran.out);
        assert.match(ran.out, /E_E2E_AGENT_NAME_UNRESOLVED:/);
    } finally {
        cleanup(root);
    }
});
