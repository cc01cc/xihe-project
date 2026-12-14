/**
 * mock 车道的固定夹具：身份/权限原子/能力预设/配置域/会话线格式。
 *
 * <p>由 `helpers/auth.ts` 拆分而来；入口与注册顺序的说明见 auth.ts 头注释。
 */
import { MOCK_VALUES } from "../../../src/preview/mock/data/mockValues";
import { type MockSessionRecord } from "./auth-types";

/**
 * 构造一条**能走完发送路径**的会话记录（投影自带 provider 绑定）。
 *
 * <p>用法：`setupMockSessions(page, { sessions: [sendableSession({ id, title })] })` ——
 * 之后按 Enter 就会真发 `POST /api/v1/chat`、乐观气泡上屏、输入框被清空；**不需要**
 * `bind-defaults` 桩，也不依赖「被拦下的消息会被重放」这个产品内部时机（mock 车道没有）。</p>
 *
 * <p>反向控制：同一条会话去掉 `providerConnectionId`（默认值就是 null）⇒ 发送被
 * `guardProviderBinding` 拦下，不会出现 `POST /chat`。判据见
 * 同目录的「可发送会话夹具」用例。</p>
 */
export function sendableSession(session: MockSessionRecord): MockSessionRecord {
    return { providerConnectionId: MOCK_PROVIDER_CONNECTION_ID, ...session };
}

export const MOCK_ROOT_BRANCH_ID = "00000000-0000-4000-8000-000000000001";
/**夹具默认 provider 连接 id（只用于"看起来已绑定"的投影，不对应真实连接）。 */
const MOCK_PROVIDER_CONNECTION_ID = "conn-mock-sendable";
/** Default bound Agent principal for fixture Sessions (see `setupMockSessions`). */
export const MOCK_BOUND_PRINCIPAL_ID = "00000000-0000-4000-8000-0000000000a1";
export type MockBranch = {
    branchId: string;
    parentBranchId: string | null;
    forkPointMessageId: string | null;
    forkPointRunId: string | null;
    createdAt: string;
};

/**
 * `SessionMonitorResponse` 的最小合法体（形状照抄 `screenshots.spec.ts` 的同一桩）。
 * `history` / `readiness` 是产品渲染的必需投影（`SessionMonitorPanel` 读 `data.history.recent`），
 * 给 `{}` 会在面板里抛 "reading 'recent'"。
 */
export function sessionMonitorResponse(): Record<string, unknown> {
    const now = new Date().toISOString();
    return {
        generatedAt: now,
        session: {
            id: "test-session",
            title: "Mock Session",
            agentPrincipalId: null,
            modelProvider: null,
            modelName: null,
            providerConnectionId: null,
            connectionRevision: null,
            createdAt: now,
            updatedAt: now,
        },
        activity: [],
        history: { windowSize: 20, counts: {}, recent: [] },
        readiness: {
            connection: null,
            agent: {
                status: "unknown",
                llmReady: "unknown",
                verifiedAt: null,
                configRevision: "0",
            },
            lastObservedRun: null,
        },
        transport: { attemptCount: 0, failedCount: 0, partialCount: 0 },
    };
}

/**mock 工作区的固定 id（形状合法 UUID，不是随机值）。 */
export const MOCK_WORKSPACE_ID = "11111111-1111-4111-8111-111111111111";

/**
 * 实例配置域夹具（`GET /api/v1/config/{domain}` 的 string map）。
 *
 * <p>**为什么需要**：缺桩时页面壳一挂载就吃 404 ⇒ 整条用例红在
 * `mock-test.ts:70` 的「无意外浏览器侧失败」上（实测 22 条新红里 21 条的**正文断言全过**）。</p>
 *
 * <p>**形状来源**：键规则照 `src/preview/mock/api-server.ts` 的 `entriesFor()`（非字符串值序列化成
 * JSON 字符串）；值取自 `src/preview/mock/data/mockValues.ts` 的同名域（该表对过真实 CP）。
 * 这里只搬**面板首屏会读**的键，未搬的键语义等价于「该键未配置」。</p>
 *
 * <p>域集固定为 9 个（`stores/config.ts` 的 `INSTANCE_DOMAINS`）：`llm-provider` / `context-policy` /
 * `api-request-templates` / `agent-runtime` 都并入 `model-config`，`agent-templates` 并入 `agent-config`。
 * `model-config.templates` 仍是 **JSON 字符串**，
 * 这里给 `"[]"` = 未发布任何模板（合法空集），**不虚构模板对象**。</p>
 */
