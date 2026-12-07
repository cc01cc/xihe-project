import type { Route } from "@playwright/test";
import { recordFixtureHint } from "./fixture-hints";

/**
 * task-59：`GET /api/v1/workspaces/{id}` 的**唯一来源**。
 *
 * ## 为什么要有这个文件
 * 旧夹具在 `auth.ts` 里自编 `{ id, name, status: "ready" }` —— 没有信封、没有 `roots`，
 * 14 个 wire 字段只有 2 个。后果不是"响应不对"，而是**产品代码里那条映射从来没被走到**：
 * 把 `normalizeWorkspaceRoots` 整行注释掉，多根用例照样绿（判别力 = 0）。
 *
 * ## 为什么不是"放行给 mock 服务器"
 * mock 车道默认 `XIHE_UI_MOCK_API=0`（`e2e/helpers/chain.ts#mockApiEnvFor` 只对 `preview` 回 `1`）
 * ⇒ `src/preview/mock/api-server.ts` 的中间件**根本没挂**，`route.fallback()` 只会掉到 dev proxy
 * 的真 CP 上（实测 401）。要放行到插件，得换整条车道的数据面 —— 那是 `task-339`，不在本卡。
 *
 * ## 这个来源能证明什么、不能证明什么（D-1185）
 * 能：UI 能从一份**形状完整**的信封里正确读出 `roots` 并归一化。
 * 不能：真实 CP 返回的信封就是这 14 个字段 —— 后者归真栈窗口与 PLAN-0763 A+ 生成腿。
 *
 * ## 自造 id 的 spec 必须自补桩（task-118 / 2026-11-15）
 *
 * `KNOWN_WORKSPACE_IDS` 是**封闭表**（`D-1178`：泛化匹配会让 mock 车道永远验不了「访问不存在的工作区 ⇒ 404」）。
 * 所以 spec 若用一个**自己编的** workspace id，`GET /api/v1/workspaces/<id>` 会**静默 404**，
 * 而 404 的后果离报错点很远：`stores/auth.ts#hydrateWorkspace` 的 catch 会清掉页签上下文 ⇒ 工作区为 null
 * ⇒ 页面不渲染 ⇒ 一片连锁红（实测形状：`task-75` 的 `approval.spec.ts` 23 条红全红在 `chat-input` 找不到，
 * 每条另带 2 条 console 404）。**自补桩的最小形态**（形状仍由本文件的 `workspaceWire()` 单点供给）：
 *
 * ```ts
 * const pattern = "**" + "/api/v1/workspaces/" + CUSTOM_ID;   // glob 故意拆写，理由见下方 ⚠️
 * await page.route(pattern, (route) =>
 *     route.fulfill({
 *         status: 200,
 *         contentType: "application/json",
 *         body: JSON.stringify({ workspace: workspaceWire({ id: CUSTOM_ID }) }),
 *     }),
 * );
 * ```
 *
 * ⚠️ 本文件是**块注释**：把 glob 的 `**` 与路径的 `/` 直接连写会**提前闭合注释**
 * （`task-66` 事故族：整条 mock 车道加载失败、`playwright --list` 归零）。上面的 `"**" + "/api/…"`
 * 是故意拆开的，别"顺手整理"成一行。
 */

/** wire 字段清单与 `src/composables/api.ts` 的 `WORKSPACE_WIRE_FIELDS` 同序同集合。 */
export interface WorkspaceWire {
    id: string;
    name: string;
    description: string | null;
    ownerId: string;
    storageBackend: string;
    storageRef: string | null;
    storageMode: "managed_import" | "direct_attach";
    hostPath: string | null;
    defaultWorkingRootId: string | null;
    roots: Array<{
        id: string;
        alias: string | null;
        position: number;
        path?: string | null;
    }>;
    executionMode: "windows-host";
    workspaceRole: "OWNER" | "EDITOR" | "VIEWER" | null;
    canWrite: boolean;
    createdAt: string;
    updatedAt: string;
}

/**
 * task-2091: every workspace now carries an explicit default working root. The mock lane
 * already seeds one tree (`xihe-mock-filetree`), so the default workspace must declare the
 * matching root instead of relying on a positional `roots[0]` fallback (which product code
 * deliberately removed). Tests that need multiple roots override `roots` through
 * `fulfillWorkspaceDetail` / their own stub.
 */
