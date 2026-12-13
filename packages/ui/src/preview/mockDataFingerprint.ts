/**
 * 预览 mock 的**请求指纹 / 运行状态 / 长值工具卡**夹具。
 *
 * <p>指纹对比视图、ChatRun 状态、会话监控与长值折行取证样本</p>
 *
 * <p>从 `preview/mockData.ts` 按主题拆出（原文件只保留再导出，消费方 import 路径不变）。</p>
 */
import { PREVIEW_SESSION_ID } from "./mockDataCore";
import type {
    ProviderRequestFingerprintDiffView,
    ProviderRequestFingerprintView,
    SessionMonitorResponse,
    ToolCall,
} from "../types";
import type { api } from "../composables/api";

export const PREVIEW_FINGERPRINT_RUN_ID = "1c9e4a10-0000-4000-8000-0000000000f1";
export const PREVIEW_FINGERPRINT_BASELINE_ID = "1c9e4a10-0000-4000-8000-0000000000f0";

const mockFingerprintDocument = {
    algo: "sha256",
    dispatchAttempt: 1,
    providerStep: 1,
    layers: {
        systemTemplate: {
            hash: "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
            bytes: 1180,
        },
        history: {
            hash: "2c26b46b68ffc68ff99b453c1d30413413422d706483bfa0f98a5e886266e7ae",
            count: 6,
            bytes: 4120,
        },
        userInput: {
            hash: "fcde2b2edba56bf408601fb721fe9b5c338d10ee429ea04fae551aff4ec4951b",
            bytes: 184,
        },
        toolSchema: {
            hash: "2cf24dba5fb0a30e26e83b2ac5b9e29e1b161e5c1fa7425e73043362938b9824",
            count: 5,
            bytes: 940,
        },
        config: {
            hash: "486ea46224d1bb4fb680f34f7c9ad96a8f24ec88be73ea8e5a6c65260e9cb8a7",
            bytes: 96,
        },
    },
    outbound: {
        hash: "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        bytes: 6520,
    },
};

const mockFingerprintRequestMeta = {
    apiTypeId: "openai-compatible",
    apiTypeVersion: 3,
    model: "claude-sonnet-4.5",
    messageCount: 7,
    toolCount: 5,
    bytesTotal: 6520,
    dispatchAttempt: 1,
    providerStep: 1,
    roleHistogram: { human: 3, assistant: 2, tool: 2 },
    systemSources: { templateFilled: true },
};

/** Captured single-run envelope (no `against`). */
export const mockProviderFingerprintView: ProviderRequestFingerprintView = {
    runId: PREVIEW_FINGERPRINT_RUN_ID,
    available: true,
    fingerprint: mockFingerprintDocument,
    request: mockFingerprintRequestMeta,
};

/** Two-run layer diff against the previous turn of the same session. */
export const mockProviderFingerprintDiff: ProviderRequestFingerprintDiffView = {
    againstRunId: PREVIEW_FINGERPRINT_BASELINE_ID,
    runId: PREVIEW_FINGERPRINT_RUN_ID,
    status: "comparable",
    against: {
        ...mockFingerprintRequestMeta,
        model: "claude-sonnet-4.5",
        toolCount: 3,
        bytesTotal: 5210,
    },
    current: mockFingerprintRequestMeta,
    layers: {
        systemTemplate: { layer: "systemTemplate", status: "unchanged" },
        history: { layer: "history", status: "changed(sameShape)", countDelta: 0, bytesDelta: 0 },
        userInput: { layer: "userInput", status: "changed(grew)", bytesDelta: 64 },
        toolSchema: { layer: "toolSchema", status: "added", countDelta: 2 },
        config: { layer: "config", status: "unchanged" },
    },
    outbound: { layer: "outbound", status: "changed(grew)", bytesDelta: 1310 },
    dispatchAttempt: { against: 1, current: 1 },
    summary: { changedLayers: ["history", "userInput", "toolSchema"], unavailableLayers: [] },
};

/** Absence is named, never re-encoded (two-level model, design D5). */
export const mockProviderFingerprintNotCaptured: ProviderRequestFingerprintView = {
    runId: PREVIEW_FINGERPRINT_RUN_ID,
    available: false,
    reason: "not_captured",
};