export const INSTANCE_CONFIG_FIXTURES: Record<string, Record<string, unknown>> = {
    // model-config = llm-provider + context-policy + api-request-templates 三域的并集；
    // agent-config = agent-runtime + agent-templates。内容直接取预览 mock 的真值表
    // （`src/preview/mock/data/mockValues.ts`，1411 已按并域 schema 更新），不在 e2e 侧再写一份字面量，
    // 避免同一份域数据两处漂移。`templates` 给空串 "[]"，即模板空态。
    "model-config": { ...MOCK_VALUES["model-config"], templates: "[]" },
    "agent-config": MOCK_VALUES["agent-config"],
    "agent-profile": { userName: "xihe-operator" },
    "approval-policy": {
        mode: "manual",
        askActionClasses: ["file.write", "shell.exec", "network.egress"],
    },
    embedding: {
        model: "text-embedding-3-small",
        dimensions: 768,
        "profile.providerId": "openai",
        "profile.connectionKey": "conn-embed-primary",
        "profile.model": "text-embedding-3-small",
    },
    "job-policy": { defaultTimeoutSecs: 3600, maxTimeoutSecs: 86400 },
    // 出站白名单域（CP `ProviderEgressConfigReader` 三键；前端 schema 见
    // `src/components/settings/configLayerPanelSchemas.ts:146-164`）。空集 = 只允许默认行为，
    // 与「预览账号没配过出站白名单」的真实形态一致，不编造主机名。
    "provider-egress": { allowedHosts: "", allowLoopback: false, allowPrivate: false },
    rag: { chunkSize: 512, chunkOverlap: 64, topK: 6, minScore: 0.35 },
    "user-preference": { theme: "dark", language: "zh-CN" },
    logging: {
        logLevel: "INFO",
        levelCp: "INFO",
        levelAgent: "INFO",
        levelRuntime: "INFO",
        levelUi: "INFO",
    },
};

/**
 * `GET /api/v1/me/permissions` 的权限原子投影。
 *
 * <p>形状照 `src/preview/mock/data/previewPermissions.ts` 的 `mockPermissionProjection()`：
 * `userId` / `instanceCapabilities` / `instancePermissions` / `workspaces` 四字段。原子取
 * `PREVIEW_PERMISSION_ATOMS` 里**产品真的会判**的那几条；角色名用 CP 的 canonical `WS_OWNER`
 * （`SystemGrantPresetCatalog.WS_OWNER`），不自造别名。</p>
 */
