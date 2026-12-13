/**
 * 工作区智能体夹具 —— 让「冻结上限快照」有行可渲染。
 *
 * 为什么存在：`GET /workspaces/{id}/agents` 回 `{agents:[]}`（合法空集）时
 * ① 快照标注与 `capSource` 来源徽标在 mock 车道**没有行可渲染**、拿不到浏览器证据；
 * ② `WorkspaceAgentsPanel` 消费 21 条 api 面，空集把其中缺失的那些**藏了起来**（实测 13 条缺）。
 * 「空集不是没有缺口，是看不见缺口」。
 *
 * 契约纪律（逐条照 CP，不发明字段）：
 * - 读面投影 = `WorkspaceAgentController.toView:286-316`：principalId / name / templateId /
 *   templateName / createdAt / permissionsSnapshot / capSource / bound / hooks / contextPolicy /
 *   disabled / **roleIds**（required，手写序列化器会静默漏发）。
 * - `permissionsSnapshot` 的原子是 `{actionClass, resource?}`（`toValue:322-335`：resource 只在存在时给）。
 * - **capSource 四态**：explicit 非空 / explicit 空=零权限 / baseline 空=继承 / 缺省=无来源。
 *   空数组的语义由 capSource 决定，**不由长度猜** —— 继承态不能被说成零权限。
 * - 记忆信封 `{memories:[…]}`；角色绑定信封 `{bindings:[…]}`（实测 wire；另一种稿写 items，UI 两者都收）。
 * - 写面 cap（`PUT /workspaces/{ws}/agents/{pid}`）：**空体 ⇒ baseline**；`{permissions:[…]}` ⇒ explicit
 *   （`[]` 永远表示零权限，不是「用基线」）。响应 `{principalId,workspaceId,permissions,capSource}`。
 * - `hooks` 是**对象文档**（`{advisors:[…]}`）不是权限数组（数组投影会让订阅行永不亮）。
 */
import { ROLE_EDITOR, ROLE_VIEWER } from "./workspaceAgentRoleIds";
import { fixtureState } from "./workspaceAgentFixtureState";

/** 与 data/sessions.ts 同一个 mock 工作区，避免两套 id 让跨面夹具对不上。 */
export const MOCK_AGENT_WORKSPACE_ID = "9f8e7d6c-5b4a-4321-8fed-cba987654321";

export interface MockAgentAtom {
    actionClass: string;
    resource?: string;
}

export interface MockWorkspaceAgentRow {
    principalId: string;
    name: string;
    origin: "USER" | "SYSTEM_PRESET";
    templateId: string | null;
    templateName: string | null;
    createdAt: string;
    systemPrompt: string | null;
    permissionsSnapshot: MockAgentAtom[];
    /** 缺省 = 该行没有 cap 绑定来源；null 同义。 */
    capSource?: "baseline" | "explicit" | null;
    bound: boolean;
    disabled: boolean;
    /**
     * 默认智能体：**每 workspace 至多一个 true**。
     * 缺省 = 不是默认；UI 只认这一字段，不做本地推断。
     */
    isDefault?: boolean;
    roleIds: string[];
    hooks: { advisors: Array<{ event: string; target: string }> };
    contextPolicy: { memory: { enabled: boolean } };
}

export interface MockAgentMemoryRow {
    id: string;
    principalId: string;
    content: string;
    pinned: boolean;
    updatedAt: string;
    origin: "manual" | "run";
    /** 归档软删：retired 行默认不列出，`?status=all` 才给。 */
    retired: boolean;
}

export interface MockAgentRoleBindingRow {
    bindingId: string;
    principalId: string;
    roleId: string;
    roleName: string;
    roleDisplayName: string;
    scopeType: string;
    scopeId: string | null;
    scopeName: string | null;
    isSystem: boolean;
    grantedBy: string;
    atomSummary: string[];
    atomCount: number;
    atomsTruncated: boolean;
}