export function defaultWorkingRoot(id: string, hostPath: string | null = null) {
    return { id, alias: null, position: 0, path: hostPath };
}

/**
 * 默认工作区（单根 ⇒ 文件树保持扁平，与改造前的画面一致）。
 * The default root id equals the workspace id, matching the CP's legacy single-root
 * projection (and plan0639's primary root fixture). Callers that pass `roots` still get
 * `defaultWorkingRootId = roots[0].id` unless they override it explicitly.
 */
export function workspaceWire(overrides: Partial<WorkspaceWire> = {}): WorkspaceWire {
    const id = overrides.id ?? "11111111-1111-4111-8111-111111111111";
    const hostPath = overrides.hostPath ?? null;
    const roots = overrides.roots ?? [defaultWorkingRoot(id, hostPath)];
    const defaultWorkingRootId =
        overrides.defaultWorkingRootId !== undefined
            ? overrides.defaultWorkingRootId
            : (roots[0]?.id ?? null);
    return {
        id,
        name: "Mock Workspace",
        description: null,
        ownerId: "user-1",
        storageBackend: "direct",
        storageRef: null,
        storageMode: "direct_attach",
        hostPath,
        defaultWorkingRootId,
        roots,
        executionMode: "windows-host",
        workspaceRole: "OWNER",
        canWrite: true,
        createdAt: "2026-11-01T09:00:00Z",
        updatedAt: "2026-11-11T09:00:00Z",
        ...overrides,
    };
}

/**
 * 只有这些 id 算"我们有这个工作区"，其余一律 404 ——
 * 泛化匹配会让 mock 车道永远无法验"访问不存在的工作区应当 404"（D-1178）。
 */
export const KNOWN_WORKSPACE_IDS = [
    "11111111-1111-4111-8111-111111111111",
    "ws-1",
    "slice-b",
    "ws-new",
    "9f8e7d6c-5b4a-4321-8fed-cba987654321",
] as const;

export interface WorkspaceDetailOptions {
    /** 覆盖默认 wire 字段；`roots` 走这里就是"从 wire 来的多根"。 */
    workspace?: Partial<WorkspaceWire>;
    /** 未知 id 的响应（默认 404 信封，与 CP 的 WORKSPACE_NOT_FOUND 同形）。 */
    unknownIdStatus?: number;
}

/**
 * 在**网络层**回 `GET /api/v1/workspaces/{id}`。
 *
 * 注册顺序：Playwright 后注册优先，所以 spec 应当**在 `setupMockAuth` 之后**调用本函数来覆盖默认值。
 */
export async function fulfillWorkspaceDetail(
    route: Route,
    requestedId: string,
    options: WorkspaceDetailOptions = {},
): Promise<void> {
    if (!(KNOWN_WORKSPACE_IDS as readonly string[]).includes(requestedId)) {
        // task-118 ②：404 **必须自解释**。否则红点只会出现在「页面为什么没渲染」那一层
        // （`task-75`：23 条红全红在 `chat-input` 找不到），而真因是夹具没有这个工作区。
        // 语义不变：状态码仍 `404`（可被 `unknownIdStatus` 覆盖）、`code` 仍 `WORKSPACE_NOT_FOUND`，
        // 只是在 `detail` 末尾追加一句可读原因，并把同一句登记给 `page-failures.ts` 的 `>=400` 通道。
        const hint =
            "mock 夹具：该 id 不在 KNOWN_WORKSPACE_IDS（D-1178 只让登记过的 id 存在），本 spec 也未自补桩；" +
            "自造 id 必须自补桩 —— 见 helpers/workspace-fixture.ts 头注释「自造 id 的 spec 必须自补桩」";
        recordFixtureHint(route.request().url(), `WORKSPACE_NOT_FOUND: ${hint}`);
        await route.fulfill({
            status: options.unknownIdStatus ?? 404,
            contentType: "application/problem+json",
            body: JSON.stringify({
                code: "WORKSPACE_NOT_FOUND",
                detail: `No workspace ${requestedId}（${hint}）`,
            }),
        });
        return;
    }
    await route.fulfill({
        status: 200,
        contentType: "application/json",
        body: JSON.stringify({
            workspace: workspaceWire({ id: requestedId, ...options.workspace }),
        }),
    });
}
