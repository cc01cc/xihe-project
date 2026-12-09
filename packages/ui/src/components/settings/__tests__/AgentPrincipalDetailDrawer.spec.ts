import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { nextTick } from "vue";
import type * as apiModule from "../../../composables/api";

import { api, ApiError } from "../../../composables/api";
import { i18n } from "../../../i18n";
import AgentPrincipalDetailDrawer, {
    type AgentPrincipalDetail,
} from "../AgentPrincipalDetailDrawer.vue";
import { Select } from "../../ui/select";
import { selectModelValue, setSelectValue } from "../../../test-utils/select";

/**
 * task-138：模型段改成「连接 → 模型」三级选择（复用 AgentModelBindingFields），
 * 数据只来自既有 config store（连接 + /models 目录）。这里给同形替身，`chatModelNamesOf`
 * 保持真实现（目录优先/manual 回退的策略必须被真跑到）。
 */
const configState = vi.hoisted(() => ({
    providerConnections: [] as Array<Record<string, unknown>>,
    providerConnectionsError: false,
    modelError: null as string | null,
    modelCache: { providers: {} as Record<string, unknown> },
    loadProviderConnections: vi.fn<() => Promise<void>>(async () => {}),
    fetchModels: vi.fn<() => Promise<void>>(async () => {}),
}));

vi.mock("../../../stores/config", () => ({
    useConfigStore: () => configState,
}));

vi.mock("../../../services/providerConnectionService", async (importOriginal) => {
    const actual = await importOriginal<Record<string, unknown>>();
    return {
        ...actual,
        listProviderCatalog: vi.fn<() => Promise<{ providers: unknown[] }>>(async () => ({
            providers: [],
        })),
    };
});

/**
 * task-1986: the governance block only mounts with a workspaceId and reads through the shared
 * `request`. Stub it to the same 404 the drawer already tolerates, so the drawer suite never issues
 * an unhandled governance read (msw rejects unhandled frames by design).
 */
vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof actual.request>().mockRejectedValue(
            new actual.ApiError({
                status: 404,
                code: "AGENT_PRINCIPAL_NOT_FOUND",
                detail: "not found",
                requestId: "test-request",
            }),
        ),
    };
});

/**
 * task-92（缺口二，抽屉段）：抽屉里新接了路由级离开守卫（`useDraftLeaveGuard`），
 * 它要 `onBeforeRouteLeave/Update` 才能注册；这里把两条钩子收进数组，由用例手动触发。
 */
const guardHooks = vi.hoisted(() => ({ leave: [] as Array<() => unknown> }));
vi.mock("vue-router", () => ({
    useRoute: () => ({ params: {}, query: {} }),
    useRouter: () => ({
        replace: vi.fn<() => Promise<void>>(() => Promise.resolve()),
        push: vi.fn<() => Promise<void>>(() => Promise.resolve()),
    }),
    onBeforeRouteLeave: (guard: () => unknown) => {
        guardHooks.leave.push(guard);
    },
    onBeforeRouteUpdate: (guard: () => unknown) => {
        guardHooks.leave.push(guard);
    },
}));

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message: string) => void>(),
        error: vi.fn<(message: string) => void>(),
    },
}));

/**
 * task-191 · 主体详情抽屉（user 层可写口径）。
 *
 * <p>要咬住的不是「字段渲没渲染」，而是四条会静默翻车的契约：</p>
 * <ol>
 *   <li><b>分区只发自己的键</b>：PATCH 是 `additionalProperties:false` + absent = 不触碰；
 *       多发一个键就会覆盖别的分区（尤其 `hooks`/`contextPolicy` 是整对象替换）；</li>
 *   <li><b>记忆是合并不是替换</b>：只翻 `memory.enabled`，`writeMode`/`types` 必须原样带回去；</li>
 *   <li><b>清空 = 显式 null</b>（不是省略、不是空对象）；</li>
 *   <li><b>授权/预设门在 CP</b>：403 `GUARD_*` / `AGENT_PRINCIPAL_OWNER_MISMATCH` 映射为可操作文案，
 *       页面不出现原始英文 detail（task-45 诊断面）。</li>
 * </ol>
 */

function principal(overrides: Partial<AgentPrincipalDetail> = {}): AgentPrincipalDetail {
    return {
        principalId: "p-1",
        name: "ResearchAgent",
        origin: "USER",
        templateName: "Researcher",
        createdAt: "2026-11-01T02:03:04Z",
        disabled: false,
        defaultModelProvider: "openai",
        defaultModelName: "gpt-4o-mini",
        allowedModels: [{ provider: "openai", model: "gpt-4o-mini" }],
        hooks: { advisors: [{ kind: "guard", on: ["approval.requested"] }] },
        contextPolicy: { memory: { enabled: false, writeMode: "append", types: ["fact"] } },
        delegationPolicy: { maxCount: 8, maxDepth: 3 },
        acceptsDelegation: true,
        ...overrides,
    };
}

function mountDrawer(props: Record<string, unknown> = {}) {
    return mount(AgentPrincipalDetailDrawer, {
        props: { open: true, principal: principal(), ...props } as never,
        global: { plugins: [i18n] },
        attachTo: document.body,
    });
}

function q<T extends Element = HTMLElement>(selector: string): T {
    const node = document.body.querySelector<T>(selector);
    if (!node) throw new Error("missing node: " + selector);
    return node;
}

function maybe(selector: string): HTMLElement | null {
    return document.body.querySelector<HTMLElement>(selector);
}