const PID_EXPLICIT = "a1f0c4d2-7b3e-4c55-8f10-5d2c9b000201";
const PID_ZERO = "a1f0c4d2-7b3e-4c55-8f10-5d2c9b000202";
const PID_INHERIT = "a1f0c4d2-7b3e-4c55-8f10-5d2c9b000203";
const PID_LEGACY = "a1f0c4d2-7b3e-4c55-8f10-5d2c9b000204";
const PID_DISABLED = "a1f0c4d2-7b3e-4c55-8f10-5d2c9b000205";
const PID_UNBOUND = "a1f0c4d2-7b3e-4c55-8f10-5d2c9b000206";

export const MOCK_AGENT_PRINCIPAL_IDS = {
    explicit: PID_EXPLICIT,
    zero: PID_ZERO,
    inherit: PID_INHERIT,
    legacy: PID_LEGACY,
    disabled: PID_DISABLED,
    unbound: PID_UNBOUND,
} as const;

export function agent(
    principalId: string,
    name: string,
    details: {
        capSource?: MockWorkspaceAgentRow["capSource"];
        permissionsSnapshot: MockAgentAtom[];
        overrides?: Partial<MockWorkspaceAgentRow>;
    },
): MockWorkspaceAgentRow {
    const { capSource, permissionsSnapshot, overrides } = details;
    return {
        principalId,
        name,
        origin: "USER",
        templateId: null,
        templateName: null,
        createdAt: "2026-11-05T02:00:00.000Z",
        systemPrompt: null,
        permissionsSnapshot,
        ...(capSource === undefined ? {} : { capSource }),
        bound: true,
        disabled: false,
        roleIds: [ROLE_EDITOR],
        hooks: { advisors: [] },
        contextPolicy: { memory: { enabled: true } },
        ...overrides,
    };
}

/** 六行覆盖 capSource 四态 + disabled + 未绑定（bound=false 的可见行，D26）。 */
const SEED_AGENTS: MockWorkspaceAgentRow[] = [
    agent(PID_EXPLICIT, "cap-explicit-agent", {
        capSource: "explicit",
        permissionsSnapshot: [
            { actionClass: "file_read", resource: "workspace" },
            { actionClass: "file_write", resource: "workspace" },
            {
                actionClass: "credential_use",
                resource: "credential:11111111-2222-3333-4444-555555555555",
            },
        ],
        overrides: { isDefault: true },
    }),
    agent(PID_ZERO, "cap-zero-agent", {
        capSource: "explicit",
        permissionsSnapshot: [],
        overrides: { roleIds: [ROLE_VIEWER] },
    }),
    agent(PID_INHERIT, "cap-inherit-agent", { capSource: "baseline", permissionsSnapshot: [] }),
    // 旧响应：**没有 capSource 字段**（不是 null），UI 不得据此编造来源。
    agent(PID_LEGACY, "cap-legacy-agent", { capSource: undefined, permissionsSnapshot: [] }),
    agent(PID_DISABLED, "cap-disabled-agent", {
        capSource: "explicit",
        permissionsSnapshot: [{ actionClass: "file_read", resource: "workspace" }],
        overrides: { disabled: true },
    }),
    agent(PID_UNBOUND, "cap-unbound-agent", {
        capSource: null,
        permissionsSnapshot: [],
        overrides: { bound: false, roleIds: [] },
    }),
];

const SEED_MEMORIES: MockAgentMemoryRow[] = [
    {
        id: "m1f0c4d2-7b3e-4c55-8f10-5d2c9b000401",
        principalId: PID_EXPLICIT,
        content: "这个仓库的构建命令是 pnpm run build，产物在 dist/。",
        pinned: true,
        updatedAt: "2026-11-06T01:00:00.000Z",
        origin: "manual",
        retired: false,
    },
    {
        id: "m1f0c4d2-7b3e-4c55-8f10-5d2c9b000402",
        principalId: PID_EXPLICIT,
        content: "上一次运行发现 e2e 端口 12630 被占用，改用 12736。",
        pinned: false,
        updatedAt: "2026-11-06T02:00:00.000Z",
        origin: "run",
        retired: false,
    },
    {
        id: "m1f0c4d2-7b3e-4c55-8f10-5d2c9b000403",
        principalId: PID_EXPLICIT,
        content: "已归档的旧结论（默认不列出）。",
        pinned: false,
        updatedAt: "2026-11-05T03:00:00.000Z",
        origin: "manual",
        retired: true,
    },
    {
        id: "m1f0c4d2-7b3e-4c55-8f10-5d2c9b000404",
        principalId: PID_INHERIT,
        content: "继承态主体也有记忆：记忆与 cap 是两条独立的轴。",
        pinned: false,
        updatedAt: "2026-11-06T04:00:00.000Z",
        origin: "run",
        retired: false,
    },
];