/** Fail-open error marker stored in place of the document (D8, FINGERPRINT_TOO_LARGE). */
export const mockProviderFingerprintError: ProviderRequestFingerprintView = {
    runId: PREVIEW_FINGERPRINT_RUN_ID,
    available: true,
    fingerprint: { status: "error", reasonCode: "FINGERPRINT_TOO_LARGE" },
    request: mockFingerprintRequestMeta,
};
/**
 * `RunBudgetSummary` 的 fixture —— 与 `api.getChatRunStatus` 的返回类型同形。
 *
 * 取**真机读数**的形状而非整数占位：`tokenCount` 13166 / `budgetConsumed` 1262 来自 stack-5 上
 * run `cd378844-802c-4e92-a05c-1734c584ac4d` 的 `GET /api/v1/chat/runs/{id}`（2026-11-19 实测），
 * 两个数**故意不相等**：它们本来就是两个口径，取等会让读者以为是一个数的两种叫法。
 * `runMaxTokens` 500000 < `ceiling` 1000000 ⇒ 生效上限由单回合上限钳制，预览因此能看到钳制徽标。
 */
export const mockChatRunStatus: Awaited<ReturnType<typeof api.getChatRunStatus>> = {
    runId: PREVIEW_FINGERPRINT_RUN_ID,
    sessionId: PREVIEW_SESSION_ID,
    origin: "user_submission",
    status: "succeeded",
    terminalOutcome: "succeeded",
    errorCode: null,
    leaseExpired: false,
    pendingApprovals: [],
    tokenCount: 13166,
    budgetConsumed: 1262,
    runMaxTokens: 500000,
    runMaxTokensCeiling: 1000000,
    budgetAccounting: "growth",
};

/** 同一块的第二份读数：历史回合（`budgetConsumed` 未记录）—— 预览的两态对照。 */
export const mockChatRunStatusUnrecorded: Awaited<ReturnType<typeof api.getChatRunStatus>> = {
    ...mockChatRunStatus,
    budgetConsumed: null,
    budgetAccounting: null,
    tokenCount: 5952,
};

/**
 * `SessionMonitorPanel` 的 fixture（供 preview 挂真面板量行宽）。
 *
 * 取值刻意取**真实量级**：UUID 36 字符、`errorCode` 用真实码、时间戳用 ISO。
 * 理由：这个面板的 `font-mono` 内容主要是 runId / errorCode / revision 这类**长串**，
 * 若 fixture 用短串，量出来的「不折行」是 fixture 的产物，不是产品的事实。
 *
 * `activity[0]` 非空 ⇒ 面板会把 diagnoseRunId 指向它，预览侧因此同时注入
 * `attemptsFetcher`（返回空 attempts），否则它会去打网络。
 */
export const mockSessionMonitor: SessionMonitorResponse = {
    generatedAt: "2026-11-11T04:30:00.000Z",
    session: {
        id: PREVIEW_SESSION_ID,
        title: "字体栈子集化：等宽第三腿的行宽实量",
        agentPrincipalId: "a1b2c3d4-e5f6-4a7b-8c9d-0e1f2a3b4c5d",
        modelProvider: "openai-compatible",
        modelName: "deepseek-v3.2-exp-20261101",
        providerConnectionId: "conn-0f9e8d7c-6b5a-4f3e-2d1c-0b9a8f7e6d5c",
        connectionRevision: 7,
        createdAt: "2026-11-11T03:10:00.000Z",
        updatedAt: "2026-11-11T04:29:41.000Z",
    },
    activity: [
        {
            runId: "1f0a2b3c-4d5e-4f60-8711-9a0b1c2d3e4f",
            origin: "user_message",
            status: "running",
            createdAt: "2026-11-11T04:29:12.000Z",
            waitingOnRunId: null,
            waitingToolCallId: null,
            leaseExpired: false,
        },
        {
            runId: "2a1b3c4d-5e6f-4071-9822-a0b1c2d3e4f5",
            origin: "tool_call",
            status: "awaiting_approval",
            createdAt: "2026-11-11T04:28:40.000Z",
            waitingOnRunId: "1f0a2b3c-4d5e-4f60-8711-9a0b1c2d3e4f",
            waitingToolCallId: "call_9f8e7d6c5b4a39281706f5e4d3c2b1a0",
            leaseExpired: true,
        },
    ],
    history: {
        windowSize: 20,
        counts: { completed: 18, failed: 2, cancelled: 1 },
        recent: [
            {
                runId: "3b2c4d5e-6f70-4182-9933-b0c1d2e3f4a5",
                origin: "user_message",
                terminalOutcome: "completed",
                errorCode: null,
                createdAt: "2026-11-11T04:10:02.000Z",
                terminalAt: "2026-11-11T04:10:58.000Z",
            },
            {
                runId: "4c3d5e6f-7081-4293-8a44-c1d2e3f4a5b6",
                origin: "tool_call",
                terminalOutcome: "failed",
                errorCode: "PROVIDER_TIMEOUT",
                createdAt: "2026-11-11T04:02:11.000Z",
                terminalAt: "2026-11-11T04:02:44.000Z",
            },
        ],
    },
    readiness: {
        connection: {
            status: "READY",
            lastErrorCode: null,
            lastVerifiedAt: "2026-11-11T04:20:00.000Z",
        },
        agent: {
            status: "ready",
            llmReady: "ready",
            verifiedAt: "2026-11-11T04:20:03.000Z",
            configRevision: "cfg-rev-20261111-0420",
        },
        lastObservedRun: {
            runId: "3b2c4d5e-6f70-4182-9933-b0c1d2e3f4a5",
            terminalOutcome: "completed",
            errorCode: null,
            terminalAt: "2026-11-11T04:10:58.000Z",
        },
    },
    transport: { attemptCount: 12, failedCount: 2, partialCount: 1 },
};