export const PERMISSION_ATOMS = [
    { actionClass: "MANAGE_ROLES", resource: "*" },
    { actionClass: "MANAGE_AGENT_PRINCIPALS", resource: "*" },
    { actionClass: "MANAGE_ORG_UNITS", resource: "*" },
    { actionClass: "MANAGE_ORG_UNIT_MEMBERS", resource: "*" },
    { actionClass: "READ_ORG_UNIT_MEMBERS", resource: "*" },
    { actionClass: "MANAGE_INSTANCE_CONFIG", resource: "*" },
    { actionClass: "MANAGE_WORKSPACE_DEFAULT_CONFIG", resource: "*" },
    { actionClass: "VIEW_INSTANCE_AUDIT", resource: "*" },
    { actionClass: "MANAGE_SKILL_LIBRARY", resource: "*" },
    /**
     * `MANAGE_WORKSPACE_POLICY`: CP's tool-face classifier
     * (`PolicyController.isAdmin()`) gates BOTH the instance and workspace
     * classifier on this instance-scope action atom. Omitting it from the
     * shared word list made `/resources/tool-faces` always render its
     * read-only banner, even for the `instanceAdmin` preset.
     */
    { actionClass: "MANAGE_WORKSPACE_POLICY", resource: "*" },
    /**
     * 实例层**读面**原子。缺它时夹具层任何用户都没有
     * `READ_INSTANCE_CONTENT` ⇒ `SettingsDomainView` 的实例层域页在 mock 车道**恒 403**
     * （判据见 `src/views/settings/SettingsDomainView.vue:86-92`：`selfPermissionsStatus==="ready" &&
     * !canReadInstanceContent` ⇒ `SettingsForbiddenView`）。缺原子时，「非管理员看到 403」这类用例
     * 会**因为缺原子而绿**，与该用例自称的语义不一致（假绿）。
     *
     * 词表口径「产品真的会判的那几条」：这条就是。**它是实例作用域**，所以不进 owner/editor/viewer 预设。
     */
    { actionClass: "READ_INSTANCE_CONTENT", resource: "*" },
    /**
     * 实例层**写面**原子。与上一条 READ 同族：实例层的写面判据是动作原子 `WRITE_INSTANCE_CONTENT`
     * （不是能力位 `isInstanceAdmin`）：
     * `src/views/settings/SettingsDomainView.vue:66/354-357`（缺它 ⇒ 页面只读 + 点名该原子）、
     * `src/views/settings/DataControlsView.vue:46`（`canImport` 同原子）、`ConfigDomainPanel.vue:760`
     * （`!readonly && field.type==='select'` 才渲染 `config-select-*`）。
     *
     * 缺它的后果：实例层域页字段退化成只读、`config-select-*` 整块不存在、
     * 数据页 403 连「导入」按钮都没有。个别 spec 曾局部补过前提，这里收口到词表，
     * 让「用共享夹具 ⇒ 实例管理员真的能写」这条前提**显式且唯一**。
     *
     * **它是实例作用域**（同 READ）⇒ 进 `INSTANCE_SCOPE_ATOMS`，不进 owner/editor/viewer 预设。
     */
    { actionClass: "WRITE_INSTANCE_CONTENT", resource: "*" },
    /**
     * **工作区**写面原子。实例写原子（上一条）不覆盖它，缺它是另一类缺口 ——
     * 后果同族但对象不同：投影可用时 `canWriteWorkspace` **只看这一条通配原子**
     * （`src/stores/auth.ts:256-258`；`:205` 常量、`:212-221` 的「只认通配资源」注释），
     * 于是「用共享夹具 ⇒ 工作区写面可写」这条前提在夹具层**从来不成立**：
     * `WorkspaceMcpPanel.vue:240` 的 textarea 恒 `disabled`、`:245` 的保存按钮整块不渲染；
     * 同源判据还牵动 `WorkspaceView.vue:519/524`（`data-can-write`）、`ScheduledTasksView.vue:304/394`、
     * `FileTreePanel.vue:244`、`SessionPolicyControls.vue:33`、`SessionParticipantsPanel.vue:76`。
     *
     * 与实例写原子的**分层差异**（别抄错）：这条是**工作区作用域**，所以
     * ① 不进 `INSTANCE_SCOPE_ATOMS`（那组的语义是「不属于工作区的实例原子」，owner 预设要排它）；
     * ② owner 预设（`CAPABILITY_PRESETS.owner`）**应当**带上它 —— 工作区属主本来就能写本工作区内容；
     * ③ editor 预设早就显式给了它，两处必须同形（否则预设名与内容不符）。
     *
     * 找不到「写能力」时**不要**靠「夹具默认不给」来表达 —— 那会把只读态伪装成缺配置：
     * 要只读态请显式 `permissionAtomsWithout("WRITE_WORKSPACE_CONTENT")`。
     */
    { actionClass: "WRITE_WORKSPACE_CONTENT", resource: "*" },
] as const;
/** 实例作用域原子：**不能**出现在「非实例管理员」预设里（否则预设名与内容不符）。 */
export const INSTANCE_SCOPE_ATOMS = ["READ_INSTANCE_CONTENT", "WRITE_INSTANCE_CONTENT"] as const;

/**
 * 按用例裁剪原子面。默认（不调用它）保持 PERMISSION_ATOMS 全量 ⇒ 既有 spec 行为不变。
 *
 * 为什么要有：PERMISSION_ATOMS 是常量，/me/permissions 此前无条件整份塞进 instancePermissions ——
 * 于是「只给 isInstanceAdmin 能力位、不给 MANAGE_ROLES」这种用例在夹具层根本不成立：页面照样拿到
 * MANAGE_ROLES ⇒「缺能力应置灰/应隐藏」永远测不到（实测 resources-ia / policy-management 的计数断言差 1）。
 *
 * 用法是显式点名**缺哪个原子**，而不是另给一份全量清单 —— 夹具里仍然只有一份原子词表。
 */