const SEED_ROLE_BINDINGS: MockAgentRoleBindingRow[] = [
    {
        bindingId: "b1f0c4d2-7b3e-4c55-8f10-5d2c9b000501",
        principalId: PID_EXPLICIT,
        roleId: ROLE_EDITOR,
        roleName: "WS_EDITOR",
        roleDisplayName: "工作区读写",
        scopeType: "workspace",
        scopeId: MOCK_AGENT_WORKSPACE_ID,
        scopeName: "Mock 主工作区",
        isSystem: true,
        grantedBy: "u1f0c4d2-7b3e-4c55-8f10-5d2c9b000001",
        atomSummary: ["file_read", "file_write", "tool_execute"],
        atomCount: 5,
        atomsTruncated: true,
    },
    {
        bindingId: "b1f0c4d2-7b3e-4c55-8f10-5d2c9b000502",
        principalId: PID_ZERO,
        roleId: ROLE_VIEWER,
        roleName: "WS_VIEWER",
        roleDisplayName: "工作区只读",
        scopeType: "workspace",
        scopeId: MOCK_AGENT_WORKSPACE_ID,
        scopeName: "Mock 主工作区",
        isSystem: true,
        grantedBy: "u1f0c4d2-7b3e-4c55-8f10-5d2c9b000001",
        atomSummary: ["file_read"],
        atomCount: 1,
        atomsTruncated: false,
    },
    {
        bindingId: "b1f0c4d2-7b3e-4c55-8f10-5d2c9b000503",
        principalId: PID_INHERIT,
        roleId: ROLE_EDITOR,
        roleName: "WS_EDITOR",
        roleDisplayName: "工作区读写",
        scopeType: "workspace",
        scopeId: MOCK_AGENT_WORKSPACE_ID,
        scopeName: "Mock 主工作区",
        isSystem: true,
        grantedBy: "u1f0c4d2-7b3e-4c55-8f10-5d2c9b000001",
        atomSummary: ["file_read", "file_write", "tool_execute"],
        atomCount: 5,
        atomsTruncated: true,
    },
];

/** 单测与 e2e 之间复位（写面会改内存集合，不复位就会跨用例漂移）。 */
export function resetWorkspaceAgentFixture(): void {
    // 种子是模块级常量：复位必须深拷贝（`permissionsSnapshot` 自身也是数组），不能就地改；
    // 在 `map` 回调里展开对象会被 `oxc/no-map-spread` 判为多余分配。
    fixtureState.agents = SEED_AGENTS.map((row) => structuredClone(row));
    fixtureState.memories = SEED_MEMORIES.map((row) => structuredClone(row));
    fixtureState.roleBindings = SEED_ROLE_BINDINGS.map((row) => structuredClone(row));
}

export function workspaceAgentsOfWorkspace(workspaceId: string): MockWorkspaceAgentRow[] {
    return workspaceId === MOCK_AGENT_WORKSPACE_ID
        ? fixtureState.agents.map((row) => ({ ...row }))
        : [];
}

export function agentMemoriesOf(
    principalId: string,
    status: "active" | "retired" | "all" = "active",
): MockAgentMemoryRow[] {
    return fixtureState.memories
        .filter((row) => row.principalId === principalId)
        .filter((row) =>
            status === "all" ? true : status === "retired" ? row.retired : !row.retired,
        )
        .map((row) => structuredClone(row));
}