export const LONG_UUID = "9c1f47ab-3d2e-4f81-a6b5-0c7d9e2f4a10";
export const LONG_RUN_ID = "run_9c1f47ab3d2e4f81a6b50c7d9e2f4a10";

// 覆盖「工具卡 / 审批卡 / 原始输出」三类 mono 落点上的**真实长度**：bash 命令行、绝对路径、
// 工具参数 JSON、runId、错误码。取数原则：只用真实形状与真实长度（UUID 36 字符、pnpm 命令、
// POSIX 绝对路径、CP 错误串），不写「看起来很长的假串」—— 假串量出来的折行不代表产品。
// 前 4 张是 POSIX 形态；第 5 张是 Windows 反斜杠形态（边界见该条注释）。
export const mockLongArgsToolCall: ToolCall = {
    id: "tc-long-args",
    runId: LONG_RUN_ID,
    name: "runtime.exec_command",
    arguments: JSON.stringify({
        command:
            "node .tmp/xh/task102/scan-tmp-windows.mjs && rg -n --no-heading -g '*.jsonl' 'tool_call|arguments' H:/zeogit/one/.tmp/xh | head -n 200",
        cwd: "/workspace/A03-xihe/.worktrees/t233-ui-mock/packages/ui",
        timeoutMs: 120000,
        env: { XIHE_E2E_LLM_MODE: "exec_command", XIHE_E2E_SCENARIO: "preview-mono-width-long" },
    }),
    status: "completed",
    result: "scan done: 15317 entries, 3308 files read, 10 hits",
    startedAt: "2026-11-11T05:42:08Z",
    completedAt: "2026-11-11T05:42:19Z",
};

export const mockLongOutputToolCall: ToolCall = {
    id: "tc-long-output",
    runId: LONG_RUN_ID,
    name: "workspace.read_file",
    arguments: JSON.stringify({
        path: "/workspace/A03-xihe/packages/ui/src/preview/mockData.ts",
        offset: 1,
        limit: 2000,
    }),
    status: "completed",
    result: "   1: /**\n   2:  * Mock data for the real-component UI preview (preview.html).\n   3:  *\n   4:  * Every object below is typed against the product types (src/types/*) so the shapes\n   5:  * cannot drift from the real contract while staying 100% offline.\n   6:  */\n   7: import type { AttachmentFile, CredentialSummary, Message, Session } from '../types';\n",
    startedAt: "2026-11-11T05:43:02Z",
    completedAt: "2026-11-11T05:43:05Z",
};

