/**
 * session branch 夹具：设置面板导航与会话快照读取。
 *
 * <p>由 `session-branch.spec.ts` 拆分而来。
 */
import { execFileSync } from "node:child_process";
import { test, expect, type Page } from "@playwright/test";
import { openContextPanel } from "../../helpers/context-panel";
import { LONG_TIMEOUT_MS } from "../../timeouts";
// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)

test.describe.configure({ mode: "serial", retries: 0, timeout: LONG_TIMEOUT_MS });

/**
 * The branch selector lives outside the chat column's accordion, in
 * the dock `context` tab (`SessionContextPanel`). On desktop the summary row is only
 * the entry point — it emits `open-context-panel` — so the panel has to be opened
 * explicitly; `selectOption` then sees a visible element. `openContextPanel` works
 * in both dock modes (pinned ≥1800 / floating below) and asserts visibility before
 * returning, which replaces the previous "click summary, then check aria-expanded".
 *
 * Mobile has no dock: the summary row still expands in place inside the chat sheet,
 * handled inline further down (see `mobileChatSheet`), which is why this helper is
 * desktop-only.
 */
export async function expandSessionSettings(page: Page): Promise<void> {
    await openContextPanel(page);
    await expect(page.getByTestId("session-branch-select")).toBeVisible({
        timeout: LONG_TIMEOUT_MS,
    });
}

/**
 * session-config 页签的 id **按会话绑定**
 * （`pane:right:session-config:<sid>`，产品侧见
 * `packages/ui/src/features/workspace/lib/panelTabs.ts`）。fork 跳转只换了宿主会话，
 * 右栏里仍是**源会话**的页签 —— run7 `session-branch:127` 就是这么读到
 * `id="session-branch-<源会话>"`、值 `- 分支 617c28e1` 的。
 *
 * 不能复用 `expandSessionSettings`：它的幂等分支只要看到任意一份面板可见就只做芯片
 * 选中校验，识别不出面板属于哪个 sid。这里按**目标 sid** 的完整页签 id 打开/聚焦；
 * 页签在 overflow（条带上没有芯片）或右栏收起时，走中栏「+」的同一条产品入口 ——
 * `openDockTab` 对已开 id 只聚焦、不开第二份。
 */
export async function focusSessionConfigTab(page: Page, sessionId: string): Promise<void> {
    const tabId = `pane:right:session-config:${sessionId}`;
    const chip = page.getByTestId(`dock-tab-${tabId}`);
    if ((await chip.count()) === 0) {
        await page.getByTestId("workspace-container-plus-main").click();
        const item = page.getByTestId("workspace-add-item-session-config");
        await item.waitFor({ state: "visible", timeout: LONG_TIMEOUT_MS });
        await item.click();
        await expect(item, "中栏「+」选中会话设置后浮层应关闭").toBeHidden({
            timeout: LONG_TIMEOUT_MS,
        });
    } else if ((await chip.getAttribute("aria-selected")) !== "true") {
        // 芯片只做选中，无 toggle 副作用。
        await chip.click();
    }
    // 既有产品锚点（SessionContextPanel.vue 的分支选择器 id）：只认目标会话的面板。
    // 用属性选择器而不是 `#id`：session id 理论上可含冒号（panelTabs 的解析也按整段收）。
    await expect(
        page.locator(`[data-testid="session-branch-select"][id="session-branch-${sessionId}"]`),
    ).toBeVisible({ timeout: LONG_TIMEOUT_MS });
}

export function readSessionSnapshot(sessionId: string): {
    id: string;
    kind: string | null;
    workspaceId: string;
    userId: string;
    agentPrincipalId: string;
    agentPermissionsSnapshot: unknown;
    spawnedFromSessionId: string | null;
    spawnedFromRunId: string | null;
    branchCount: number;
    messageCount: number;
    fileCount: number;
    chatRunCount: number;
    historyCount: number;
    files: Array<{ id: string; messageId: string }>;
    seedPayload: { summary_seed: { messages: unknown[] } } | null;
} {
    const container = process.env.XIHE_E2E_PG_CONTAINER,
        database = process.env.XIHE_E2E_PG_DATABASE;
    const dbUser = process.env.XIHE_E2E_PG_USER;
    if (!container || !database || !dbUser) {
        throw new Error(
            "isolated PostgreSQL fixture metadata is unavailable; run through scripts/e2e-host.mjs",
        );
    }
    if (!/^[0-9a-f-]{36}$/i.test(sessionId)) throw new Error("unexpected Session id");
    // 会话身份由 PRIMARY 参与者行承载（`sessions.agent_principal_id` 列不存在），
    // 改读 PRIMARY 参与者行 —— 与 CP 的 `SessionViews.toView` / `SessionParticipantRepository
    // .primaryPrincipalId` 同源。**不置 null**：这份快照要和 fork 事件 seedPayload 对照，null 会让
    // 对照失去意义（无 PRIMARY 时列本来就该是 null，等同旧列语义）。
    const sql =
        `SELECT jsonb_build_object(` +
        `'id', s.id, 'kind', s.kind, 'workspaceId', s.workspace_id, 'userId', s.user_id, ` +
        `'agentPrincipalId', (SELECT p.principal_id FROM session_participants p ` +
        `WHERE p.session_id = s.id AND p.role = 'PRIMARY'), ` +
        `'agentPermissionsSnapshot', s.agent_permissions_snapshot, ` +
        `'spawnedFromSessionId', s.spawned_from_session_id, 'spawnedFromRunId', s.spawned_from_run_id, ` +
        `'branchCount', (SELECT count(*) FROM session_branches WHERE session_id = s.id), ` +
        `'messageCount', (SELECT count(*) FROM messages WHERE session_id = s.id), ` +
        `'fileCount', (SELECT count(*) FROM files WHERE session_id = s.id), ` +
        `'chatRunCount', (SELECT count(*) FROM chat_runs WHERE session_id = s.id), ` +
        `'historyCount', (SELECT count(*) FROM chat_run_history h JOIN chat_runs r ON r.id = h.run_id WHERE r.session_id = s.id), ` +
        `'files', COALESCE((SELECT jsonb_agg(jsonb_build_object('id', f.id, 'messageId', f.message_id) ` +
        `ORDER BY f.created_at) FROM files f WHERE f.session_id = s.id), '[]'::jsonb), ` +
        `'seedPayload', (SELECT payload FROM context_events WHERE session_id = s.id ` +
        `AND event_type = 'session.forked' ORDER BY sequence DESC LIMIT 1)` +
        `)::text FROM sessions s WHERE s.id = '${sessionId}'::uuid`;
    const output = execFileSync(
        process.platform === "win32" ? "docker.exe" : "docker",
        ["exec", container, "psql", "-X", "-A", "-t", "-U", dbUser, "-d", database, "-c", sql],
        { encoding: "utf8", timeout: LONG_TIMEOUT_MS, windowsHide: true },
    ).trim();
    if (!output)
        throw new Error(`Session ${sessionId} was not found in the isolated PostgreSQL fixture`);
    return JSON.parse(output) as ReturnType<typeof readSessionSnapshot>;
}