export function agentRoleBindingsOf(principalId: string): MockAgentRoleBindingRow[] {
    return fixtureState.roleBindings
        .filter((row) => row.principalId === principalId)
        .map((row) => structuredClone(row));
}

/**
 * `PUT /workspaces/{ws}/agents/{pid}` 的判定：**省略 permissions ⇒ baseline**，传数组 ⇒ explicit。
 * 返回 CP 的响应形状；未知主体回 null（调用方转 404），不做通配成功。
 */
/**
 * 角色 → 原子天花板（**mock 近似**，真值在 CP 的角色定义）。
 * **不用 `roleBindings.atomSummary`**：那是**截断的显示摘要**（种子里 atomCount=5 /
 * atomsTruncated=true 而 summary 只有 3 条），拿它当权威会少算原子。
 */
const ROLE_ATOM_CEILING: Record<string, MockAgentAtom[]> = {
    [ROLE_EDITOR]: [
        { actionClass: "file_read", resource: "workspace" },
        { actionClass: "file_write", resource: "workspace" },
        { actionClass: "tool_execute", resource: "workspace" },
    ],
    [ROLE_VIEWER]: [{ actionClass: "file_read", resource: "workspace" }],
};

/** live 读面的 mock 投影（契约 `EffectiveCapView`，openapi:7996，**7 个 required**）。 */
export interface MockEffectiveCapView {
    principalId: string;
    workspaceId: string;
    effectiveCap: MockAgentAtom[];
    capSource: { binding: "binding-snapshot" | "role-binding" };
    provenance: {
        principalGrantIds: string[];
        bindingGrantIds: string[];
        grantSources: Record<string, string>;
    };
    defaultGrants: { readFace: string[] };
    bound: boolean;
}

function sameAtom(a: MockAgentAtom, b: MockAgentAtom): boolean {
    return a.actionClass === b.actionClass && (a.resource ?? "*") === (b.resource ?? "*");
}

/**
 * **LIVE 求值（mock 近似）**，不是快照的副本 —— 两条机制都会造成 **live ≠ snapshot**：
 * - 有 cap 绑定行（`capSource === "explicit"`）⇒ `binding-snapshot`：绑定原子**保留到主体生效上限**
 *   （与角色天花板求交）⇒ 快照里超出天花板的原子在 live 面**消失**（PID_EXPLICIT 的 credential_use）。
 * - 否则（baseline / 旧响应 / 未绑定）⇒ `role-binding`：live = 角色天花板本身 ⇒ 继承态快照是 `[]`
 *   而 live 非空（PID_INHERIT）。**显式零权限仍是零**（`[]` 不是「用基线」）。
 * 两条各有机制 ⇒ 判据能区分「读了 live」与「换了个字段的快照」。
 *
 * <p>`provenance` 的 id 是**合成确定值**（同一主体每次一致），**不是真 CP grant 行**；
 * `bindingGrantIds` 用角色绑定行 id。`bound` = **是否存在 cap 绑定行**，与列表行里表示
 * 「是否绑定到工作区」的 `bound` **不是同一件事**，不要混用。</p>
 */
