import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import { createMemoryHistory, createRouter } from "vue-router";
import { messages as realMessages } from "../../../i18n";
import ConfigLayerPanels from "../ConfigLayerPanels.vue";
import { useConfigStore } from "../../../stores/config";

/**
 * task-2167 ui lane：从**已移除的死页** `views/settings/ConfigSettings.spec.ts` 迁来的
 * 层×键读面断言（缺哪条迁哪条，不搬整套页级壳）。
 *
 * <p>为什么迁：死页只证明了「旧 tabbed 页能用」，而它背后真正在产的是
 * `ConfigLayerPanels` 的**逐键层属**语义 —— 实例专属键落到下层必须**可见 + 禁用 + 徽标**
 * （PLAN-0752 design §5.1「隐藏会让用户以为没有这项」），env 覆盖必须锁定值且与输入互斥。
 * 这两条在全仓此前只有死页在断言；删页不迁就是静默丢守卫。</p>
 *
 * <p>已由现居 spec 覆盖、**不重复迁**的条目见票面：
 * env 锁定徽标 = `ConfigDomainPanel.spec.ts` TC10/TC11；`askActionClasses` PUT 形状 =
 * `ConfigLayerPanels.approval.spec.ts`；provider 分区/单一 ProviderHub =
 * `ConfigLayerPanels.llm.spec.ts`；域注册矩阵 = `stores/__tests__/configStore.spec.ts` 域注册矩阵块。</p>
 */
const i18n = createI18n({
    legacy: false,
    locale: "en",
    messages: {
        en: {
            ...realMessages.en,
            settings: {
                ...(realMessages.en.settings as Record<string, unknown>),
                // ConfigDomainPanel 只在锁定时读这两串；缺键会让 t() 原样回显裸键。
                configSourceEnv: "env",
                envLockedHint: "env override",
                adminLockedBadge: "Admin locked",
                adminLockReason: "Admin locked: {reason}",
                adminLockValueAtInstance: "Pinned at the instance layer",
                notSet: "(not set)",
                empty: "(empty)",
                resetToDefault: "Reset",
                configCardFieldCount: "{count} fields",
                configCardExpandHint: "Expand to see all settings",
                configGroupBasic: "Basics",
                configGroupLoop: "Loop protection",
                configGroupBudget: "Run budgets",
                configGroupCeiling: "Hard ceilings",
                configGroupCount: "{count} items",
                configSourceInstance: "instance",
                configSourceOverridable: "Overridable",
                configSourceInstanceOnly: "Instance only",
                configSourceInheritedAbove: "Inherited from above",
                configSourceReadonly: "Read-only",
                configSourceUser: "Personal override",
                configSourceUserOverride: "Overridden personally",
                configSourceNone: "Not set",
                configKeyInstanceOnlyBadge: "Instance only",
                configKeyInstanceOnlyHint: "This key only takes effect at the instance layer",
                driftedBadge: "Drifted",
                driftedOption: "Drifted: {value}",
                driftedClear: "Clear",
                driftedHint: "Not in candidates",
                customOption: "Custom",
                customPlaceholder: "Enter",
                customBack: "Back to candidates",
                jsonValid: "Valid JSON",
                jsonFormat: "Format",
            },
            common: {
                ...(realMessages.en.common as Record<string, unknown>),
                save: "Save",
                reset: "Reset",
                cancel: "Cancel",
                close: "Close",
                loading: "Loading",
                retry: "Retry",
            },
        },
    },
});

const router = createRouter({
    history: createMemoryHistory(),
    routes: [{ path: "/settings/instance/agent-config", component: { template: "<div />" } }],
});

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(message?: unknown) => string | number>(),
        error: vi.fn<(message?: unknown) => string | number>(),
        warning: vi.fn<(message?: unknown) => string | number>(),
        info: vi.fn<(message?: unknown) => string | number>(),
    },
}));

/** 只用 `agent-config`（通用表单域，不需要 ProviderHub / 模板面板等专用壳）。 */
async function mountAgentConfig(layer: "instance" | "user") {
    vi.spyOn(globalThis, "fetch").mockImplementation(() =>
        Promise.resolve(new Response(JSON.stringify({ providers: [] }), { status: 200 })),
    );
    const pinia = createPinia();
    setActivePinia(pinia);
    const config = useConfigStore();
    vi.spyOn(config, "fetchModels").mockResolvedValue(undefined);
    vi.spyOn(config, "loadLayerDomains").mockResolvedValue(undefined);
    const wrapper = mount(ConfigLayerPanels, {
        props: { layer, domain: "agent-config" },
        global: {
            plugins: [pinia, i18n, router],
            stubs: { AgentTemplatesPanel: true, ConfigSourceSummary: true },
        },
    });
    await flushPromises();
    return wrapper;
}

/** model-config 走专用 ProviderHub 分区；这里只需要它「不落回模板壳」的页级判据。 */
async function mountModelConfig(input: { failMeta: boolean }) {
    vi.spyOn(globalThis, "fetch").mockImplementation((request) => {
        const url = typeof request === "string" ? request : request.url;
        if (input.failMeta && (url.includes("api-input-types") || url.includes("model-config"))) {
            return Promise.resolve(new Response("{}", { status: 500 }));
        }
        return Promise.resolve(new Response(JSON.stringify({ providers: [] }), { status: 200 }));
    });
    const pinia = createPinia();
    setActivePinia(pinia);
    const config = useConfigStore();
    vi.spyOn(config, "fetchModels").mockResolvedValue(undefined);
    vi.spyOn(config, "loadLayerDomains").mockResolvedValue(undefined);
    const wrapper = mount(ConfigLayerPanels, {
        props: { layer: "user", domain: "model-config" },
        global: {
            plugins: [pinia, i18n, router],
            stubs: {
                ProviderHub: true,
                ModelConfigOverridesSection: true,
                ConfigSourceSummary: true,
            },
        },
    });
    await flushPromises();
    return wrapper;
}

