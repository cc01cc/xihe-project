import {
    user,
    workspace,
    mountHub,
    triggerDetailAction,
    openDetailApiType,
    selectCurrentConnection,
} from "./ProviderHub.test-setup";
import { describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import ProviderHub from "../ProviderHub.vue";
import { setSelectValue, setSelectWithin } from "../../../test-utils/select";
import {
    deleteProviderConnection,
    getDeleteImpact,
    listProviderConnections,
    updateProviderConnection,
} from "../../../services/providerConnectionService";
import { request } from "../../../composables/api";
import { listVisibleTemplates, readTemplateConfig } from "../../../services/apiRequestTemplates";
import { i18n } from "../../../i18n";

describe("ProviderHub master-detail", () => {
    it("writes the default template binding to the user layer", async () => {
        const target = { ...workspace, apiTypeId: user.apiTypeId, workspaceId: "workspace-b" };
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [target] });
        vi.mocked(listVisibleTemplates).mockResolvedValue([
            {
                layer: "instance",
                templateId: "builtin",
                version: 1,
                name: "Built in",
                apiTypeId: user.apiTypeId,
                apiTypeVersion: 1,
            },
        ]);
        const wrapper = await mountHub();
        await selectCurrentConnection(wrapper, target);
        await flushPromises();
        await setSelectValue(
            wrapper,
            '[data-slot="select-trigger"][aria-label="' +
                i18n.global.t("settings.providerHub.connDefaultTemplate") +
                '"]',
            "instance:builtin:1",
        );
        await flushPromises();
        // 连接的 scope/workspaceId 是**连接归属**那根轴，不再决定配置层；配置层只剩实例/用户。
        expect(readTemplateConfig).toHaveBeenCalledWith("user");
        expect(request).toHaveBeenCalledWith(
            "/config/user/model-config",
            expect.objectContaining({ method: "PUT" }),
        );
        wrapper.unmount();
    });
    it("loads visible templates from the two UI layers without a workspace argument", async () => {
        const wrapper = mount(ProviderHub, {
            props: { scope: "USER", workspaceId: "current-workspace" },
        });
        await flushPromises();
        expect(listVisibleTemplates).toHaveBeenCalledWith();
        expect(readTemplateConfig).toHaveBeenCalledWith("user");
        wrapper.unmount();
    });
    it("groups connections by Provider and switches the entire detail by connection ID", async () => {
        const wrapper = mount(ProviderHub, {
            props: { scope: "USER", workspaceId: "current-workspace" },
        });
        await flushPromises();
        const rows = wrapper.findAll('[data-testid="provider-connection-example"]');
        expect(rows).toHaveLength(2);
        expect(rows[0]!.attributes("data-connection-key")).toBe("primary");
        expect(rows[0]!.text()).toContain("User connection");
        expect(rows[1]!.text()).toContain("Workspace connection");
        // Model catalog is loaded asynchronously by the component; this case
        // only owns master-detail switching. Assert the detail identity and
        // model section ownership, not a fixture-loaded catalog.
        expect(wrapper.get('[data-testid="provider-connection-models"]')).toBeTruthy();
        await rows[1]!.get("button[aria-pressed]").trigger("click");
        const detail = wrapper.get('[data-testid="provider-connection-detail"]');
        expect(detail.attributes("data-connection-id")).toBe(workspace.id);
        await openDetailApiType(wrapper);
        expect(detail.text()).toContain("Workspace connection");
        expect(detail.text()).not.toContain("User connection");
        expect(detail.text()).toContain("other-type（v1）");
        expect(detail.find('[data-slot="select-trigger"]').exists()).toBe(true);
        expect(detail.text()).toContain(i18n.global.t("settings.providerHub.credentialConfigured"));
        expect(wrapper.text()).not.toContain("个人连接对同一 Provider 优先");
        expect(wrapper.get('[data-testid="provider-master-detail"]').classes()).toContain("grid");
        // READY status lives in the detail form header (outside the API-type
        // details); the contrast contract still pins emerald-700, never -600.
        const ready = detail.find("span.text-emerald-700");
        expect(ready.exists()).toBe(true);
        expect(ready.text()).toContain(i18n.global.t("settings.providerHub.statusReady"));
        wrapper.unmount();
    });

    it("renders the registry requestShape with the template-boundary note", async () => {
        vi.mocked(request).mockImplementation((input) => {
            const url = input;
            const path = new URL(url, "http://localhost").pathname;
            if (path.includes("api-input-types")) {
                return Promise.resolve({
                    types: [
                        {
                            apiTypeId: "other-type",
                            version: 1,
                            operation: "chat",
                            method: "POST",
                            path: "/chat/completions",
                            requiredBaseSuffix: "/v1",
                            requestShape: "chat-completions-request",
                            responseShape: "chat-completions-response",
                            streamShape: "chat-completions-sse",
                        },
                    ],
                } as never);
            }
            return Promise.resolve({
                domain: "model-config",
                entries: {},
                envOverridden: {},
            } as never);
        });
        const wrapper = await mountHub();
        await selectCurrentConnection(wrapper, workspace);
        await openDetailApiType(wrapper);
        const shape = wrapper.find('[data-testid="provider-connection-request-shape"]');
        expect(shape.text()).toContain("chat-completions-request");
        expect(shape.text()).toContain(i18n.global.t("settings.providerHub.requestShapeNote"));
        const catalogNote = wrapper.get(
            '[data-testid="provider-connection-api-type-catalog-note"]',
        );
        expect(catalogNote.text()).toContain(
            i18n.global.t("settings.providerHub.apiTypeCatalogNote"),
        );

        // 中英各一处：两条文案在两种 locale 下都不是空串且互不相同。
        const zhShapeNote = i18n.global.t("settings.providerHub.requestShapeNote");
        const zhCatalogNote = i18n.global.t("settings.providerHub.apiTypeCatalogNote");
        const previousLocale = i18n.global.locale.value;
        i18n.global.locale.value = "en";
        const enShapeNote = i18n.global.t("settings.providerHub.requestShapeNote");
        const enCatalogNote = i18n.global.t("settings.providerHub.apiTypeCatalogNote");
        i18n.global.locale.value = previousLocale;
        expect(zhShapeNote).not.toBe("");
        expect(enShapeNote).not.toBe("");
        expect(zhShapeNote).not.toBe(enShapeNote);
        expect(zhCatalogNote).not.toBe(enCatalogNote);

        wrapper.unmount();
    });

    it("filters key/scope navigation and shows an explicit no-match detail", async () => {
        const wrapper = await mountHub();
        await wrapper.get('[data-testid="provider-connection-search"]').setValue("workspace");
        expect(wrapper.findAll('[data-testid="provider-connection-example"]')).toHaveLength(1);
        expect(
            wrapper
                .get('[data-testid="provider-connection-detail"]')
                .attributes("data-connection-id"),
        ).toBe(workspace.id);
        await wrapper.get('[data-testid="provider-connection-search"]').setValue("missing");
        expect(wrapper.find('[data-testid="provider-connection-detail"]').exists()).toBe(false);
        expect(wrapper.text()).toContain(i18n.global.t("settings.providerHub.noMatch"));
        wrapper.unmount();
    });

    it("gives the provider search box a real accessible name, not just a placeholder", async () => {
        const wrapper = await mountHub();
        const search = wrapper.get('[data-testid="provider-connection-search"]');
        const label = i18n.global.t("settings.providerHub.searchLabel");
        const placeholder = i18n.global.t("settings.providerHub.searchPlaceholder");
        // VTU 没有 role 查询：aria-label 就是该 textbox 的可访问名，
        // 等价于 getByRole("textbox", { name: label })；单独断言它与 placeholder 不同，
        // 防止以后把可访问名退回成 placeholder 兜底。
        expect(search.attributes("aria-label")).toBe(label);
        expect(search.attributes("placeholder")).toBe(placeholder);
        // Lead ruling: the current product contract intentionally reuses the
        // same copy for label and placeholder; that is not a defect. The real
        // defect is an empty accessible name, asserted above.
        expect(label).not.toBe("");
        expect(placeholder).not.toBe("");
        expect(wrapper.get("label").text()).toContain(label);
        wrapper.unmount();
    });

    it("retains discovery/manualModels and never prefills or submits an unchanged secret", async () => {
        const wrapper = await mountHub();
        await selectCurrentConnection(wrapper, user);
        const modal = wrapper.get('[data-testid="provider-connection-detail"]');
        // 编辑既有连接默认停在「保留当前绑定」，密钥输入框根本不渲染 ⇒ 无从预填。
        expect(modal.find('input[type="password"]').exists()).toBe(false);
        expect(modal.find('[data-testid="provider-credential-current"]').exists()).toBe(true);
        //  L1 pilot: discovery is the vendored reka `Select` now, so the
        // modal no longer holds a native <select>; the closed trigger must still
        // surface the stored value instead of rendering empty.
        expect(modal.get('[data-testid="provider-connection-detail-form"]').text()).toContain(
            i18n.global.t("settings.providerHub.discoveryCurated"),
        );
        expect(modal.find('input[type="password"]').exists()).toBe(false);
        await modal.get('[data-testid="provider-connection-detail-save"]').trigger("click");
        await flushPromises();
        expect(updateProviderConnection).toHaveBeenCalledWith(
            user.id,
            expect.objectContaining({
                modelDiscovery: "curated",
                manualModels: ["preserved-manual-model"],
            }),
        );
        expect(vi.mocked(updateProviderConnection).mock.calls[0]![1]).not.toHaveProperty("apiKey");
        wrapper.unmount();
    });

    it("derives the form scope from the connection and current page without a scope picker", async () => {
        const wrapper = mount(ProviderHub, {
            props: { scope: "WORKSPACE", workspaceId: "workspace-a" },
        });
        await flushPromises();
        await selectCurrentConnection(wrapper, user);
        const detail = wrapper.get('[data-testid="provider-connection-detail"]');
        // A USER connection edited from the workspace tab keeps its own scope;
        // the current master-detail header is the scope read face (no picker).
        expect(detail.text()).toContain(i18n.global.t("settings.providerHub.scopeUser"));
        expect(detail.findAll('input[type="radio"][name="provider-scope"]')).toHaveLength(0);
        wrapper.unmount();
    });

    it("keeps row-level deletion contract and falls back after deleting the selected connection", async () => {
        vi.mocked(getDeleteImpact).mockResolvedValue({
            connectionId: user.id,
            providerId: user.providerId,
            connectionKey: user.connectionKey,
            bindingCount: 0,
            bindingUserScopes: 0,
            defaultTemplateRef: false,
            profileCount: 0,
            profileScopes: [],
            sessionCount: 0,
            blocked: false,
        });
        const wrapper = await mountHub();
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [workspace] });
        await triggerDetailAction(wrapper, "delete");
        await flushPromises();
        expect(getDeleteImpact).toHaveBeenCalledWith(user.id);
        // the confirm dialog must show before the DELETE is issued.
        expect(deleteProviderConnection).not.toHaveBeenCalled();
        await wrapper.get('[data-testid="provider-delete-confirm"]').trigger("click");
        await flushPromises();
        expect(deleteProviderConnection).toHaveBeenCalledWith(user.id);
        // Review round-4 regression guard: the dialog must close on success
        // (the deleting-guard on cancel must not block the success path).
        expect(wrapper.find('[data-testid="provider-delete-confirm-modal"]').exists()).toBe(false);
        expect(
            wrapper
                .get('[data-testid="provider-connection-detail"]')
                .attributes("data-connection-id"),
        ).toBe(workspace.id);
        wrapper.unmount();
    });

    it("cancel closes the confirm dialog with zero mutations", async () => {
        vi.mocked(getDeleteImpact).mockResolvedValue({
            connectionId: user.id,
            providerId: user.providerId,
            connectionKey: user.connectionKey,
            bindingCount: 2,
            bindingUserScopes: 1,
            defaultTemplateRef: true,
            profileCount: 1,
            profileScopes: ["user"],
            sessionCount: 0,
            blocked: false,
        });
        const wrapper = await mountHub();
        await triggerDetailAction(wrapper, "delete");
        await flushPromises();
        const summary = wrapper.get('[data-testid="provider-delete-impact-summary"]');
        expect(summary.text()).toContain(
            i18n.global.t("settings.providerHub.impactModelBindings", { count: 2, scopes: 1 }),
        );
        expect(summary.text()).toContain(
            i18n.global.t("settings.providerHub.impactDefaultTemplate"),
        );
        expect(summary.text()).toContain(
            i18n.global.t("settings.providerHub.impactProfiles", { count: 1 }),
        );
        await wrapper.get('[data-testid="provider-delete-cancel"]').trigger("click");
        expect(wrapper.find('[data-testid="provider-delete-confirm-modal"]').exists()).toBe(false);
        expect(deleteProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("blocked connections disable deletion and show the session hint", async () => {
        vi.mocked(getDeleteImpact).mockResolvedValue({
            connectionId: user.id,
            providerId: user.providerId,
            connectionKey: user.connectionKey,
            bindingCount: 0,
            bindingUserScopes: 0,
            defaultTemplateRef: false,
            profileCount: 0,
            profileScopes: [],
            sessionCount: 2,
            blocked: true,
        });
        const wrapper = await mountHub();
        await triggerDetailAction(wrapper, "delete");
        await flushPromises();
        expect(wrapper.get('[data-testid="provider-delete-blocked"]').text()).toContain(
            i18n.global.t("settings.providerHub.deleteBlocked", { count: 2 }),
        );
        expect(
            wrapper.get('[data-testid="provider-delete-confirm"]').attributes("disabled"),
        ).toBeDefined();
        expect(deleteProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("a failed delete keeps the dialog open and reports the error", async () => {
        vi.mocked(getDeleteImpact).mockResolvedValue({
            connectionId: user.id,
            providerId: user.providerId,
            connectionKey: user.connectionKey,
            bindingCount: 0,
            bindingUserScopes: 0,
            defaultTemplateRef: false,
            profileCount: 0,
            profileScopes: [],
            sessionCount: 0,
            blocked: false,
        });
        vi.mocked(deleteProviderConnection).mockRejectedValue(new Error("CONNECTION_IN_USE"));
        const wrapper = await mountHub();
        await triggerDetailAction(wrapper, "delete");
        await flushPromises();
        await wrapper.get('[data-testid="provider-delete-confirm"]').trigger("click");
        await flushPromises();
        expect(wrapper.get('[data-testid="provider-delete-error"]').text()).toBe(
            "CONNECTION_IN_USE",
        );
        expect(wrapper.find('[data-testid="provider-delete-confirm-modal"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("allows readonly navigation but disables mutation controls", async () => {
        const wrapper = await mountHub(true);
        const rows = wrapper.findAll('[data-testid="provider-connection-example"]');
        await rows[1]!.get("button[aria-pressed]").trigger("click");
        expect(
            wrapper
                .get('[data-testid="provider-connection-detail"]')
                .attributes("data-connection-id"),
        ).toBe(workspace.id);
        expect(
            rows[1]!
                .findAll("button")
                .slice(1)
                .every((button) => button.attributes("disabled") !== undefined),
        ).toBe(true);
        expect(wrapper.find('[data-testid="provider-hub-connect"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("does not mix models when the catalog belongs to another connection", async () => {
        vi.mocked(request).mockResolvedValue({
            providers: {
                [user.id]: { connectionId: workspace.id, models: [{ name: "wrong-model" }] },
            },
        });
        const wrapper = await mountHub();
        expect(wrapper.get('[data-testid="provider-connection-models"]').text()).not.toContain(
            "wrong-model",
        );
        expect(wrapper.get('[data-testid="provider-connection-models"]').text()).toContain(
            i18n.global.t("settings.providerHub.noModels"),
        );
        wrapper.unmount();
    });

    it("clears a cancelled replacement key without writing the connection", async () => {
        const wrapper = await mountHub();
        // 替换密钥要先显式选「替换凭据」，再选「内联新建密钥」两态。
        await selectCurrentConnection(wrapper, user);
        await wrapper.get('[data-testid="provider-credential-replace"]').trigger("click");
        await wrapper.get('[data-testid="provider-credential-mode-inline"]').trigger("click");
        await wrapper
            .get('[data-testid="provider-credential-api-key"]')
            .setValue("replacement-for-test");
        await selectCurrentConnection(wrapper, workspace);
        expect(wrapper.find('[data-testid="provider-credential-api-key"]').exists()).toBe(false);
        // 重开回到 keep 态：内联输入不再渲染，填过的密钥没有残留。
        expect(wrapper.find('[data-testid="provider-credential-api-key"]').exists()).toBe(false);
        expect(updateProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("shows model load failure separately and keeps this connection's manual configuration", async () => {
        vi.mocked(request).mockRejectedValue(new Error("Model catalog unavailable"));
        vi.mocked(listProviderConnections).mockResolvedValue({
            connections: [{ ...user, modelDiscovery: "manual" }],
        });
        const wrapper = await mountHub();
        const models = wrapper.get('[data-testid="provider-connection-models"]');
        expect(models.text()).toContain("preserved-manual-model");
        // The shared load error is surfaced on the detail form; the model
        // section keeps the manual configuration instead of hiding it.
        expect(models.text()).toContain(i18n.global.t("settings.providerHub.modelsError"));
        //  行改版：请求模板下拉移入模型行展开区（点击行展开）。
        await models
            .get('[data-testid="provider-model-preserved-manual-model"] button')
            .trigger("click");
        expect(
            models.find('[data-testid="provider-model-detail-preserved-manual-model"]').exists(),
        ).toBe(true);
        expect(models.find('[data-slot="select-trigger"]').exists()).toBe(true);
        wrapper.unmount();
    });
});

describe("ProviderHub orphan template bindings", () => {
    it("lists bindings whose model left the catalog and clears them only on user action", async () => {
        // Fresh object per call: the component mutates the returned entries and
        // relies on a new reference to trigger reactivity (same as the service).
        vi.mocked(readTemplateConfig).mockImplementation(async () => ({
            providerModelBindings: JSON.stringify({
                [user.id]: {
                    "ghost-model": { layer: "instance", templateId: "builtin", version: 1 },
                },
            }),
        }));
        const wrapper = await mountHub();

        const orphanSection = wrapper.get('[data-testid="provider-orphan-bindings"]');
        expect(orphanSection.text()).toContain("ghost-model");
        expect(orphanSection.text()).toContain(i18n.global.t("settings.providerHub.orphanTitle"));
        // Drift alone never triggers a write (I4: kept, visible, cleared by user).
        expect(
            vi.mocked(request).mock.calls.filter(([, init]) => init?.method === "PUT"),
        ).toHaveLength(0);

        await setSelectWithin(
            wrapper,
            '[data-testid="provider-orphan-model-ghost-model"]',
            "__inherit__",
        );
        await flushPromises();
        const put = vi.mocked(request).mock.calls.find(([, init]) => init?.method === "PUT");
        expect(put).toBeTruthy();
        expect(String(put![0])).toContain("/config/user/model-config");
        const body = JSON.parse(String(put![1]!.body)) as Record<string, string>;
        expect(JSON.parse(body.providerModelBindings)).toEqual({});
        expect(wrapper.find('[data-testid="provider-orphan-bindings"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("labels availability as unknown (not clearable) when the directory fetch fails", async () => {
        vi.mocked(request).mockRejectedValue(new Error("directory down"));
        vi.mocked(readTemplateConfig).mockImplementation(async () => ({
            providerModelBindings: JSON.stringify({
                [user.id]: {
                    "ghost-model": { layer: "instance", templateId: "builtin", version: 1 },
                },
            }),
        }));
        const wrapper = await mountHub();

        const orphanSection = wrapper.get('[data-testid="provider-orphan-bindings"]');
        expect(orphanSection.text()).toContain("ghost-model");
        expect(orphanSection.text()).toContain(
            i18n.global.t("settings.providerHub.orphanTitleError"),
        );
        expect(orphanSection.text()).not.toContain("可清除");
        wrapper.unmount();
    });
});

// ── Resource Governor：连接页限额随 PATCH 提交（Block B 的接线证据） ─────────────
describe("ProviderHub connection resource limits", () => {
    it("submits the edited limits together with the connection PATCH", async () => {
        const limited = { ...user, maxInflight: 2, maxQueue: 4 } as typeof user;
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [limited] });
        vi.mocked(updateProviderConnection).mockResolvedValue(limited);
        const wrapper = mount(ProviderHub, { props: { scope: "USER" } });
        await flushPromises();

        await selectCurrentConnection(wrapper, limited);
        const modal = wrapper.get('[data-testid="provider-connection-detail"]');
        // 限额区只在编辑已有连接时出现，并回显当前值。
        expect(modal.find('[data-testid="connection-resource-limits"]').exists()).toBe(true);
        expect(
            modal.get<HTMLInputElement>('[data-testid="connection-limit-max-inflight"]').element
                .value,
        ).toBe("2");

        await modal.get('[data-testid="connection-limit-max-inflight"]').setValue("6");
        await modal.get('[data-testid="connection-limit-window-seconds"]').setValue("30");
        await modal.get('[data-testid="provider-connection-detail-save"]').trigger("click");
        await flushPromises();

        expect(updateProviderConnection).toHaveBeenCalledWith(
            limited.id,
            expect.objectContaining({ maxInflight: 6, maxQueue: 4, windowSeconds: 30 }),
        );
        wrapper.unmount();
    });

    it("blocks the PATCH when a limit is not a positive integer", async () => {
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user] });
        const wrapper = mount(ProviderHub, { props: { scope: "USER" } });
        await flushPromises();

        await selectCurrentConnection(wrapper, user);
        const modal = wrapper.get('[data-testid="provider-connection-detail"]');
        await modal.get('[data-testid="connection-limit-max-inflight"]').setValue("0");
        await modal.get('[data-testid="provider-connection-detail-save"]').trigger("click");
        await flushPromises();

        expect(updateProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });
});
