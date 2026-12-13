import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { nextTick } from "vue";
import type * as apiModule from "../../../composables/api";
import { api, ApiError } from "../../../composables/api";
import { i18n } from "../../../i18n";
import AgentPrincipalDetailDrawer, {
    type AgentPrincipalDetail,
} from "../AgentPrincipalDetailDrawer.vue";
import { setSelectValue } from "../../../test-utils/select";

/**
 * 模型段改成「连接 → 模型」三级选择（复用 AgentModelBindingFields），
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
 * the governance block only mounts with a workspaceId and reads through the shared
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
 * 抽屉里新接了路由级离开守卫（`useDraftLeaveGuard`），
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
 *  · 主体详情抽屉（user 层可写口径）。
 *
 * <p>要咬住的不是「字段渲没渲染」，而是四条会静默翻车的契约：</p>
 * <ol>
 *  <li><b>分区只发自己的键</b>：PATCH 是 `additionalProperties:false` + absent = 不触碰；
 *  多发一个键就会覆盖别的分区（尤其 `hooks`/`contextPolicy` 是整对象替换）；</li>
 *  <li><b>记忆是合并不是替换</b>：只翻 `memory.enabled`，`writeMode`/`types` 必须原样带回去；</li>
 *  <li><b>清空 = 显式 null</b>（不是省略、不是空对象）；</li>
 *  <li><b>授权/预设门在 CP</b>：403 `GUARD_*` / `AGENT_PRINCIPAL_OWNER_MISMATCH` 映射为可操作文案，
 *  页面不出现原始英文 detail。</li>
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

/**
 *  缺口二（抽屉段）：换页（路由离开）与关抽屉是**两个动作**，草稿只判一次、提示各弹一个。
 *
 * <p>钉两件事：① 关抽屉只弹「未保存，关不关」，路由守卫不被触碰；② 换页只弹「未保存，走不走」，
 * 抽屉不会自己关（`update:open` 一次都不发）。两条都断言另一个对话框不在场 —— 这就是「互不串」。</p>
 */
describe("AgentPrincipalDetailDrawer · 换页与关抽屉互不串", () => {
    beforeEach(() => {
        guardHooks.leave.length = 0;
        document.body.innerHTML = "";
    });

    /**
     * 抽屉是**常驻挂载**的（`open=false` 也在 setup 里注册守卫）。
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

        // 草稿仍在：取消导航没有顺手清草稿 —— 关抽屉照样拦。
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

describe("AgentPrincipalDetailDrawer", () => {
    it("身份/人设只读呈现：persona 显示模板名与版本化说明", async () => {
        mountDrawer();
        await flushPromises();

        expect(q('[data-testid="agent-principal-detail-title"]').textContent).toContain(
            "ResearchAgent",
        );
        expect(q('[data-testid="apd-identity"]').textContent).toContain("ResearchAgent");
        expect(q('[data-testid="apd-persona"]').textContent).toContain("Researcher");
        // 模板来源仍记录在创建时，但人设本身可改并按版本保存。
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

        // 布尔控件的提交点就是它自己 —— 保存按钮必须不存在。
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

    it("保存点收敛：三段表单共用一个提交点、分区保存键为 0，记忆组只有开关", async () => {
        mountDrawer({ editableSections: ["model", "delegation", "memory", "hooks"] });
        await flushPromises();

        // 分区保存键必须彻底消失（计数 0），只剩页脚统一提交点。
        for (const testid of ["apd-model-save", "apd-delegation-save", "apd-hooks-save"]) {
            expect(document.body.querySelectorAll('[data-testid="' + testid + '"]').length).toBe(0);
        }
        expect(document.body.querySelectorAll('[data-testid="apd-save-all"]').length).toBe(1);
        expect(maybe('[data-testid="apd-memory-save"]')).toBeNull();
        expect(document.body.querySelectorAll('[data-testid="apd-memory-switch"]').length).toBe(1);
    });

    it("统一提交点：无草稿时禁用；多段有草稿时一次点击按段顺序 PATCH", async () => {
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
});