export const mockLongErrorToolCall: ToolCall = {
    id: "tc-long-error",
    runId: LONG_RUN_ID,
    name: "runtime.apply_patch",
    arguments: JSON.stringify({
        patch: "*** Begin Patch\n*** Update File: packages/ui/src/preview/mockData.ts\n@@ export const mockSuccessToolCall @@\n+export const mockLongArgsToolCall: ToolCall = { id: 'tc-long-args' };\n*** End Patch",
    }),
    status: "failed",
    error: "Error: apply_patch rejected (E_PATCH_CONTEXT_MISMATCH): hunk at packages/ui/src/preview/mockData.ts:215 no longer matches; expected context 'export const mockSuccessToolCall' but found 'export const mockLongArgsToolCall'. Retry with a narrower hunk or re-read the file before patching.",
    startedAt: "2026-11-11T05:44:10Z",
    completedAt: "2026-11-11T05:44:12Z",
};

export const mockLongRefusalToolCall: ToolCall = {
    id: "tc-long-refusal",
    runId: LONG_RUN_ID,
    name: "delegate.spawn_worker",
    arguments: JSON.stringify({
        role: "reviewer",
        budget: { max_turns: 24, max_elapsed_seconds: 900, max_tokens: 250000 },
        workspaceId: LONG_UUID,
        correlationId: LONG_RUN_ID,
    }),
    status: "completed",
    refusalCode: "DELEGATION_LIMIT_EXCEEDED",
    startedAt: "2026-11-11T05:45:00Z",
    completedAt: "2026-11-11T05:45:01Z",
};

// Windows 反斜杠形态：**形态样本，不是本产品记录**。内容照抄本地会话转储里的真实工具调用
// （Codex 的 shell 工具审批 JSON；只取内容、不写指针 —— 转储在 gitignored 的 .tmp 下，随时会消失）。
// 它证明：本机真实 tool arguments 里盘符路径就长这样（exe 绝对路径 + 混用分隔符的长命令 + cwd）。
// 它不证明：XH 自己的 exec_command 会产生同样的字段名/字段序 —— 本产品的 Windows 样本仍缺。
export const mockLongWindowsPathToolCall: ToolCall = {
    id: "tc-long-winpath",
    runId: LONG_RUN_ID,
    name: "runtime.exec_command",
    arguments: JSON.stringify({
        command: [
            String.raw`C:\Users\zeoneo\.cache\codex-runtimes\codex-primary-runtime\dependencies\native\powershell\pwsh.exe`,
            "-Command",
            "node Temp/xh-series-watchdog.mjs H:/zeogit/one/A03-xihe/.local/worktrees/api-request-rag/packages/agent 120000 uv run --no-sync pytest tests/unit/test_approval_tool.py tests/unit/test_mcp_client.py -q",
        ],
        cwd: "H:\\zeogit\\one",
        environment_id: "local",
    }),
    status: "completed",
    result: "exit 0",
    startedAt: "2026-11-11T05:46:00Z",
    completedAt: "2026-11-11T05:46:09Z",
};

// 正对照（压力腿可见性）：**单行**超长参数 JSON —— 没有硬换行，折行完全由字宽决定。
// 用途：证明 1.5× 字距压力腿对「break-all 的 pre 块」真的会增行；若这张都不增行，
// 就说明压力腿对这类块失明，chat-long 的「0」必须改写成 n/a。
export const mockLongWrapProbeToolCall: ToolCall = {
    id: "tc-long-wrapprobe",
    runId: LONG_RUN_ID,
    name: "runtime.exec_command",
    arguments: JSON.stringify({
        command:
            "rg -n --no-heading --color never -g '*.ts' -g '*.vue' -g '!node_modules' -e 'data-mono-probe' -e 'measure-mono-width' -e 'letter-spacing' A03-xihe/packages/ui/src A03-xihe/packages/ui/e2e internal/A03-xihe/scripts | sort -u",
        cwd: "/workspace/A03-xihe/packages/ui",
    }),
    status: "completed",
    result: "exit 0",
    startedAt: "2026-11-11T05:50:00Z",
    completedAt: "2026-11-11T05:50:03Z",
};

// 聚合导出：preview 区块一次性渲染全部长串卡；以后加卡只改这一处。
export const mockLongToolCalls: ToolCall[] = [
    mockLongArgsToolCall,
    mockLongOutputToolCall,
    mockLongErrorToolCall,
    mockLongRefusalToolCall,
    mockLongWindowsPathToolCall,
    mockLongWrapProbeToolCall,
];