export function permissionAtomsWithout(
    ...deny: ReadonlyArray<string>
): Array<{ actionClass: string; resource: string }> {
    return PERMISSION_ATOMS.filter((atom) => !deny.includes(atom.actionClass));
}

/**
 * **能力预设**（viewer / editor / owner）—— 让「缺能力」能被真实表达。
 *
 * 为什么需要：夹具默认 `isInstanceAdmin: true` + 原子全量 ⇒ 「无权限」类用例一直在测管理员
 * 单点覆盖（`permissionAtoms` / `workspaceRole` / `workspaceAdmin`）只能改一项，
 * 但门的判据是**组合**：`canManageWorkspace = isAdmin || projection.workspaceAdmin`、
 * `canViewMembers = canWrite(原子) || canManage`（`src/stores/auth.ts:234-295`）⇒ 必须成组自洽。
 *
 * 角色名用 CP canonical 值（`WS_OWNER|WS_EDITOR|WS_VIEWER`）；能力位照 `CapabilitiesView`
 * （`isInstanceAdmin` / `isInstanceSuper` / `canCreateWorkspace` / `workspaceAdminOf`）。
 * 未指定的项**回落既有默认**（`DEFAULT_CAPABILITIES` / 全量原子 / `WS_OWNER` / `true`）⇒ 不传 preset 行为逐字节不变。
 */
export const CAPABILITY_PRESETS = {
    /** 默认语义（= 今天不传任何选项时的夹具）：实例管理员。 */
    instanceAdmin: {
        capabilities: { isInstanceAdmin: true, isInstanceSuper: true, canCreateWorkspace: true },
        workspaceRole: "WS_OWNER" as const,
        workspaceAdmin: true,
        permissionAtoms: PERMISSION_ATOMS,
    },
    /** 工作区属主：非实例管理员，但本工作区 `workspace:admin`（`workspaceAdminOf` 只含本区）。 */
    owner: {
        capabilities: { isInstanceAdmin: false, isInstanceSuper: false, canCreateWorkspace: true },
        workspaceRole: "WS_OWNER" as const,
        workspaceAdmin: true,
        permissionAtoms: PERMISSION_ATOMS.filter(
            (atom) =>
                atom.actionClass !== "MANAGE_ROLES" &&
                !(INSTANCE_SCOPE_ATOMS as readonly string[]).includes(atom.actionClass),
        ),
    },
    /** 编辑者：可写（原子 `WRITE_WORKSPACE_CONTENT`），不能管理成员。 */
    editor: {
        capabilities: { isInstanceAdmin: false, isInstanceSuper: false, canCreateWorkspace: true },
        workspaceRole: "WS_EDITOR" as const,
        workspaceAdmin: false,
        permissionAtoms: [{ actionClass: "WRITE_WORKSPACE_CONTENT", resource: "*" }],
    },
    /** 只读者：无写、无管理；`canViewMembers` / 管理区都应不成立。 */
    viewer: {
        capabilities: { isInstanceAdmin: false, isInstanceSuper: false, canCreateWorkspace: false },
        workspaceRole: "WS_VIEWER" as const,
        workspaceAdmin: false,
        permissionAtoms: [] as Array<{ actionClass: string; resource: string }>,
    },
    /** 全空：连工作区只读都没有（用来测「什么都没给」的降级路径）。 */
    none: {
        capabilities: { isInstanceAdmin: false, isInstanceSuper: false, canCreateWorkspace: false },
        workspaceRole: "WS_VIEWER" as const,
        workspaceAdmin: false,
        permissionAtoms: [] as Array<{ actionClass: string; resource: string }>,
    },
} as const;

/**与 preview mock 的 CAPABILITIES 同值（isInstanceAdmin 等三位）。 */
export const DEFAULT_CAPABILITIES = {
    isInstanceAdmin: true,
    isInstanceSuper: true,
    canCreateWorkspace: true,
};
