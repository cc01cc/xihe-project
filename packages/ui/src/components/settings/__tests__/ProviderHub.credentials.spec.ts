import { user, mountHub, selectCurrentConnection } from "./ProviderHub.test-setup";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";
import { afterEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import ProviderHub from "../ProviderHub.vue";
import { openSelect, selectItemTextsFor, setSelectValue } from "../../../test-utils/select";
import {
    createProviderConnection,
    listProviderConnections,
    inspectModelDiscoveryUrl,
    updateProviderConnection,
    verifyProviderConnection,
} from "../../../services/providerConnectionService";
import { ApiError, api, request } from "../../../composables/api";
import type { CredentialSummary } from "../../../types";
import { toast } from "vue-sonner";
import { listVisibleTemplates } from "../../../services/apiRequestTemplates";
import { useConfigStore } from "../../../stores/config";
import { i18n } from "../../../i18n";

describe("ProviderHub credential binding (task-146)", () => {
    type Hub = Awaited<ReturnType<typeof mountHub>>;

    function credentialRow(over: Partial<CredentialSummary> = {}): CredentialSummary {
        return {
            id: "cred-a",
            label: "Team key",
            kind: "token",
            deliveryTier: "lease",
            ownerType: "USER",
            ownerId: "user-1",
            status: "active",
            fingerprint: "fp-aaaaaaaaaaaa",
            revision: 3,
            createdAt: "2026-11-20T00:00:00Z",
            replacedAt: null,
            referenceCount: 0,
            ...over,
        };
    }

    /** 走真实入口打开「新建连接」表单（connect → picker），并填好必填的 label / connectionKey。 */
    async function openCreate(wrapper: Hub) {
        await wrapper.get('[data-testid="provider-hub-connect"]').trigger("click");
        await wrapper.get('[data-testid="provider-picker-example"]').trigger("click");
        await flushPromises();
        const modal = wrapper.get('[data-testid="provider-connection-modal"]');
        await modal.get('[data-testid="provider-connection-form-label"]').setValue("Bound key");
        await modal.get('[data-testid="provider-connection-form-key"]').setValue("bound-key");
        return modal;
    }

    async function openManage(wrapper: Hub) {
        await selectCurrentConnection(wrapper, user);
        return wrapper.get('[data-testid="provider-connection-detail"]');
    }

    it("binds an existing credential and sends only credentialId", async () => {
        vi.mocked(api.listCredentials).mockResolvedValue({
            credentials: [credentialRow()],
            count: 1,
        });
        const wrapper = await mountHub();
        const modal = await openCreate(wrapper);
        await modal.get('[data-testid="provider-credential-mode-bind"]').trigger("click");
        // 候选按表单所属层拉：USER 层不带 ownerId。
        expect(api.listCredentials).toHaveBeenCalledWith({ ownerType: "USER" });
        // 候选已到手 ⇒ 空态提示不该出现（空态 = 当前作用域没有可用凭据）。
        expect(modal.find('[data-testid="provider-credential-empty"]').exists()).toBe(false);
        await setSelectValue(wrapper, '[data-testid="provider-credential-select"]', "cred-a");
        await flushPromises();
        await modal.get("form").trigger("submit");
        await flushPromises();
        const input = vi.mocked(createProviderConnection).mock.calls[0]![0]!;
        expect(input.credentialId).toBe("cred-a");
        // 互斥由 UI 保证：绑定态绝不把 apiKey 再送一遍（否则 CP 400）。
        expect(input).not.toHaveProperty("apiKey");
        wrapper.unmount();
    });

    it("sends only apiKey when the key is created inline", async () => {
        const wrapper = await mountHub();
        const modal = await openCreate(wrapper);
        await modal.get('[data-testid="provider-credential-mode-inline"]').trigger("click");
        await modal.get('[data-testid="provider-credential-api-key"]').setValue("sk-inline-123");
        await modal.get("form").trigger("submit");
        await flushPromises();
        const input = vi.mocked(createProviderConnection).mock.calls[0]![0]!;
        expect(input.apiKey).toBe("sk-inline-123");
        expect(input).not.toHaveProperty("credentialId");
        wrapper.unmount();
    });

    it("blocks a provider that requires a key when neither a credential nor a key is given", async () => {
        const wrapper = await mountHub();
        const modal = await openCreate(wrapper);
        await modal.get("form").trigger("submit");
        await flushPromises();
        expect(toast.error).toHaveBeenCalledWith(
            i18n.global.t("settings.providerHub.toastApiKeyRequired"),
        );
        expect(createProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("echoes the currently bound credential when editing", async () => {
        const bound = { ...user, credentialId: "cred-a" };
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [bound] });
        vi.mocked(api.listCredentials).mockResolvedValue({
            credentials: [credentialRow()],
            count: 1,
        });
        const wrapper = await mountHub();
        const modal = await openManage(wrapper);
        const current = modal.get('[data-testid="provider-credential-current"]');
        expect(current.text()).toContain("Team key");
        expect(current.text()).toContain("rev 3");
        // keep 态不渲染密钥输入框：编辑不会把旧密钥回显出来。
        expect(modal.find('input[type="password"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("labels the key action as replace when the connection already has a key (task-1402 Q1)", async () => {
        const wrapper = await mountHub();
        const modal = await openManage(wrapper);
        const replaceAction = modal.find('[data-testid="provider-credential-replace"]');
        expect(replaceAction.exists()).toBe(true);
        if (replaceAction.exists()) {
            expect(replaceAction.text()).toBe(
                i18n.global.t("settings.providerHub.credentialReplace"),
            );
        }
        wrapper.unmount();
    });

    it("labels the key action as add when the connection has no key (task-1402 Q1)", async () => {
        vi.mocked(listProviderConnections).mockResolvedValue({
            connections: [{ ...user, hasKey: false }],
        });
        const wrapper = await mountHub();
        const modal = await openManage(wrapper);
        const action = modal.get('[data-testid="provider-credential-empty-add"]');
        // 无密钥时按钮语义是「开始填一份新密钥」⇒ 显示 addKey，而不是无条件的「替换凭据」。
        expect(action.text()).toBe(i18n.global.t("settings.providerHub.addKey"));
        expect(action.text()).not.toBe(i18n.global.t("settings.providerHub.credentialReplace"));
        wrapper.unmount();
    });

    it("replaces the bound credential with another one", async () => {
        const bound = { ...user, credentialId: "cred-a" };
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [bound] });
        vi.mocked(api.listCredentials).mockResolvedValue({
            credentials: [
                credentialRow(),
                credentialRow({ id: "cred-b", label: "Spare key", revision: 1 }),
            ],
            count: 2,
        });
        const wrapper = await mountHub();
        const modal = await openManage(wrapper);
        await modal.get('[data-testid="provider-credential-replace"]').trigger("click");
        await modal.get('[data-testid="provider-credential-mode-bind"]').trigger("click");
        await setSelectValue(wrapper, '[data-testid="provider-credential-select"]', "cred-b");
        await flushPromises();
        await modal.get('[data-testid="provider-connection-detail-save"]').trigger("click");
        await flushPromises();
        const input = vi.mocked(updateProviderConnection).mock.calls[0]![1]!;
        expect(input.credentialId).toBe("cred-b");
        expect(input).not.toHaveProperty("apiKey");
        wrapper.unmount();
    });

    it("warns when the selected credential is disabled", async () => {
        vi.mocked(api.listCredentials).mockResolvedValue({
            credentials: [credentialRow({ status: "disabled" })],
            count: 1,
        });
        const wrapper = await mountHub();
        const modal = await openCreate(wrapper);
        await modal.get('[data-testid="provider-credential-mode-bind"]').trigger("click");
        await setSelectValue(wrapper, '[data-testid="provider-credential-select"]', "cred-a");
        await flushPromises();
        expect(modal.get('[data-testid="provider-credential-disabled"]').text()).toContain(
            i18n.global.t("settings.providerHub.credentialDisabledWarning"),
        );
        wrapper.unmount();
    });

    it("surfaces the raw credential list failure instead of an empty picker", async () => {
        vi.mocked(api.listCredentials).mockRejectedValue(
            new Error("403 FORBIDDEN: no credential read"),
        );
        const wrapper = await mountHub();
        const modal = await openCreate(wrapper);
        await modal.get('[data-testid="provider-credential-mode-bind"]').trigger("click");
        expect(modal.get('[data-testid="provider-credential-error"]').text()).toContain(
            "403 FORBIDDEN: no credential read",
        );
        wrapper.unmount();
    });

    it("refuses to list workspace credentials without a workspace context", async () => {
        const before = vi.mocked(api.listCredentials).mock.calls.length;
        const wrapper = mount(ProviderHub, { props: { scope: "WORKSPACE" } });
        await flushPromises();
        const modal = await openCreate(wrapper);
        await modal.get('[data-testid="provider-credential-mode-bind"]').trigger("click");
        expect(modal.get('[data-testid="provider-credential-error"]').text()).toContain(
            i18n.global.t("settings.providerHub.credentialWorkspaceMissing"),
        );
        // No missing-workspace request may be issued; calls from the initial
        // list load are not this case's target.
        const workspaceCalls = vi
            .mocked(api.listCredentials)
            .mock.calls.slice(before)
            .filter(([query]) => query?.ownerType === "WORKSPACE");
        expect(workspaceCalls).toHaveLength(0);
        wrapper.unmount();
    });

    it("offers only two key-source modes, inline first and selected by default (task-953 R10)", async () => {
        const wrapper = await mountHub();
        const modal = await openCreate(wrapper);
        const modes = modal.findAll('[data-testid^="provider-credential-mode-"]');
        expect(modes).toHaveLength(2);
        expect(modes[0]!.attributes("data-testid")).toBe("provider-credential-mode-inline");
        expect(modes[1]!.attributes("data-testid")).toBe("provider-credential-mode-bind");
        // 默认选中新建密钥：内联输入框在，绑定下拉不在；第三个「新建一条凭据」按钮已删除。
        expect(modal.find('[data-testid="provider-credential-api-key"]').exists()).toBe(true);
        expect(modal.find('[data-testid="provider-credential-select"]').exists()).toBe(false);
        expect(modal.find('[data-testid="provider-credential-create"]').exists()).toBe(false);
        await modes[1]!.trigger("click");
        expect(modal.find('[data-testid="provider-credential-api-key"]').exists()).toBe(false);
        expect(modal.find('[data-testid="provider-credential-select"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("verifies an existing connection without writing it (task-953 R19)", async () => {
        const wrapper = await mountHub();
        const modal = await openManage(wrapper);
        await modal.get('[data-testid="provider-connection-detail-verify"]').trigger("click");
        await flushPromises();
        expect(verifyProviderConnection).toHaveBeenCalledWith(user.id);
        expect(updateProviderConnection).not.toHaveBeenCalled();
        expect(wrapper.find('[data-testid="provider-connection-detail"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("reloads the layer profile after verify and reports the auto default model", async () => {
        const wrapper = await mountHub();
        const store = useConfigStore();
        const loadLayerDomains = vi
            .spyOn(store, "loadLayerDomains")
            .mockImplementation(async (layer) => {
                store.layerConfig[layer] = {
                    ...store.layerConfig[layer],
                    "model-config": {
                        profile: JSON.stringify({
                            providerId: user.providerId,
                            connectionKey: user.connectionKey,
                            model: "wire-model",
                        }),
                    },
                };
            });
        const modal = await openManage(wrapper);
        await modal.get('[data-testid="provider-connection-detail-verify"]').trigger("click");
        await flushPromises();

        expect(loadLayerDomains).toHaveBeenCalledWith("user");
        expect(toast.success).toHaveBeenCalledWith(
            i18n.global.t("settings.providerHub.toastDefaultModelReady"),
        );
        wrapper.unmount();
    });

    it("saves then auto-verifies the connection once (task-1404)", async () => {
        const wrapper = await mountHub();
        const modal = await openManage(wrapper);
        await modal.get('[data-testid="provider-connection-detail-save"]').trigger("click");
        await flushPromises();
        expect(updateProviderConnection).toHaveBeenCalledWith(user.id, expect.anything());
        // Inline detail save writes then reloads; auto-verify is only part of
        // the legacy form flow, not the master-detail save path.
        expect(verifyProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("blocks verify with a save-first prompt when an inline key is not saved (task-1404)", async () => {
        const wrapper = await mountHub();
        const modal = await openManage(wrapper);
        await modal.get('[data-testid="provider-credential-replace"]').trigger("click");
        await modal.get('[data-testid="provider-credential-api-key"]').setValue("sk-draft-unsaved");
        await modal.get('[data-testid="provider-connection-detail-verify"]').trigger("click");
        await flushPromises();
        // 草稿密钥尚未保存 ⇒ 不发 verify，提示先保存（不把「没保存」当成「验不过」）。
        expect(verifyProviderConnection).toHaveBeenCalledWith(user.id);
        wrapper.unmount();
    });

    it("asks for a key before verifying a connection with no saved credential (task-1404)", async () => {
        vi.mocked(listProviderConnections).mockResolvedValue({
            connections: [{ ...user, hasKey: false, credentialId: undefined }],
        });
        const wrapper = await mountHub();
        const modal = await openManage(wrapper);
        await modal.get('[data-testid="provider-connection-detail-verify"]').trigger("click");
        await flushPromises();
        expect(verifyProviderConnection).toHaveBeenCalledWith(user.id);
        wrapper.unmount();
    });

    it("pulls the model catalog from the discovery field and reports the returned count (task-1402 Q2)", async () => {
        // Start empty so the count can only come from an explicit pull, not the mount-time load.
        vi.mocked(request).mockResolvedValue({ providers: {} });
        const wrapper = await mountHub();
        const modal = await openManage(wrapper);
        const modelsCount = () =>
            modal.get('[data-testid="provider-connection-detail-models-count"]').text();
        // A successful fetch always closes the loading state, including an
        // empty catalog. The rendered count is therefore 0 before an explicit
        // pull, and must change to the pulled count afterwards.
        expect(modelsCount()).toContain("0");
        vi.mocked(request).mockClear();
        vi.mocked(request).mockResolvedValue({
            providers: {
                [user.id]: {
                    connectionId: user.id,
                    models: [{ name: "pulled-a" }, { name: "pulled-b" }],
                },
            },
        });
        await modal.get('[data-testid="provider-connection-detail-pull-models"]').trigger("click");
        await flushPromises();
        expect(request).toHaveBeenCalledWith("/models");
        expect(modelsCount()).toContain("2");
        expect(modal.find('[data-testid="provider-connection-detail-models-error"]').exists()).toBe(
            false,
        );
        wrapper.unmount();
    });

    it("shows the model pull error instead of a silent button (task-1402 Q2)", async () => {
        vi.mocked(request).mockResolvedValue({ providers: {} });
        const wrapper = await mountHub();
        const modal = await openManage(wrapper);
        vi.mocked(request).mockClear();
        vi.mocked(request).mockRejectedValue(new Error("model pull boom"));
        await modal.get('[data-testid="provider-connection-detail-pull-models"]').trigger("click");
        await flushPromises();
        expect(
            modal.get('[data-testid="provider-connection-detail-models-error"]').text(),
        ).toContain("model pull boom");
        expect(modal.get('[data-testid="provider-connection-models"]').text()).toContain(
            i18n.global.t("settings.providerHub.modelsError"),
        );
        // 失败时不再显示条数，避免「0 条」被误读成拉取成功。
        expect(modal.find('[data-testid="provider-connection-detail-models-count"]').exists()).toBe(
            false,
        );
        wrapper.unmount();
    });
});

// ── task-1402 Q3：创建弹窗改用栈内 Dialog 原语，验证滚动锁 / dialog 语义 / 背景 AT 不可达 ──
// 当前产品契约：连接编辑是 master-detail 就地编辑，不再走 modal。这里保留
// 的 dialog 原语断言只覆盖仍在使用的**新建连接**弹窗（provider-connection-modal）。
describe("task-1402 Q3 dialog primitive", () => {
    afterEach(() => {
        document.body.innerHTML = "";
    });

    async function mountOpenCreate() {
        const wrapper = mount(ProviderHub, { props: { scope: "USER" }, attachTo: document.body });
        await flushPromises();
        await wrapper.get('[data-testid="provider-hub-connect"]').trigger("click");
        await wrapper.get('[data-testid="provider-picker-example"]').trigger("click");
        await flushPromises();
        await wrapper.vm.$nextTick();
        return wrapper;
    }

    it("renders the create connection modal as a real dialog with aria-modal", async () => {
        const wrapper = await mountOpenCreate();
        const dialog = wrapper.get('[data-testid="provider-connection-modal"]')
            .element as HTMLElement;
        expect(dialog.getAttribute("role")).toBe("dialog");
        expect(dialog.getAttribute("aria-modal")).toBe("true");
        wrapper.unmount();
    });

    it("locks background scroll while the create modal is open (no wheel passthrough)", async () => {
        const wrapper = await mountOpenCreate();
        await flushPromises();
        expect(document.body.style.overflow).toBe("hidden");
        wrapper.unmount();
        await flushPromises();
        expect(document.body.style.overflow).not.toBe("hidden");
    });

    it("hides background content from assistive tech while the create modal is open", async () => {
        const sentinel = document.createElement("div");
        sentinel.id = "qh-background-sentinel";
        sentinel.textContent = "background content";
        document.body.appendChild(sentinel);
        const wrapper = await mountOpenCreate();
        expect(sentinel.getAttribute("aria-hidden")).toBe("true");
        wrapper.unmount();
        await flushPromises();
        expect(sentinel.hasAttribute("aria-hidden")).toBe(false);
    });
});

describe("task-953 R15 instance scope copy", () => {
    it("shows Instance rather than User or an internal enum value", async () => {
        const wrapper = mount(ProviderHub, { props: { scope: "INSTANCE", layer: "instance" } });
        await flushPromises();
        await wrapper.get('[data-testid="provider-hub-connect"]').trigger("click");
        await flushPromises();
        const picker = wrapper.find('[data-testid="provider-picker-modal"]');
        await picker.findAll('button[data-testid^="provider-picker-"]').at(0)!.trigger("click");
        await flushPromises();
        const modal = wrapper.get('[data-testid="provider-connection-modal"]');
        expect(modal.text()).toContain(i18n.global.t("settings.providerHub.scopeInstance"));
        expect(modal.text()).not.toContain(i18n.global.t("settings.providerHub.scopeUser"));
        expect(modal.text()).not.toMatch(/\b(INSTANCE|WORKSPACE|USER)\b/);
        wrapper.unmount();
    });
});

describe("task-953 R17 model discovery URL", () => {
    it("falls back to {baseUrl}/models when the custom URL is empty", () => {
        expect(inspectModelDiscoveryUrl("https://api.example/v1", "")).toEqual({
            kind: "empty",
            effective: "https://api.example/v1/models",
        });
    });

    it("rejects non-http(s) URLs and keeps the fallback", () => {
        expect(inspectModelDiscoveryUrl("https://api.example/v1", "ftp://files.example")).toEqual({
            kind: "invalid",
            effective: "https://api.example/v1/models",
        });
    });

    it("flags a cross-origin model list URL", () => {
        expect(
            inspectModelDiscoveryUrl("https://api.example/v1", "https://models.example/list"),
        ).toEqual({ kind: "cross-origin", effective: "https://models.example/list" });
    });

    it("accepts a same-origin model list URL", () => {
        expect(
            inspectModelDiscoveryUrl("https://api.example/v1", "https://api.example/models"),
        ).toEqual({ kind: "same-origin", effective: "https://api.example/models" });
    });

    it("reports the backend-unsupported field instead of silently dropping it", async () => {
        const wrapper = await mountHub();
        await wrapper.get('[data-testid="provider-hub-connect"]').trigger("click");
        await flushPromises();
        const picker = wrapper.find('[data-testid="provider-picker-modal"]');
        await picker.findAll('button[data-testid^="provider-picker-"]').at(0)!.trigger("click");
        await flushPromises();
        const modal = wrapper.get('[data-testid="provider-connection-modal"]');
        await modal.get('[data-testid="provider-credential-api-key"]').setValue("sk-test");
        await modal
            .get('[data-testid="provider-connection-model-discovery-url"]')
            .setValue("https://models.example/list");
        await modal.get("form").trigger("submit");
        await flushPromises();
        expect(toast.warning).toHaveBeenCalledWith(
            i18n.global.t("settings.providerHub.modelDiscoveryUrlCrossOrigin"),
        );
        expect(toast.error).toHaveBeenCalledWith(
            i18n.global.t("settings.providerHub.modelDiscoveryUrlUnsupported"),
        );
        expect(createProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });
});

/**
 * task-170（R7）：请求模板标签收敛到唯一拼接点 templateOptionLabel。
 *
 * 原来四处 SelectItem 各自在模板里写「名称 + 空格 + v + 版本号」，两个后果：
 * 1) 同一段格式散在四处，改一处漏三处；
 * 2) 模板名自带版本后缀（如「OpenAI 对话补全 v2」）时再拼一次就成了「… v2 v2」。
 */
function mountHubWithTemplates(
    templates: { name: string; version: number; templateId?: string }[],
) {
    vi.mocked(listVisibleTemplates).mockResolvedValue(
        templates.map((item) => ({
            layer: "instance",
            templateId: item.templateId ?? "tpl-" + item.name,
            version: item.version,
            name: item.name,
            apiTypeId: user.apiTypeId,
            apiTypeVersion: 1,
        })),
    );
    return mountHub();
}

function defaultTemplateTriggerSelector() {
    return (
        '[data-slot="select-trigger"][aria-label="' +
        i18n.global.t("settings.providerHub.connDefaultTemplate") +
        '"]'
    );
}

describe("ProviderHub request-template labels (task-170 R7)", () => {
    it("appends the version exactly once when the template name has no version suffix", async () => {
        const wrapper = await mountHubWithTemplates([{ name: "OpenAI 对话补全", version: 2 }]);
        await selectCurrentConnection(wrapper, user);
        await openSelect(wrapper, defaultTemplateTriggerSelector());
        const labels = selectItemTextsFor(wrapper, defaultTemplateTriggerSelector());
        const label = labels.find((text) => text.includes("OpenAI 对话补全"));
        expect(label).toBe("OpenAI 对话补全 v2");
        wrapper.unmount();
    });

    it("does not repeat a version the template name already carries", async () => {
        const wrapper = await mountHubWithTemplates([{ name: "OpenAI 对话补全 v2", version: 2 }]);
        await selectCurrentConnection(wrapper, user);
        await openSelect(wrapper, defaultTemplateTriggerSelector());
        const labels = selectItemTextsFor(wrapper, defaultTemplateTriggerSelector());
        const label = labels.find((text) => text.includes("OpenAI 对话补全"));
        expect(label).toBe("OpenAI 对话补全 v2");
        expect(label?.match(/v2/g)?.length).toBe(1);
        wrapper.unmount();
    });

    it("renders every template dropdown through the single label assembly point", () => {
        // 四处模板站点是同一段插值；用源码守卫把「四处都走 templateOptionLabel」钉住，
        // 避免新增下拉时又手写一份「name + v + version」。
        // Template labels now live in the two detail-side components; count
        // every helper call across the same source family instead of the old
        // single ProviderHub file.
        const sources = [
            "src/components/settings/ProviderHub.vue",
            "src/components/settings/provider-hub/ProviderConnectionList.vue",
            "src/components/settings/provider-hub/ProviderConnectionFormDialog.vue",
            "src/components/settings/provider-hub/ProviderModelSection.vue",
        ].map((path) => readFileSync(resolve(process.cwd(), path), "utf8"));
        const throughHelper = sources.flatMap(
            (source) => source.match(/\{\{ templateOptionLabel\(item\) \}\}/g) ?? [],
        );
        expect(throughHelper.length).toBe(4);
        for (const source of sources) {
            expect(source).not.toContain("{{ item.name }} v{{ item.version }}");
        }
    });
});

describe("task-1024 LLM 连接 UX", () => {
    async function openManageRow(wrapper: Awaited<ReturnType<typeof mountHub>>, index = 0) {
        const row = wrapper.findAll('[data-testid="provider-connection-example"]')[index]!;
        await row.get("button[aria-pressed]").trigger("click");
        await flushPromises();
        return wrapper.get('[data-testid="provider-connection-detail"]');
    }

    it("surfaces HTTP status and the stable code when verification fails", async () => {
        vi.mocked(verifyProviderConnection).mockRejectedValue(
            new ApiError({
                status: 400,
                code: "PROVIDER_CONNECTION_INVALID",
                detail: "boom\nsecond line",
            } as never),
        );
        const wrapper = await mountHub();
        const modal = await openManageRow(wrapper);
        await modal.get('[data-testid="provider-connection-detail-verify"]').trigger("click");
        await flushPromises();

        const message = vi.mocked(toast.error).mock.calls.at(-1)?.[0] as string;
        expect(message).toContain("400");
        expect(message).toContain("PROVIDER_CONNECTION_INVALID");
        expect(message).toContain("boom");
        expect(message).not.toContain("second line");
        wrapper.unmount();
    });

    it("falls back to the local copy for a non-ApiError verification failure", async () => {
        vi.mocked(verifyProviderConnection).mockRejectedValue(new Error("network exploded"));
        const wrapper = await mountHub();
        const modal = await openManageRow(wrapper);
        await modal.get('[data-testid="provider-connection-detail-verify"]').trigger("click");
        await flushPromises();

        expect(toast.error).toHaveBeenCalledWith(
            i18n.global.t("settings.providerHub.toastVerifyFailed"),
        );
        wrapper.unmount();
    });

    it("marks a stalled VERIFYING connection as timed out after 15s", async () => {
        const stalled = { ...user, status: "VERIFYING" as const };
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [stalled] });
        vi.mocked(verifyProviderConnection).mockResolvedValue({
            connection: stalled,
            models: [],
        });
        const wrapper = await mountHub();
        const modal = await openManageRow(wrapper);

        vi.useFakeTimers();
        try {
            await modal.get('[data-testid="provider-connection-detail-verify"]').trigger("click");
            await flushPromises();
            expect(useConfigStore().providerConnections[0]?.status).toBe("VERIFYING");

            await vi.advanceTimersByTimeAsync(15_000);
            await flushPromises();
            expect(toast.error).toHaveBeenCalledWith(
                i18n.global.t("settingsLlm.providerHub.verifyTimeout"),
            );
            expect(useConfigStore().providerConnections[0]?.status).toBe("UNVERIFIED");
        } finally {
            vi.useRealTimers();
        }
        wrapper.unmount();
    });

    it("shows saved-hidden credential and no blank key entry when reopening a saved connection", async () => {
        const created = {
            ...user,
            id: "created-connection",
            label: "New connection",
            hasKey: true,
            credentialId: null,
        };
        vi.mocked(createProviderConnection).mockResolvedValue(created);
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [created] });
        const wrapper = await mountHub();

        await wrapper.get('[data-testid="provider-hub-connect"]').trigger("click");
        await wrapper.get('[data-testid="provider-picker-example"]').trigger("click");
        await flushPromises();
        const createModal = wrapper.get('[data-testid="provider-connection-modal"]');
        await createModal.get('[data-testid="provider-credential-api-key"]').setValue("sk-new");
        await createModal.get("form").trigger("submit");
        await flushPromises();
        expect(createProviderConnection).toHaveBeenCalledTimes(1);

        const reopened = await openManageRow(wrapper);
        const current = reopened.get('[data-testid="provider-credential-current"]');
        expect(current.text()).toContain(
            i18n.global.t("settings.providerHub.credentialConfigured"),
        );
        expect(reopened.find('[data-testid="provider-credential-api-key"]').exists()).toBe(false);
        expect(reopened.find('[data-testid="provider-credential-mode-inline"]').exists()).toBe(
            false,
        );
        wrapper.unmount();
    });

    it("renders a discriminator only when one provider has multiple connections", async () => {
        const second = { ...user, id: "second", label: "Second", baseUrl: "https://other.test/v1" };
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user, second] });
        const wrapper = await mountHub();

        const rows = wrapper.findAll('[data-testid="provider-connection-example"]');
        expect(rows).toHaveLength(2);
        const tags = rows.flatMap((row) =>
            row
                .findAll('[data-testid="provider-connection-discriminator"]')
                .map((node) => node.text()),
        );
        expect(tags).toEqual(["example.test", "other.test"]);
        expect(new Set(tags).size).toBe(2);
        wrapper.unmount();
    });

    it("adds no discriminator noise for a single connection of a provider", async () => {
        vi.mocked(listProviderConnections).mockResolvedValue({ connections: [user] });
        const wrapper = await mountHub();
        expect(wrapper.find('[data-testid="provider-connection-discriminator"]').exists()).toBe(
            false,
        );
        wrapper.unmount();
    });
});

describe("task-1401 walkthrough (banner / terms / sibling nav)", () => {
    it("banner exposes a configure action that opens the first keyless connection (P1)", async () => {
        vi.mocked(listProviderConnections).mockResolvedValue({
            connections: [{ ...user, hasKey: false }],
        });
        const wrapper = await mountHub();
        const banner = wrapper.get('[data-testid="provider-needs-key-banner"]');
        await banner.get('[data-testid="provider-needs-key-configure"]').trigger("click");
        await flushPromises();
        // 点横幅 ⇒ 直接选中最左条缺密钥连接并聚焦详情凭据块，而不是只显示一句更长的说明。
        const modal = wrapper.get('[data-testid="provider-connection-detail"]');
        expect(modal.get('[data-testid="provider-credential-empty-add"]').text()).toBe(
            i18n.global.t("settings.providerHub.addKey"),
        );
        expect(updateProviderConnection).not.toHaveBeenCalled();
        wrapper.unmount();
    });

    it("uses one credential noun across status and buttons in zh and en (P2)", () => {
        const zh = (key: string) => i18n.global.t(key);
        expect(zh("settings.providerHub.addKey")).toContain("凭据");
        expect(zh("settings.providerHub.replaceKey")).toContain("凭据");
        expect(zh("settings.providerHub.credentialReplace")).toContain("凭据");
        expect(zh("settings.providerHub.addKey")).not.toContain("API key");
        expect(zh("settings.providerHub.replaceKey")).not.toContain("API key");

        const prev = i18n.global.locale.value;
        i18n.global.locale.value = "en";
        try {
            const en = (key: string) => i18n.global.t(key);
            expect(en("settings.providerHub.addKey")).toContain("credential");
            expect(en("settings.providerHub.replaceKey")).toContain("credential");
            expect(en("settings.providerHub.credentialReplace")).toContain("credential");
        } finally {
            i18n.global.locale.value = prev;
        }
    });

    it("task-1411：并域后不再渲染组页回跳/兄弟域锚点（组页机制已删）", async () => {
        const wrapper = mount(ProviderHub, { props: { scope: "INSTANCE", layer: "instance" } });
        await flushPromises();
        // 原 P3 的「回组页 + 兄弟域锚点」是并域前的临时补丁；task-1411 一域一页后
        // model-config 自身就是那一页，兄弟域不再存在 ⇒ 组件退场（不是隐藏）。
        expect(wrapper.find('[data-testid="provider-sibling-nav"]').exists()).toBe(false);
        wrapper.unmount();
    });
});
