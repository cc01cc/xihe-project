/**
 * mock 车道的夹具选项与线格式类型（纯类型，无运行时代码）。
 *
 * <p>由 `helpers/auth.ts` 拆分而来；入口与注册顺序的说明见 auth.ts 头注释。
 */
import { type SessionProjectionOptions } from "./session-projections";
import { type WorkspaceStreamScenario } from "./context-events";

export interface MockSSEStream {
    tokens: string[];
    usage?: {
        inputTokens: number;
        outputTokens: number;
        cost?: number;
        source: string;
    };
    retryTokens?: string[];
    /**
     * 给本流的每个事件盖 `participantId`（多主体线程证据用）。wire 契约里
     * 每条事件都带产出主体（openapi.yaml 的 event envelope）；夹具不盖这个字段时 UI **正确地**不渲染
     * 身份行 —— 所以「谁产出的」必须由夹具显式给，UI 不猜。
     *
     * 也接受 `string[]`，按「第 N 次 `POST /api/v1/chat`」轮换取用。
     * 「代发身份」入口不存在，混主体线程只能由服务端按 TO 目标归因；
     * 单值形态会让「第二轮换成另一个主体」在多主体证据里不可能成立（这不是产品缺陷）。
     * 给数组时最后一轮之后保持末值。
     */
    participantId?: string | string[];
    /**token 之后补一个 `tool_call`（过程行/工具卡的 actor 徽标证据）。 */
    toolCall?: { tool: string; toolCallId?: string; arguments?: unknown };
    errorAfterTokens?: {
        code: string;
        detail: string;
        retryable?: boolean;
        /**Exhausted run-budget dimension relayed by the CP. */
        dimension?: "turns" | "elapsed" | "tokens";
        outcome?: string;
    };
    delayMs?: number;
    holdOpen?: boolean;
}

export interface MockAuthOptions {
    /**
     * 聊天流（`GET /api/v1/events?sessionId=…`）的桩形态：
     * - **省略（默认）**：装**永不关闭**的空流（`installChatSessionEventStream`）。真实 CP 这条流
     * 就是长连接；有限体桩会让客户端 `isConnected` 恒 false ⇒ `SSEStream.handleSend`
     *   只 `console.warn` 就 return ⇒ **`POST /api/v1/chat` 一次都不发**，而"忘了传 sse"的
     *   发送用例会静默变成一个空测试（点发送、界面无反应、只要不断言 wire 就照样绿）。
     * - 对象：装可按 token/usage/error 驱动的轮次流（既有行为，一字未改）。
     * `false`：**一次性 `retry: 5000` 有限体**。需要「连接不建立」或靠
     *   `page.on("request")` 观察这条 URL 的 spec 必须显式选它 —— in-page `fetch` 覆盖
     *   不会在网络上留下 request 事件。
     *
     * 全局对照测量也可用 `XH_FIXTURE_CHAT_EVENTS=finite`（形态照 `XH_FIXTURE_WORKSPACE_EVENTS`）。
     */
    sse?: MockSSEStream | false;
    /**
     * Extra workspace fields merged into both workspace seeds
     * (localStorage + sessionStorage), e.g. `roots` for the grouped file tree.
     * Fields the caller does not set keep the existing fixture values.
     */
    workspace?: Record<string, unknown>;
    /**
     * `true` ⇒ **seed 不注入 `roots`**，工作区 roots 必须从 wire 来
     * （需要固定多根数据的 spec 自己 `page.route` 给 `GET /api/v1/workspaces/{id}`）。
     *
     * 默认 `false`，即「合并进两个 seed」的语义。
     * 这个开关存在的唯一理由：roots 从 seed 来的时候，`normalizeWorkspaceRoots` 那条映射
     * **根本没被走到** —— 把它整行注释掉，多根用例照样绿（判别力 = 0）。
     */
    rootsFromWire?: boolean;
    /**
     * `GET /api/v1/workspaces`（**列表**）的响应体，默认 = 与 seed 同源的单工作区。
     *
     * <p>为什么必须有它：左栏按**工作区分组**，页面要的是列表；只桩详情不够：
     * 列表请求会落到通配
     * `/api/v1/**` 那条兜底 ⇒ 拿到 `200 {}` ⇒ 左栏渲染成「还没有工作区」⇒ 会话列与正文永不挂载。</p>
     *
     * <p><b>不要把它写成「修复了 N 条红」</b>：因果链必须逐条验证 —— 同一条 spec 在不同兜底上
     * 会给出不同读数（有 404 兜底时红、撤掉后全绿），两读不可直接归因。
     * 本夹具只断言一条事实：**列表端点没有桩**（`git grep` 可核）。</p>
     *
     * <p>多工作区用例传数组（条数 = 期望的分组数）；**不要**写成「数组或 `{items:[]}` 都收」的宽松桩 ——
     * 生产返回的就是裸数组（`ApiWorkspace[]`，`src/composables/api.ts` 的 `listWorkspaces()`）。</p>
     */
    workspaceList?: Array<Record<string, unknown>>;
    /**
     * 四类会话投影默认挂（形状照抄真实 CP 响应）。传 `false` 关掉，用于极少数要断言
     * "投影不可用"降级路径的用例；传对象可覆盖参与者花名册 / capabilities。
     */
    projections?: SessionProjectionOptions | false;
    /**
     * `/settings/data`、凭据面板这类**有 atom** 的页按能力投影决定是否挂载主体
     * （`SettingsPermissionGate` 的 `atom-denied` 只留 403 卡片，不渲染控件）。夹具用户默认**零能力**，
     * 所以「导出/导入按钮在」「保留期清理控件在」这类用例必须显式授予能力，否则看到的是 403 视图
     * ——那是另一条用例（权限门）该断言的东西，不该让功能用例替它红。
     */
    capabilities?: Record<string, boolean>;
    /**
     * `GET /api/v1/me/permissions` 的**原子面覆盖**（默认 = 本文件的 `PERMISSION_ATOMS` 全量）。
     *
     * 不传 ⇒ 全量原子，既有 spec 不受影响。要验「缺某个原子 ⇒ 入口应隐藏/置灰」的
     * 用例必须显式传 `permissionAtomsWithout("MANAGE_ROLES")` 这样的清单，否则那句话在夹具层是假的。
     */
    permissionAtoms?: ReadonlyArray<{ actionClass: string; resource: string }>;
    /**
     * 工作区角色与 `workspaceAdmin`（默认 `WS_OWNER` / `true`，即全权限主体）。
     * 角色名用 CP 的 canonical 值（`SystemGrantPresetCatalog.WS_OWNER|WS_EDITOR|WS_VIEWER`），不自造别名。
     */
    workspaceRole?: "WS_OWNER" | "WS_EDITOR" | "WS_VIEWER";
    /**
     * 成组的能力/角色预设 —— 让「缺能力」用例有一个自洽的起点（见 `CAPABILITY_PRESETS`）。
     * 传了它之后，显式的 `capabilities` / `permissionAtoms` / `workspaceRole` / `workspaceAdmin`
     * 仍按字段覆盖预设值；不传则一切照旧。
     */
    capabilitiesPreset?: "instanceAdmin" | "owner" | "editor" | "viewer" | "none";
    workspaceAdmin?: boolean;
    /**
     * 工作区事件流（`GET /api/v1/workspaces/{id}/events`）的桩形态。
     * - `"stream"`（默认）：in-page `window.fetch` 覆盖返回**永不关闭**的流
     *   （`installWorkspaceEventStream`）。真实 CP 就是长连接，有限体会让客户端恒速重连
     * —— 实测恒速重连可达 101 次 / 30 s。
     * - `"off"`：不装 in-page 桩，请求照旧走 `page.route`（网络层）。**只有两类 spec 需要**：
     *   ① 自己用 `page.route` 给这条 URL 回非 200（如 429 上限提示）—— in-page 桩会抢在前面把
     * 它盖掉；② 靠 `page.on("request")` 观察这条 URL 是否被请求。这类 spec 里会保留一次性
     * 有限体（含它的重连 churn），属**已知代价**。
     */
    workspaceEvents?: "stream" | "off";
    /**
     * 显式指定工作区事件流的**关流场景**（见 `WorkspaceStreamScenario`）。
     *
     * 为什么要能显式传：环境变量 `XH_FIXTURE_SSE_SCENARIO` 只在测量时设，忘了设的用例会
     * 悄悄跑在 `hold`（永不关流）上 —— 那种绿不携带信息。重连退避用例必须把场景**写进代码**。
     */
    workspaceEventsScenario?: WorkspaceStreamScenario;
}

