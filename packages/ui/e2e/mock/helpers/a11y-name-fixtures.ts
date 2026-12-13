/**
 * task-762 可访问名称快照的常量、面（face）定义与壳/投影路由桩。
 *
 * <p>由 `a11y-name-snapshot.spec.ts` 拆分而来。
 */
import path from "node:path";
import { type Page } from "@playwright/test";
import { expect } from "./mock-test";
import { setupMockAuth, setupMockSessions } from "./auth";
import { setupMockParticipants } from "./session-matrix";
import { installApprovalSSE } from "./approval-sse";
import { pushMockApproval } from "./approval-registry";
import { mockWorkspaceEnvironment } from "../../../src/preview/mock/data/workspaceEnvironment";
import { EXPECT_TIMEOUT_MS, LONG_TIMEOUT_MS } from "../../timeouts";

export const WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";
export const SESSION_ID = "task762-session";
export const AGENT_PRINCIPAL_ID = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee";
export const RUN_ID = "dddddddd-dddd-4ddd-8ddd-dddddddddddd";
export const REQUEST_ID = "11111111-1111-4111-8111-111111111111";

/**
 * Runtime locale SSOT is `zh-Hans` / `en` . Snapshot files keep the historical
 * `zh-CN` / `en-US` keys so existing baselines still parse; the mapping happens at serialization.
 */
export const LOCALES = ["zh-Hans", "en"] as const;
export type Locale = (typeof LOCALES)[number];
export const SNAPSHOT_LOCALE_KEY = { "zh-Hans": "zh-CN", en: "en-US" } as const;

export const UPDATE_BASELINE = process.env.XIHE_A11Y_SNAPSHOT_UPDATE === "1";
export const MOCK_DIR = import.meta.dirname;
/**
 * The upstream evidence directory was archived out of the working tree. xhkit keeps the
 * canonical read-only copy beside the gate, mirroring the gate's own fallback resolver.
 * A baseline is evidence, not a place to rewrite blindly: keep the copy in xhkit and
 * point the spec at the same source the gate reads.
 */
export const BASELINE_DIR =
    process.env.XIHE_A11Y_SNAPSHOT_BASELINE ??
    path.resolve(
        MOCK_DIR,
        "../../../xhkit/src/gates/vendored/evidence/2026-11-22-w2-a11y-name-snapshot/baseline",
    );
export const CURRENT_DIR =
    process.env.XIHE_A11Y_SNAPSHOT_CURRENT ??
    path.resolve(MOCK_DIR, "../../test-results/a11y-name-snapshot");

export const CJK = /[\u4e00-\u9fff]/;
export const CANDIDATE_SELECTOR = 'button, a, input, [role="combobox"]';

export interface NameEntry {
    role: string;
    name: string;
}

export interface CapturedEntry extends NameEntry {
    /** 仅失败信息用：空名元素的定位提示，不写入快照。 */
    detail?: string;
}

export interface FaceSnapshot {
    task: "task-762";
    face: { id: string; label: string };
    /** Snapshot files keep the historical locale keys; runtime locales remain zh-Hans/en. */
    locales: Record<(typeof SNAPSHOT_LOCALE_KEY)[Locale], NameEntry[]>;
}

export interface Face {
    id: string;
    label: string;
    url: string;
    prepare?: (page: Page) => Promise<void>;
    ready: (page: Page) => Promise<void>;
    afterReady?: (page: Page) => Promise<void>;
}

export const approvalEvent = {
    requestId: REQUEST_ID,
    runId: RUN_ID,
    sessionId: SESSION_ID,
    workspaceId: WORKSPACE_ID,
    tool: "request_approval",
    action: "delete file",
    details: "workspace/README.md",
    argumentsHash: "sha256:0000000000000000000000000000000000000000000000000000000000000000",
    expiresAt: new Date(Date.now() + 5 * 60_000).toISOString(),
    state: "pending",
    replayed: false,
    policy: {
        effect: "ask",
        sourceLayer: "workspace",
        matchedRule: null,
        reason: "No matching allow rule",
        mode: "manual",
        actionClass: "delete",
        shape: "structured",
    },
};

export async function bootWorkspaceShell(page: Page): Promise<void> {
    await setupMockAuth(page);
    await setupMockSessions(page, {
        sessions: [{ id: SESSION_ID, title: "a11y names", agentPrincipalId: AGENT_PRINCIPAL_ID }],
        workspaceId: WORKSPACE_ID,
    });
}

export async function serveMembersProjection(page: Page): Promise<void> {
    await page.route("**/api/v1/me/permissions", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                userId: "user-1",
                instanceCapabilities: [],
                instancePermissions: [],
                workspaces: [
                    {
                        workspaceId: WORKSPACE_ID,
                        workspaceRole: "OWNER",
                        workspaceAdmin: true,
                        permissions: ["WRITE_WORKSPACE_CONTENT"],
                    },
                ],
            }),
        }),
    );
    await page.route(`**/api/v1/workspaces/${WORKSPACE_ID}/members**`, (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify([]),
        }),
    );
}