async function setName(selector: string, value: string): Promise<void> {
    const input = q<HTMLInputElement>(`[data-testid="${selector}"]`);
    input.value = value;
    input.dispatchEvent(new Event("input"));
    await nextTick();
}

async function click(testid: string): Promise<void> {
    q(`[data-testid="${testid}"]`).click();
    await flushPromises();
    await nextTick();
}

type DrawerWrapper = ReturnType<typeof mountDrawer>;

/** 选中三段中的一段（reka Select 在 jsdom 里走 emit，与 test-utils/select 同口径）。 */
async function pick(wrapper: DrawerWrapper, testid: string, value: string): Promise<void> {
    await setSelectValue(wrapper as never, `[data-testid="${testid}"]`, value);
    await flushPromises();
    await nextTick();
}

/** 把默认模型改成 anthropic/claude-x（三段都要点，否则组件会判半组）。 */
async function pickAnthropic(wrapper: DrawerWrapper): Promise<void> {
    await pick(wrapper, "apd-model-binding-provider", "anthropic");
    await pick(wrapper, "apd-model-binding-connection", "conn-anthropic");
    await pick(wrapper, "apd-model-binding-model-name", "claude-x");
}

function forbidden(code: string): ApiError {
    return new ApiError({
        status: 403,
        code,
        detail: "control-plane said no",
        requestId: "req-1",
    });
}

beforeEach(() => {
    document.body.innerHTML = "";
    vi.restoreAllMocks();
    vi.spyOn(api, "getAgentRoles").mockResolvedValue([]);
    vi.spyOn(api, "getSelfPermissions").mockResolvedValue({
        userId: "u-1",
        instanceCapabilities: [],
        instancePermissions: [],
        workspaces: [],
    });
    vi.spyOn(api, "listWorkspaceMembers").mockResolvedValue([]);
    configState.providerConnections = [
        {
            id: "conn-anthropic",
            providerId: "anthropic",
            connectionKey: "anthropic-main",
            operation: "chat",
            label: "Claude 主连接",
            enabled: true,
        },
        {
            id: "conn-openai",
            providerId: "openai",
            connectionKey: "openai-main",
            operation: "chat",
            label: "GPT 主连接",
            enabled: true,
        },
    ];
    configState.providerConnectionsError = false;
    configState.modelError = null;
    configState.modelCache = {
        providers: {
            "conn-anthropic": {
                providerId: "anthropic",
                connectionId: "conn-anthropic",
                status: "ready",
                models: [{ name: "claude-x", capabilities: { chat: true } }],
            },
            "conn-openai": {
                providerId: "openai",
                connectionId: "conn-openai",
                status: "ready",
                models: [{ name: "gpt-4o-mini", capabilities: { chat: true } }],
            },
        },
    };
});