export interface MockSessionRecord {
    id: string;
    title: string;
    agentPrincipalId?: string | null;
    /**
     * 会话投影里的 provider 绑定。**发送路径的前提** ——
     * `ChatPanel.guardProviderBinding` 先看会话行的 `providerConnectionId`，
     * 没有就回落 `POST /sessions/{id}/bind-defaults`，而 mock 车道**不会重放**被拦下的消息
     * （实测：只有 toast，没有 `POST /chat`、没有气泡）。
     * ⇒ 夹具要让"能发送"这件事**不需要时序**：直接让投影自带绑定，而不是桩 bind-defaults 再等重放。
     */
    providerConnectionId?: string | null;
    createdAt?: string;
    updatedAt?: string;
    /**
     * 会话的**归属工作区**。多工作区夹具（左栏按工作区分组、A→B 切换）必须逐会话写死：
     * 不写就会被 `MOCK_DEFAULT_WORKSPACE_ID` 静默归到 A（跨工作台切会话的假绿就是这么造出来的
     * —— 「B 组的会话」其实是 A 的会话，点开就是真实 CP 不会有的 `/workspace/B/session/<A 的会话>`，
     * 生产里那是 404）。
     */
    workspaceId?: string;
}

export interface MockSessionOptions {
    sessions?: MockSessionRecord[];
    /**
     * 独立会话（`workspace_id IS NULL`）。它们走
     * `GET /sessions?scope=workspaceless`，与 `sessions`（工作区作用域）是**两份**数据，
     * 不是一份里挑 null —— 后者会让「不带 scope 逐字节不变」这条契约在夹具里就破掉。
     */
    workspacelessSessions?: MockSessionRecord[];
    /** 未逐会话声明时给所有 `sessions` 用的工作区（等价于整体声明）。 */
    workspaceId?: string;
    /**
     * **混合形态**（既有声明了 `workspaceId` 的会话、又有没声明的）在默认口径下会
     * 被静默归到 A。默认只 `console.warn` 点名（大量既有 spec 靠隐式默认，不能一刀切）；
     * 传 `true` 则**直接抛** —— 新写的多工作区夹具应当用它，让「忘了写 workspaceId」当场红。
     */
    strictSessionWorkspaces?: boolean;
    messages?: Record<string, Array<Record<string, unknown>>>;
    createSession?: boolean;
    /**
     * 四类会话投影（derived-state / follow-ups / commands / participants）**默认挂**，
     * 因为它们不桩就是真 404 + console error（夹具缺口，会让 "0 console error" 门禁假红）。
     * - 传对象 = 覆盖参与者花名册 / capabilities；
     * - 传 `false` = 不挂（极少数要断言"投影不可用"降级路径的用例）；
     * - 想只覆盖其中一条：在本函数**之后**再 `page.route`（后注册优先）或 `route.fallback()`。
     */
    projections?: SessionProjectionOptions | false;
}