export async function serveWorkspaceEnvironment(page: Page): Promise<void> {
    const environment = mockWorkspaceEnvironment(WORKSPACE_ID);
    await page.route("**/api/v1/workspaces/*/environment", (route) =>
        route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({
                ...environment,
                executionSpec: { status: "assigned", generation: 1, sandboxSpecHash: "task762" },
                runtime: {
                    ...environment.runtime,
                    status: "ready",
                    deviceId: "task762-device",
                    lastHeartbeatAt: "now",
                },
            }),
        }),
    );
}

export async function serveApprovalDeps(page: Page): Promise<void> {
    await page.route("**/api/v1/policy/mode*", (route) => {
        const url = new URL(route.request().url());
        const sessionId = url.searchParams.get("sessionId") ?? SESSION_ID;
        void route.fulfill({
            status: 200,
            contentType: "application/json",
            body: JSON.stringify({ sessionId, mode: "manual", sessionRules: 0 }),
        });
    });
    await installApprovalSSE(page, { sessionId: SESSION_ID, runId: RUN_ID });
}

export const FACES: Face[] = [
    {
        id: "01-session-list",
        // the workspace overview keeps the same sidebar session list/search as a
        // concrete Session, so this face covers both the overview shell and that shared entry.
        label: "① 工作区概览 / 工作区外壳",
        url: `/workbench/${WORKSPACE_ID}`,
        prepare: bootWorkspaceShell,
        ready: async (page) => {
            await expect(page.getByTestId("sidebar")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        },
    },
    {
        id: "02-chat-composer",
        label: "② 聊天 / composer",
        url: `/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`,
        prepare: bootWorkspaceShell,
        ready: async (page) => {
            await expect(page.getByTestId("chat-input")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
        },
    },
    {
        id: "03-to-assignment",
        label: "③ TO 指派（发送栏）",
        url: `/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`,
        prepare: async (page) => {
            await bootWorkspaceShell(page);
            await setupMockParticipants(page, SESSION_ID);
        },
        ready: async (page) => {
            await expect(page.getByTestId("to-targets-bar")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
        },
    },
    {
        id: "04-members",
        label: "④ 成员面板",
        url: `/workbench/${WORKSPACE_ID}/members`,
        prepare: async (page) => {
            await bootWorkspaceShell(page);
            await serveMembersProjection(page);
        },
        ready: async (page) => {
            await expect(page.getByTestId("workspace-members-page")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
        },
    },
    {
        id: "05-settings-provider",
        label: "⑤ 设置（Provider/模型）",
        url: "/settings/user/model-config",
        prepare: bootWorkspaceShell,
        ready: async (page) => {
            await expect(page.getByTestId("provider-hub")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
        },
    },
    {
        id: "06-approval",
        label: "⑥ 审批浮层",
        url: `/workbench/${WORKSPACE_ID}/session/${SESSION_ID}`,
        prepare: async (page) => {
            await bootWorkspaceShell(page);
            await serveApprovalDeps(page);
        },
        ready: async (page) => {
            await expect(page.getByTestId("chat-input")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
        },
        afterReady: async (page) => {
            await pushMockApproval(page, approvalEvent);
            await expect(page.getByTestId("modal-content")).toBeVisible({
                timeout: EXPECT_TIMEOUT_MS,
            });
        },
    },
    {
        id: "07-runtime-environment",
        label: "⑦ 运行状态 / 环境",
        url: `/workbench/${WORKSPACE_ID}/environment`,
        prepare: async (page) => {
            await bootWorkspaceShell(page);
            await serveWorkspaceEnvironment(page);
        },
        ready: async (page) => {
            await expect(page.getByTestId("workspace-environment-heading")).toBeVisible({
                timeout: LONG_TIMEOUT_MS,
            });
        },
    },
    {
        id: "08-login",
        label: "⑧ 首装 / 登录",
        url: "/login",
        ready: async (page) => {
            await expect(page.locator("#identifier")).toBeVisible({ timeout: LONG_TIMEOUT_MS });
        },
    },
];

export interface ExpectedNameDelta {
    /** Exact baseline entry that the current product no longer renders. */
    from?: NameEntry;
    /** Exact current entry that replaces it (or is genuinely new). */
    to?: NameEntry;
}

export type ExpectedFaceDeltas = Partial<
    Record<(typeof SNAPSHOT_LOCALE_KEY)[Locale], ExpectedNameDelta[]>
>;

/**
 * 2026-12-08 : the 2026-11-22 baseline is immutable evidence, so route-scope and
 * accessible-name evolution is accounted for here instead of being papered over with a baseline
 * rewrite. Every entry is exact (role + full name) and counted; a stale `from` throws, and a stale
 * `to` makes the normal diff fail. Anything not listed still fails as drift.
 *
 * Causes:
 * - ①: the workspace overview again shares the sidebar session list/search;
 *   only the two panel-collapse accessible names changed.
 * - ④/⑦: the session list/search stays off these non-session workspace pages.
 * - ②/③/⑥: chat tab/dock consolidation and the composer shortcut hint, plus the
 *   second file-panel toolbar entry.
 * - ⑤: Settings instance IA grew from 15 to 18 entries (8 domains + catalog + 9 ops/security);
 *   the workbench sidebar collapse control was renamed to the global-navigation label.
 */