describe("AgentPrincipalDetailDrawer", () => {
    it("身份/人设只读呈现：persona 显示模板名与版本化说明", async () => {
        mountDrawer();
        await flushPromises();

        expect(q('[data-testid="agent-principal-detail-title"]').textContent).toContain(
            "ResearchAgent",
        );
        expect(q('[data-testid="apd-identity"]').textContent).toContain("ResearchAgent");
        expect(q('[data-testid="apd-persona"]').textContent).toContain("Researcher");
        // task-1675：模板来源仍记录在创建时，但人设本身可改并按版本保存。
        expect(q('[data-testid="apd-persona"]').textContent).toContain("按版本追加记录");
        // 人设区没有任何输入控件（只读不是靠 disabled 假装）。
        expect(q('[data-testid="apd-persona"]').querySelectorAll("input,button").length).toBe(0);
    });

    it("模型区只发自己改过的键（PATCH absent=不触碰）", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: "anthropic",
            defaultModelName: "claude-x",
            allowedModels: [{ provider: "openai", model: "gpt-4o-mini" }],
            hooks: null,
            contextPolicy: null,
            delegationPolicy: null,
            acceptsDelegation: true,
        });
        const wrapper = mountDrawer();
        await flushPromises();

        await pickAnthropic(wrapper);
        await click("apd-save-all");

        expect(update).toHaveBeenCalledTimes(1);
        const body = update.mock.calls[0]![1] as Record<string, unknown>;
        expect(body).toEqual({
            defaultModelProvider: "anthropic",
            defaultModelName: "claude-x",
        });
        expect("allowedModels" in body).toBe(false);
        expect("hooks" in body).toBe(false);
        expect("contextPolicy" in body).toBe(false);
        // 回执通知宿主更新行（不整表重拉）。
        expect(wrapper.emitted("changed")?.at(-1)?.[0]).toMatchObject({
            principalId: "p-1",
            defaultModelProvider: "anthropic",
        });
    });

    it("Provider 与模型成对：只选 provider 不选模型时保存被挡住、不发请求", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal");
        const wrapper = mountDrawer();
        await flushPromises();

        await pick(wrapper, "apd-model-binding-provider", "anthropic");
        const save = q<HTMLButtonElement>('[data-testid="apd-save-all"]');
        expect(save.disabled).toBe(true);
        save.click();
        await flushPromises();
        expect(update).not.toHaveBeenCalled();
    });

    it("委派预算：只发 delegationPolicy；清空发显式 null", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: null,
            defaultModelName: null,
            allowedModels: null,
            hooks: null,
            contextPolicy: null,
            delegationPolicy: null,
            acceptsDelegation: true,
        });
        mountDrawer();
        await flushPromises();

        await setName("delegation-policy-max-count", "");
        await setName("delegation-policy-max-depth", "");
        await click("apd-save-all");

        expect(update).toHaveBeenCalledTimes(1);
        const body = update.mock.calls[0]![1] as Record<string, unknown>;
        expect(Object.keys(body)).toEqual(["delegationPolicy"]);
        expect(body.delegationPolicy).toBeNull();
    });

    it("可被分派：随委派预算同批 PATCH，回填持久值", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: null,
            defaultModelName: null,
            allowedModels: null,
            hooks: null,
            contextPolicy: null,
            delegationPolicy: { maxCount: 8, maxDepth: 3 },
            acceptsDelegation: false,
        });
        mountDrawer();
        await flushPromises();

        await click("apd-accepts-delegation");
        await click("apd-save-all");

        expect(update).toHaveBeenCalledTimes(1);
        const body = update.mock.calls[0]![1] as Record<string, unknown>;
        expect(Object.keys(body).sort()).toEqual(["acceptsDelegation", "delegationPolicy"]);
        expect(body.acceptsDelegation).toBe(false);
        const switchNode = q<HTMLElement>('[data-testid="apd-accepts-delegation"]');
        expect(switchNode.getAttribute("data-state")).toBe("unchecked");
    });

    it("可被分派：列表投影缺失该字段时保持未知，不把 UI 默认写回 CP", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: null,
            defaultModelName: null,
            allowedModels: null,
            hooks: null,
            contextPolicy: null,
            delegationPolicy: { maxCount: 8, maxDepth: 3 },
            acceptsDelegation: true,
        });
        mountDrawer({ principal: principal({ acceptsDelegation: undefined }) });
        await flushPromises();

        const switchNode = q<HTMLButtonElement>('[data-testid="apd-accepts-delegation"]');
        expect(switchNode.disabled).toBe(true);
        expect(q('[data-testid="apd-accepts-delegation-unknown"]')).not.toBeNull();
        await click("apd-save-all");

        expect(update).not.toHaveBeenCalled();
    });

    it("记忆：纯布尔翻转即 PATCH（没有保存按钮），writeMode/types 原样带回去", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: null,
            defaultModelName: null,
            allowedModels: null,
            hooks: null,
            contextPolicy: { memory: { enabled: true, writeMode: "append", types: ["fact"] } },
            delegationPolicy: null,
            acceptsDelegation: true,
        });
        mountDrawer();
        await flushPromises();

        // task-151 ①：布尔控件的提交点就是它自己 —— 保存按钮必须不存在。
        expect(maybe('[data-testid="apd-memory-save"]')).toBeNull();
        q('[data-testid="apd-memory-switch"]').click();
        await flushPromises();
        await nextTick();

        expect(update).toHaveBeenCalledTimes(1);
        const body = update.mock.calls[0]![1] as Record<string, unknown>;
        expect(Object.keys(body)).toEqual(["contextPolicy"]);
        expect(body.contextPolicy).toEqual({
            memory: { enabled: true, writeMode: "append", types: ["fact"] },
        });
    });

    it("记忆写失败：开关回滚到库里仍生效的值，并留下重试入口（不静默分叉）", async () => {
        const update = vi
            .spyOn(api, "updateAgentPrincipal")
            .mockRejectedValueOnce(forbidden("GUARD_CONTEXT_POLICY_IMMUTABLE"))
            .mockResolvedValueOnce({
                principalId: "p-1",
                systemPrompt: null,
                defaultModelProvider: null,
                defaultModelName: null,
                allowedModels: null,
                hooks: null,
                contextPolicy: { memory: { enabled: true, writeMode: "append", types: ["fact"] } },
                delegationPolicy: null,
                acceptsDelegation: true,
            });
        mountDrawer();
        await flushPromises();

        q('[data-testid="apd-memory-switch"]').click();
        await flushPromises();
        await nextTick();

        expect(maybe('[data-testid="apd-memory-error"]')).not.toBeNull();
        // 回滚：界面显示的值必须等于库里仍生效的值（否则用户以为已经打开）。
        expect(q('[data-testid="apd-memory-switch"]').getAttribute("aria-checked")).toBe("false");
        await click("apd-memory-retry");
        expect(update).toHaveBeenCalledTimes(2);
        expect(Object.keys(update.mock.calls[1]![1] as Record<string, unknown>)).toEqual([
            "contextPolicy",
        ]);
    });

    it("保存点收敛：三段表单共用一个提交点、分区保存键为 0，记忆组只有开关（task-34 / task-151 ①）", async () => {
        mountDrawer({ editableSections: ["model", "delegation", "memory", "hooks"] });
        await flushPromises();

        // task-34 J1：分区保存键必须彻底消失（计数 0），只剩页脚统一提交点。
        for (const testid of ["apd-model-save", "apd-delegation-save", "apd-hooks-save"]) {
            expect(document.body.querySelectorAll('[data-testid="' + testid + '"]').length).toBe(0);
        }
        expect(document.body.querySelectorAll('[data-testid="apd-save-all"]').length).toBe(1);
        expect(maybe('[data-testid="apd-memory-save"]')).toBeNull();
        expect(document.body.querySelectorAll('[data-testid="apd-memory-switch"]').length).toBe(1);
    });

    it("统一提交点：无草稿时禁用；多段有草稿时一次点击按段顺序 PATCH（task-34 J2）", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: "anthropic",
            defaultModelName: "claude-x",
            allowedModels: null,
            hooks: null,
            contextPolicy: null,
            delegationPolicy: null,
            acceptsDelegation: true,
        });
        const wrapper = mountDrawer();
        await flushPromises();

        const saveAll = q<HTMLButtonElement>('[data-testid="apd-save-all"]');
        expect(saveAll.disabled).toBe(true);

        await pickAnthropic(wrapper);
        await click("apd-hooks-remove-0");
        expect(q<HTMLButtonElement>('[data-testid="apd-save-all"]').disabled).toBe(false);
        expect(q('[data-testid="apd-save-all-hint"]').textContent).toContain("2");

        await click("apd-save-all");
        await flushPromises();

        // 两段各一次 PATCH，顺序固定（模型 → 委派 → 钩子），未被改动的段不发。
        expect(update).toHaveBeenCalledTimes(2);
        const bodies = update.mock.calls.map((call) => Object.keys(call[1] as object));
        expect(bodies).toEqual([["defaultModelProvider", "defaultModelName"], ["hooks"]]);
    });

    it("钩子：移除后保存；清空全部 ⇒ hooks 显式 null", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: null,
            defaultModelName: null,
            allowedModels: null,
            hooks: null,
            contextPolicy: null,
            delegationPolicy: null,
            acceptsDelegation: true,
        });
        mountDrawer();
        await flushPromises();

        await click("apd-hooks-remove-0");
        await click("apd-save-all");

        const body = update.mock.calls[0]![1] as Record<string, unknown>;
        expect(Object.keys(body)).toEqual(["hooks"]);
        expect(body.hooks).toBeNull();
    });

    /**
     * task-1740：用户面只开放后端真实注册的固定组合。缺少任一半时添加入口
     * disabled，不能靠前端拼一条永远不触发的订阅。
     */
    it("task-1740：固定组合只在 guard + approval.requested 同时可用时开放", async () => {
        const wrapper = mountDrawer();
        await flushPromises();

        expect(maybe('[data-testid="apd-hooks-kind"]')).toBeNull();
        expect(maybe('[data-testid="apd-hooks-new-event"]')).toBeNull();
        expect(q<HTMLButtonElement>('[data-testid="apd-hooks-add"]').disabled).toBe(false);
        wrapper.unmount();

        const unavailable = mountDrawer({ advisorKinds: [] });
        await flushPromises();
        expect(q<HTMLButtonElement>('[data-testid="apd-hooks-add"]').disabled).toBe(true);
        expect(maybe('[data-testid="apd-hooks-unavailable"]')).not.toBeNull();
        unavailable.unmount();
    });

    it("task-1921：决策守卫默认关闭，显式开启后只提交固定 guard 组合", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: null,
            defaultModelName: null,
            allowedModels: null,
            hooks: { advisors: [{ kind: "guard", on: ["approval.requested"] }] },
            contextPolicy: null,
            delegationPolicy: null,
            acceptsDelegation: true,
        });
        const wrapper = mountDrawer({
            editableSections: ["hooks"],
            principal: principal({ hooks: null }),
        });
        await flushPromises();

        expect(q('[data-testid="apd-hooks-guard-optin"]').getAttribute("aria-checked")).toBe(
            "false",
        );
        expect(q('[data-testid="apd-hooks-scope-actions"]').textContent).toContain("当前主体");
        expect(q('[data-testid="apd-hooks-scope-actions"]').textContent).toContain("ADVISE");
        expect(q('[data-testid="apd-hooks-decide-excluded"]').textContent).toContain(
            "DECIDE_ON_BEHALF",
        );

        await click("apd-hooks-guard-optin");
        expect(q('[data-testid="apd-hooks-guard-optin"]').getAttribute("aria-checked")).toBe(
            "true",
        );
        expect(q('[data-testid="apd-hooks-sentence-0"]').textContent).toContain(
            "当审批请求发生时，执行生成建议",
        );

        await click("apd-save-all");
        expect(update.mock.calls[0]![1]).toEqual({
            hooks: { advisors: [{ kind: "guard", on: ["approval.requested"] }] },
        });
        wrapper.unmount();
    });

    it("task-1921：关闭开关会移除 guard 订阅但不碰未知订阅", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: null,
            defaultModelName: null,
            allowedModels: null,
            hooks: { advisors: [{ kind: "future-guard", on: ["future.event"] }] },
            contextPolicy: null,
            delegationPolicy: null,
            acceptsDelegation: true,
        });
        mountDrawer({
            editableSections: ["hooks"],
            principal: principal({
                hooks: {
                    advisors: [
                        { kind: "guard", on: ["approval.requested"] },
                        { kind: "future-guard", on: ["future.event"] },
                    ],
                },
            }),
        });
        await flushPromises();

        await click("apd-hooks-guard-optin");
        await click("apd-save-all");

        expect(update.mock.calls[0]![1]).toEqual({
            hooks: { advisors: [{ kind: "future-guard", on: ["future.event"] }] },
        });
    });

    it("task-1740：主路径使用事件/动作回退，原始值只在高级详情；isSystem 显示默认绑定", async () => {
        vi.spyOn(api, "getAgentRoles").mockResolvedValue([
            {
                bindingId: "b-1",
                roleId: "r-1",
                name: "AGENT_WORKER",
                displayName: "Agent Worker",
                scopeType: "workspace",
                isSystem: true,
                atomSummary: ["read"],
                atomCount: 1,
                atomsTruncated: false,
            },
        ]);
        mountDrawer({
            workspaceId: "ws-1",
            principal: principal({
                hooks: { advisors: [{ kind: "future-guard", on: ["future.event"] }] },
            }),
        });
        await flushPromises();

        const sentence = q('[data-testid="apd-hooks-sentence-0"]').textContent ?? "";
        expect(sentence).toContain("未知事件");
        expect(sentence).toContain("未知动作");
        expect(sentence).not.toContain("future-guard");
        expect(sentence).not.toContain("future.event");
        const raw = q('[data-testid="apd-hooks-raw-0"]').textContent ?? "";
        expect(raw).toContain("future-guard");
        expect(raw).toContain("future.event");
        const capabilities = q('[data-testid="apd-capabilities"]').textContent ?? "";
        expect(capabilities).toContain("默认绑定");
        expect(capabilities).not.toContain("系统角色");
        expect(q('[data-testid="apd-permission-path"]').textContent).toContain("授权上下文");
        expect(q('[data-testid="apd-permission-path-preset"]').textContent).toContain(
            "Agent Worker",
        );
        expect(q('[data-testid="apd-permission-path-exec"]').textContent).toBeTruthy();
    });

    it("task-1740：空态与列表互斥，空态下仍可添加固定组合", async () => {
        mountDrawer({
            editableSections: ["hooks"],
            principal: principal({ hooks: null }),
        });
        await flushPromises();

        expect(q('[data-testid="apd-hooks-empty"]').textContent).toContain("还没有自动响应");
        expect(maybe('[data-testid="apd-hooks-list"]')).toBeNull();
        expect(q('[data-testid="apd-hooks-fixed-preview"]').textContent).toContain(
            "当审批请求发生时，执行生成建议",
        );
        expect(q('[data-testid="apd-hooks-notify-unavailable"]').textContent).toContain("通知人类");
    });

    it("task-1740：添加的 fixed pair 按原 wire 形状提交", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: null,
            defaultModelName: null,
            allowedModels: null,
            hooks: { advisors: [{ kind: "guard", on: ["approval.requested"] }] },
            contextPolicy: null,
            delegationPolicy: null,
            acceptsDelegation: true,
        });
        mountDrawer({
            editableSections: ["hooks"],
            principal: principal({ hooks: null }),
        });
        await flushPromises();

        await click("apd-hooks-add");
        expect(q('[data-testid="apd-hooks-sentence-0"]').textContent).toContain(
            "当审批请求发生时，执行生成建议",
        );
        await click("apd-save-all");

        expect(update).toHaveBeenCalledTimes(1);
        expect(update.mock.calls[0]![1]).toEqual({
            hooks: { advisors: [{ kind: "guard", on: ["approval.requested"] }] },
        });
    });

    it("task-1740：只读态保留可读句子，但不渲染新增或删除控件", async () => {
        mountDrawer({ readonly: true, editableSections: ["hooks"] });
        await flushPromises();

        expect(q('[data-testid="apd-hooks-sentence-0"]').textContent).toContain("生成建议");
        expect(maybe('[data-testid="apd-hooks-composer"]')).toBeNull();
        expect(maybe('[data-testid="apd-hooks-add"]')).toBeNull();
        expect(maybe('[data-testid="apd-hooks-remove-0"]')).toBeNull();
    });

    it("task-1740：保存失败保留当前草稿与原有订阅", async () => {
        vi.spyOn(api, "updateAgentPrincipal").mockRejectedValue(forbidden("GUARD_HOOKS_IMMUTABLE"));
        mountDrawer({
            editableSections: ["hooks"],
            principal: principal({
                hooks: {
                    advisors: [
                        { kind: "guard", on: ["approval.requested"] },
                        { kind: "future-guard", on: ["future.event"] },
                    ],
                },
            }),
        });
        await flushPromises();

        await click("apd-hooks-remove-0");
        await click("apd-save-all");

        expect(document.body.querySelectorAll('[data-testid^="apd-hooks-sentence-"]')).toHaveLength(
            1,
        );
        expect(maybe('[data-testid="apd-hooks-error"]')).not.toBeNull();
        expect(q('[data-testid="apd-hooks"]').getAttribute("data-dirty")).toBe("true");
    });

    it("授权预设：列表读到但为空 ⇒ apd-roles-none，且不是 404 的 apd-roles-empty（task-219）", async () => {
        mountDrawer({ workspaceId: "ws-1" });
        await flushPromises();

        // 默认桩（spec 顶部）：getAgentRoles resolves [] —— 「成功但空」。
        expect(maybe('[data-testid="apd-roles-none"]'), "空列表分支必须可定位").not.toBeNull();
        expect(q('[data-testid="apd-roles-none"]').textContent).toContain("授权预设");
        expect(
            maybe('[data-testid="apd-roles-empty"]'),
            "空列表不是「主体不存在」，不许复用 404 的 testid",
        ).toBeNull();
        expect(maybe('[data-testid="apd-roles-error"]')).toBeNull();
        expect(maybe('[data-testid="apd-roles-bind"]'), "空列表不给去绑定入口").toBeNull();
    });

    it("授权预设 404：走区块空态 + 去绑定入口 + 可重试，不占错误卡位（task-151 ④）", async () => {
        const roles = vi
            .spyOn(api, "getAgentRoles")
            .mockRejectedValueOnce(forbidden("AGENT_PRINCIPAL_NOT_FOUND"))
            .mockResolvedValueOnce([]);
        mountDrawer({ workspaceId: "ws-1" });
        await flushPromises();

        expect(q('[data-testid="apd-roles-empty"]').textContent).toContain("授权预设");
        expect(
            maybe('[data-testid="apd-roles-none"]'),
            "404 不是「成功但空」，两者不得同时出现",
        ).toBeNull();
        expect(maybe('[data-testid="apd-roles-error"]')).toBeNull();
        expect(q('[data-testid="apd-roles-bind"]').getAttribute("href")).toBe("/settings/presets");
        await click("apd-roles-retry");
        expect(roles).toHaveBeenCalledTimes(2);
    });

    it("未保存草稿：关抽屉先确认（保留不关 / 丢弃才 emit）（task-151 / §17.4）", async () => {
        const wrapper = mountDrawer();
        await flushPromises();
        await pickAnthropic(wrapper);

        q('[data-slot="dialog-close"]').click();
        await flushPromises();
        expect(maybe('[data-testid="apd-unsaved-confirm"]')).not.toBeNull();
        expect(wrapper.emitted("update:open")).toBeUndefined();

        await click("apd-unsaved-keep");
        expect(maybe('[data-testid="apd-unsaved-confirm"]')).toBeNull();
        expect(wrapper.emitted("update:open")).toBeUndefined();

        q('[data-slot="dialog-close"]').click();
        await flushPromises();
        await click("apd-unsaved-discard");
        expect(wrapper.emitted("update:open")?.at(-1)?.[0]).toBe(false);
    });

    it.each([
        ["GUARD_MODEL_INTENT_IMMUTABLE", "预设托管"],
        ["GUARD_HOOKS_IMMUTABLE", "预设托管"],
        ["GUARD_CONTEXT_POLICY_IMMUTABLE", "预设托管"],
        ["AGENT_PRINCIPAL_OWNER_MISMATCH", "创建者"],
    ])("403 %s ⇒ 可操作文案 + 折叠技术详情（无原始英文 detail）", async (code, hint) => {
        vi.spyOn(api, "updateAgentPrincipal").mockRejectedValue(forbidden(code));
        const wrapper = mountDrawer();
        await flushPromises();

        await pickAnthropic(wrapper);
        await click("apd-save-all");

        const error = q('[data-testid="apd-model-error"]');
        expect(error.textContent).toContain(hint);
        expect(error.textContent).toContain(code);
        expect(error.textContent).not.toContain("control-plane said no");
        // 技术详情默认折叠（有触发器、无展开内容在 DOM 里可见）。
        expect(maybe('[data-testid="apd-model-error-detail-toggle"]')).not.toBeNull();
    });

    it("宿主 readonly 短路：不给保存键、输入全部 disabled（task-191 Q2 已由 D-1941 作废，本用例只钉组件开关）", async () => {
        const wrapper = mountDrawer({ readonly: true, editableSections: [] });
        await flushPromises();

        expect(maybe('[data-testid="apd-model-save"]')).toBeNull();
        expect(maybe('[data-testid="apd-delegation-save"]')).toBeNull();
        expect(maybe('[data-testid="apd-memory-save"]')).toBeNull();
        // 记忆组没有保存键，只读必须靠在控件自身 disabled 上（不是靠隐藏假装只读）。
        expect(q<HTMLButtonElement>('[data-testid="apd-memory-switch"]').disabled).toBe(true);
        expect(maybe('[data-testid="apd-hooks-save"]')).toBeNull();
        // task-34：只读档连统一提交点都不给（不是靠禁用假装有写面）。
        expect(maybe('[data-testid="apd-save-all"]')).toBeNull();
        // 三段选择器全部 disabled（不是靠隐藏假装只读）。
        expect(wrapper.findAllComponents(Select)[0]!.props("disabled")).toBe(true);
        expect(
            selectModelValue(wrapper as never, '[data-testid="apd-model-binding-provider"]'),
        ).toBe("openai");
        expect(maybe('[data-testid="apd-disable"]')).toBeNull();
    });

    it("未知分区（workspace 层不携带该字段）：显示「到用户层配置」而不是假默认值", async () => {
        mountDrawer({ editableSections: ["hooks"], unknownSections: ["model", "delegation"] });
        await flushPromises();

        expect(q('[data-testid="apd-model-unknown"]').textContent).toContain("用户层");
        expect(q('[data-testid="apd-delegation-unknown"]').textContent).toContain("用户层");
        expect(maybe('[data-testid="apd-model-save"]')).toBeNull();
    });

    it("已禁用主体：身份区显示「已禁用」徽标，且危险区不渲染（禁用是终态，不给第二个「禁用」键）", async () => {
        mountDrawer({ principal: principal({ disabled: true }), showDanger: true });
        await flushPromises();

        expect(q('[data-testid="apd-disabled-badge"]').textContent).toContain("已禁用");
        // showDanger=true 也不渲染：危险区的前提是「还能禁用」，已禁用行没有这个动作。
        expect(maybe('[data-testid="apd-disable"]')).toBeNull();
        expect(maybe('[data-testid="apd-danger"]')).toBeNull();
    });

    it("未禁用主体 + showDanger：危险区渲染出「禁用主体」键", async () => {
        mountDrawer({ showDanger: true });
        await flushPromises();

        expect(maybe('[data-testid="apd-disabled-badge"]')).toBeNull();
        expect(q('[data-testid="apd-danger"]')).toBeTruthy();
        expect(q('[data-testid="apd-disable"]').textContent).toContain("禁用主体");
    });

    it("await 后回填守卫：请求在途时抽屉已关 ⇒ 不回填、不 emit", async () => {
        let resolveUpdate: ((value: unknown) => void) | null = null;
        vi.spyOn(api, "updateAgentPrincipal").mockImplementation(
            () =>
                new Promise((resolve) => {
                    resolveUpdate = resolve;
                }) as never,
        );
        const wrapper = mountDrawer();
        await flushPromises();

        await pickAnthropic(wrapper);
        q('[data-testid="apd-save-all"]').click();
        await nextTick();

        await wrapper.setProps({ open: false, principal: null });
        resolveUpdate?.({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: "openai",
            defaultModelName: "claude-x",
            allowedModels: null,
            hooks: null,
            contextPolicy: null,
            delegationPolicy: null,
        });
        await flushPromises();

        expect(wrapper.emitted("changed")).toBeUndefined();
    });

    it("连接诊断 · 0 条：说明建会话仍可完成，发送到该 Agent 才需要连接", async () => {
        configState.providerConnections = configState.providerConnections.filter(
            (item) => item.providerId !== "openai",
        );
        mountDrawer();
        await flushPromises();

        const diagnostic = q('[data-testid="apd-model-diagnostic"]');
        expect(diagnostic.dataset.state).toBe("none");
        expect(diagnostic.textContent).toContain("新建会话仍可完成");
        expect(diagnostic.textContent).toContain("发送消息时会提示配置连接");
        expect(diagnostic.textContent).not.toContain("新建会话会失败");
    });

    it("连接诊断 · 1 条：告知会绑定哪条连接", async () => {
        mountDrawer();
        await flushPromises();

        const diagnostic = q('[data-testid="apd-model-diagnostic"]');
        expect(diagnostic.dataset.state).toBe("single");
        expect(diagnostic.textContent).toContain("GPT 主连接");
    });

    it("连接诊断 · N 条：说明建会话仍可完成，发送时才出现连接歧义", async () => {
        // 后端原文（SessionService.java:596-604）：
        // Multiple usable chat connections (N); pass providerConnectionId explicitly. Candidates: …
        configState.providerConnections = [
            ...configState.providerConnections,
            {
                id: "conn-openai-second",
                providerId: "openai",
                connectionKey: "openai-second",
                operation: "chat",
                label: "GPT 备连接",
                enabled: true,
            },
        ];
        mountDrawer();
        await flushPromises();

        const diagnostic = q('[data-testid="apd-model-diagnostic"]');
        expect(diagnostic.dataset.state).toBe("ambiguous");
        expect(diagnostic.textContent).toContain("PROVIDER_CONNECTION_AMBIGUOUS");
        expect(diagnostic.textContent).toContain("2");
        expect(diagnostic.textContent).toContain("新建会话仍可完成");
        expect(diagnostic.textContent).not.toContain("新建会话会失败");
    });

    it("存量裸串：值不在任何已登记连接里 ⇒ 只警示、不清空、不改写", async () => {
        mountDrawer({
            principal: principal({
                defaultModelProvider: "legacy-provider",
                defaultModelName: "gpt-3.5-legacy",
                allowedModels: null,
            }),
        });
        await flushPromises();

        const legacy = q('[data-testid="apd-model-legacy"]');
        expect(legacy.textContent).toContain("legacy-provider");
        expect(legacy.textContent).toContain("gpt-3.5-legacy");
        // 原值仍在草稿里（选择器显示的就是它），没有被替换成空或自动改指某条连接。
        const wrapper = mountDrawer({
            principal: principal({
                defaultModelProvider: "legacy-provider",
                defaultModelName: "gpt-3.5-legacy",
                allowedModels: null,
            }),
        });
        await flushPromises();
        expect(
            selectModelValue(wrapper as never, '[data-testid="apd-model-binding-provider"]'),
        ).toBe("legacy-provider");
        expect(
            selectModelValue(wrapper as never, '[data-testid="apd-model-binding-model-name"]'),
        ).toBe("gpt-3.5-legacy");
    });

    it("R38：白名单已退役 —— 存量 allowedModels 不渲染、保存也不提交", async () => {
        const update = vi.spyOn(api, "updateAgentPrincipal").mockResolvedValue({
            principalId: "p-1",
            systemPrompt: null,
            defaultModelProvider: "anthropic",
            defaultModelName: "claude-x",
            allowedModels: [{ provider: "openai", model: "gpt-4o-mini" }],
            hooks: null,
            contextPolicy: null,
            delegationPolicy: null,
            acceptsDelegation: true,
        });
        const wrapper = mountDrawer();
        await flushPromises();

        // 存量行仍可读：不因字段存在就报错/清空；界面不再提供白名单编辑入口。
        expect(maybe('[data-testid="apd-allowed-add"]')).toBeNull();
        expect(wrapper.html()).not.toContain("apd-allowed-");

        await pickAnthropic(wrapper);
        await click("apd-save-all");

        const body = update.mock.calls[0]![1] as Record<string, unknown>;
        expect(Object.keys(body).sort()).toEqual(["defaultModelName", "defaultModelProvider"]);
        expect("allowedModels" in body).toBe(false);
    });
});