describe("ConfigLayerPanels 层×键读面（迁自死页 ConfigSettings.spec）", () => {
    beforeEach(() => {
        vi.restoreAllMocks();
    });

    it("用户层：agent-config 可写键仍是可编辑控件（不是只读行）", async () => {
        const wrapper = await mountAgentConfig("user");
        const row = wrapper.get('[data-testid="config-field-agent-config-runMaxTurns"]');
        expect(row.find("input").exists()).toBe(true);
        expect(row.find("input").attributes("disabled")).toBeUndefined();
        wrapper.unmount();
    });

    it("用户层：实例专属键保留为只读行 + 「仅实例层」徽标（不静默消失）", async () => {
        const wrapper = await mountAgentConfig("user");
        // 值键与硬上限都要能取到行：隐藏会让用户以为没有这项（PLAN-0752 design §5.1）。
        expect(wrapper.find('[data-testid="config-field-agent-config-runMaxTurns"]').exists()).toBe(
            true,
        );
        const ceiling = wrapper.get('[data-testid="config-field-agent-config-runMaxTurnsCeiling"]');
        expect(ceiling.find("input").exists()).toBe(true);
        expect(ceiling.find("input").attributes("disabled")).toBeDefined();
        const badge = ceiling.find(
            '[data-testid="config-key-layer-badge-agent-config-runMaxTurnsCeiling"]',
        );
        expect(badge.exists()).toBe(true);
        expect(badge.text()).not.toBe("");
        wrapper.unmount();
    });

    it("实例层：env 覆盖的 defaultTimeoutSecs 锁定为值 + env 徽标，maxTimeoutSecs 仍可编辑", async () => {
        vi.spyOn(globalThis, "fetch").mockImplementation(() =>
            Promise.resolve(
                new Response(
                    JSON.stringify({
                        domain: "job-policy",
                        entries: { defaultTimeoutSecs: "3600", maxTimeoutSecs: "0" },
                        envOverridden: { defaultTimeoutSecs: "7200" },
                    }),
                    { status: 200 },
                ),
            ),
        );
        const pinia = createPinia();
        setActivePinia(pinia);
        const config = useConfigStore();
        vi.spyOn(config, "fetchModels").mockResolvedValue(undefined);
        vi.spyOn(config, "loadLayerDomains").mockResolvedValue(undefined);
        config.envOverridden["job-policy"] = { defaultTimeoutSecs: "7200" };
        const wrapper = mount(ConfigLayerPanels, {
            props: { layer: "instance", domain: "job-policy" },
            global: { plugins: [pinia, i18n, router], stubs: { ConfigSourceSummary: true } },
        });
        await flushPromises();

        const locked = wrapper.get('[data-testid="config-env-lock-job-policy-defaultTimeoutSecs"]');
        expect(locked.text()).toBe("7200");
        expect(
            wrapper
                .get('[data-testid="config-field-job-policy-defaultTimeoutSecs"]')
                .find("input")
                .exists(),
        ).toBe(false);
        // 来源徽标：被 env 锁定的值与开关处在同一行（不是只给一句提示）。
        expect(
            wrapper
                .find('[data-testid="config-env-lock-chip-job-policy-defaultTimeoutSecs"]')
                .exists(),
        ).toBe(true);
        const maxRow = wrapper.get('[data-testid="config-field-job-policy-maxTimeoutSecs"]');
        expect(maxRow.find("input").exists()).toBe(true);
        expect(maxRow.find("input").attributes("disabled")).toBeUndefined();
        wrapper.unmount();
    });

    it("实例层：运行预算 6 键全部渲染可编辑 input；指纹开关两层都是 select", async () => {
        const wrapper = await mountAgentConfig("instance");
        for (const key of [
            "runMaxTurns",
            "runMaxElapsedSeconds",
            "runMaxTokens",
            "runMaxTurnsCeiling",
            "runMaxElapsedSecondsCeiling",
            "runMaxTokensCeiling",
        ]) {
            const row = wrapper.get(`[data-testid="config-field-agent-config-${key}"]`);
            expect(row.find("input").exists(), `${key} must render an input`).toBe(true);
            expect(
                row.find("input").attributes("disabled"),
                `${key} must be editable`,
            ).toBeUndefined();
        }
        wrapper.unmount();

        for (const layer of ["instance", "user"] as const) {
            const panels = await mountAgentConfig(layer);
            const row = panels.get(
                '[data-testid="config-field-agent-config-providerRequestFingerprintEnabled"]',
            );
            expect(row.exists(), `${layer}: fingerprint row`).toBe(true);
            expect(
                row.find('[data-slot="select-trigger"]').exists(),
                `${layer}: fingerprint must be a select`,
            ).toBe(true);
            panels.unmount();
        }
    });

    it("model-config 页：只有 ProviderHub 分区，不落回模板壳（元数据失败亦然）", async () => {
        for (const failMeta of [false, true]) {
            const wrapper = await mountModelConfig({ failMeta });
            expect(wrapper.find('[data-testid="provider-partition"]').exists()).toBe(true);
            // WUI-004 / WUI-2164：模板编辑器只在资源区；设置页不得回退成第二编辑器或迁移卡。
            expect(wrapper.find('[data-testid="model-config-panel"]').exists()).toBe(false);
            expect(wrapper.find('[data-testid="model-templates-moved"]').exists()).toBe(false);
            wrapper.unmount();
        }
    });
});