export function effectiveCapOfAgent(
    workspaceId: string,
    principalId: string,
): MockEffectiveCapView | null {
    if (workspaceId !== MOCK_AGENT_WORKSPACE_ID) return null;
    const row = fixtureState.agents.find((item) => item.principalId === principalId);
    if (!row) return null;
    const bindings = fixtureState.roleBindings.filter(
        (item) => item.principalId === principalId && item.scopeId === workspaceId,
    );
    const ceiling: MockAgentAtom[] = [];
    for (const binding of bindings) {
        for (const atom of ROLE_ATOM_CEILING[binding.roleId] ?? []) {
            if (!ceiling.some((item) => sameAtom(item, atom))) ceiling.push(atom);
        }
    }
    const hasCapBinding = row.capSource === "explicit";
    const effectiveCap = (
        hasCapBinding
            ? row.permissionsSnapshot.filter((atom) => ceiling.some((item) => sameAtom(item, atom)))
            : ceiling
    )
        .slice()
        .sort((a, b) =>
            `${a.actionClass}:${a.resource ?? "*"}`.localeCompare(
                `${b.actionClass}:${b.resource ?? "*"}`,
            ),
        );
    const principalGrantIds = [`g1f0c4d2-7b3e-4c55-8f10-${principalId.slice(-12)}`];
    const bindingGrantIds = hasCapBinding ? [] : bindings.map((item) => item.bindingId);
    // 契约：`grantSources` 的键集 == 两个 id 数组的并集。造真实可达值（template / role）
    // 外加一例 `unknown` 演练前端兜底；`org_unit` 线上不可达（合成行 id 恒 null），不造。
    const grantSources: Record<string, string> = {};
    for (const grantId of principalGrantIds) grantSources[grantId] = "template";
    bindingGrantIds.forEach((grantId, index) => {
        grantSources[grantId] = index === 0 ? "unknown" : "role";
    });
    return {
        principalId,
        workspaceId,
        effectiveCap,
        capSource: { binding: hasCapBinding ? "binding-snapshot" : "role-binding" },
        provenance: { principalGrantIds, bindingGrantIds, grantSources },
        defaultGrants: { readFace: ["workspace-member"] },
        bound: hasCapBinding,
    };
}

export function setWorkspaceAgentCap(
    workspaceId: string,
    principalId: string,
    permissions: MockAgentAtom[] | undefined,
): {
    principalId: string;
    workspaceId: string;
    permissions: MockAgentAtom[];
    capSource: "baseline" | "explicit";
} | null {
    if (workspaceId !== MOCK_AGENT_WORKSPACE_ID) return null;
    const row = fixtureState.agents.find((item) => item.principalId === principalId);
    if (!row) return null;
    if (permissions === undefined) {
        row.capSource = "baseline";
        row.permissionsSnapshot = [];
    } else {
        row.capSource = "explicit";
        row.permissionsSnapshot = permissions.map((atom) => ({ ...atom }));
    }
    return {
        principalId,
        workspaceId,
        permissions: row.permissionsSnapshot.map((atom) => ({ ...atom })),
        capSource: row.capSource,
    };
}

/**
 * 设默认智能体（CP 写面的 mock 对位）。
 *
 * <p>不变量「每 workspace 至多一个默认」在这里**一处收窄**：先把同集合其它行清掉再置该行。
 * 没有走「先清后置两次调用」是因为 preview 是单进程内存集合，两步之间插入一次 GET 就会
 * 让 UI 看到零默认的中间态（那是 CP 事务该保证的事，mock 不该复刻缺陷）。</p>
 */
export function setWorkspaceAgentDefault(
    workspaceId: string,
    principalId: string,
): { principalId: string; workspaceId: string; isDefault: true } | null {
    if (workspaceId !== MOCK_AGENT_WORKSPACE_ID) return null;
    const row = fixtureState.agents.find((item) => item.principalId === principalId);
    if (!row) return null;
    for (const item of fixtureState.agents) item.isDefault = item.principalId === principalId;
    return { principalId, workspaceId, isDefault: true };
}

/** 取消默认：只清该行（其它行本就为 false），未知主体回 null ⇒ 上层 404。 */
export function clearWorkspaceAgentDefault(
    workspaceId: string,
    principalId: string,
): { principalId: string; workspaceId: string; isDefault: false } | null {
    if (workspaceId !== MOCK_AGENT_WORKSPACE_ID) return null;
    const row = fixtureState.agents.find((item) => item.principalId === principalId);
    if (!row) return null;
    row.isDefault = false;
    return { principalId, workspaceId, isDefault: false };
}

export { handleWorkspaceAgentResource } from "./workspaceAgentResourceHandler";
export type { MockAgentDispatchResult } from "./workspaceAgentResourceHandler";

/** 模块初始化：夹具首次装载（与旧的内联初始化等价）。 */
resetWorkspaceAgentFixture();