/**
 * task-92 缺口二（抽屉段）：换页（路由离开）与关抽屉是**两个动作**，草稿只判一次、提示各弹一个。
 *
 * <p>钉两件事：① 关抽屉只弹「未保存，关不关」，路由守卫不被触碰；② 换页只弹「未保存，走不走」，
 * 抽屉不会自己关（`update:open` 一次都不发）。两条都断言另一个对话框不在场 —— 这就是「互不串」。</p>
 */
describe("AgentPrincipalDetailDrawer · 换页与关抽屉互不串（task-92）", () => {
    beforeEach(() => {
        guardHooks.leave.length = 0;
        document.body.innerHTML = "";
    });

    /**
     * task-921（P0 回归）：抽屉是**常驻挂载**的（`open=false` 也在 setup 里注册守卫）。
     * 无主体时若基线停在空串而工作副本是空快照，dirty 会恒真 ⇒ 守卫挂起导航、确认框又因为
     * 抽屉未打开而不在 DOM 里 ⇒ 决策 Promise 永不 settle，整条全局导航失灵。
     */
    it("关闭态/无主体：离开守卫直接放行，不谎报草稿", async () => {
        const wrapper = mountDrawer({ open: false, principal: null });
        await flushPromises();

        expect(guardHooks.leave.length, "抽屉始终注册 leave + update 两条守卫").toBe(2);
        await expect(
            guardHooks.leave[0]() as Promise<boolean>,
            "没有主体就没有草稿 —— 离开必须放行",
        ).resolves.toBe(true);
        expect(maybe('[data-testid="settings-leave-confirm"]')).toBeNull();
        wrapper.unmount();
        document.body.innerHTML = "";
    });

    it("关抽屉：只弹 apd-unsaved-confirm，settings-leave-confirm 不在场", async () => {
        const wrapper = mountDrawer();
        await flushPromises();
        await pickAnthropic(wrapper);

        q('[data-slot="dialog-close"]').click();
        await flushPromises();
        expect(maybe('[data-testid="apd-unsaved-confirm"]')).not.toBeNull();
        expect(
            maybe('[data-testid="settings-leave-confirm"]'),
            "关抽屉不该同时弹换页确认",
        ).toBeNull();

        await click("apd-unsaved-keep");
        expect(maybe('[data-testid="apd-unsaved-confirm"]')).toBeNull();
        expect(wrapper.emitted("update:open")).toBeUndefined();
        wrapper.unmount();
    });

    it("换页：只弹 settings-leave-confirm、抽屉不自己关，“丢弃并离开”放行导航", async () => {
        const wrapper = mountDrawer();
        await flushPromises();
        await pickAnthropic(wrapper);
        expect(guardHooks.leave.length, "抽屉也要注册 leave + update 两条守卫").toBe(2);

        const decision = guardHooks.leave[0]() as Promise<boolean>;
        await flushPromises();
        const dialog = maybe('[data-testid="settings-leave-confirm"]');
        expect(dialog, "有草稿时换页必须拦下").not.toBeNull();
        expect(dialog?.textContent, "确认框要点名主体").toContain("ResearchAgent");
        expect(maybe('[data-testid="apd-unsaved-confirm"]'), "换页不该同时弹关抽屉确认").toBeNull();
        expect(wrapper.emitted("update:open"), "拦下期间抽屉不得自己关").toBeUndefined();

        await click("settings-leave-discard");
        await expect(decision, "丢弃 = 放行导航").resolves.toBe(true);
        wrapper.unmount();
    });

    it("换页确认「继续编辑」：取消导航，抽屉留在原地", async () => {
        const wrapper = mountDrawer();
        await flushPromises();
        await pickAnthropic(wrapper);

        const decision = guardHooks.leave[1]() as Promise<boolean>;
        await flushPromises();
        await click("settings-leave-keep");
        await expect(decision, "继续编辑 = 取消导航").resolves.toBe(false);
        expect(wrapper.emitted("update:open")).toBeUndefined();

        // 草稿仍在（task-98 验收②）：取消导航没有顺手清草稿 —— 关抽屉照样拦。
        q('[data-slot="dialog-close"]').click();
        await flushPromises();
        expect(
            maybe('[data-testid="apd-unsaved-confirm"]'),
            "取消换页后草稿必须还在",
        ).not.toBeNull();
        expect(maybe('[data-testid="settings-leave-confirm"]')).toBeNull();
        wrapper.unmount();
    });

    it("换页丢弃只丢换页那份：抽屉自己的草稿仍在，关抽屉照样弹 apd-unsaved-confirm", async () => {
        const wrapper = mountDrawer();
        await flushPromises();
        await pickAnthropic(wrapper);

        const decision = guardHooks.leave[0]() as Promise<boolean>;
        await flushPromises();
        expect(maybe('[data-testid="settings-leave-confirm"]')).not.toBeNull();
        await click("settings-leave-discard");
        await expect(decision, "丢弃 = 放行导航").resolves.toBe(true);
        expect(maybe('[data-testid="settings-leave-confirm"]'), "换页那份已丢").toBeNull();

        // 另一份（抽屉自己的未保存草稿）不得被顺手清掉：再关抽屉仍要确认。
        q('[data-slot="dialog-close"]').click();
        await flushPromises();
        expect(
            maybe('[data-testid="apd-unsaved-confirm"]'),
            "换页丢弃不得连带清掉关抽屉那份草稿（task-98 验收③）",
        ).not.toBeNull();
        expect(maybe('[data-testid="settings-leave-confirm"]')).toBeNull();
        expect(wrapper.emitted("update:open")).toBeUndefined();
        wrapper.unmount();
        document.body.innerHTML = "";
    });
});
