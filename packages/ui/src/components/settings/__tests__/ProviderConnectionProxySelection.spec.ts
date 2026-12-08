import { mount } from "@vue/test-utils";
import { describe, expect, it } from "vitest";

import { i18n } from "../../../i18n";
import type { ProviderConnection, ProviderDefinition } from "../../../types/providerConnection";
import ProviderConnectionFormDialog from "../provider-hub/ProviderConnectionFormDialog.vue";
import {
    normalizeProviderProxySelection,
    providerProxyOptions,
} from "../provider-hub/providerHubDisplay";

const provider: ProviderDefinition = {
    id: "openai",
    displayName: "OpenAI",
    adapter: "openai-compatible",
    modelDiscovery: "manual",
    credential: { type: "api-key", required: true },
    supports: { customBaseUrl: true, streaming: true },
    supportedApiTypes: [{ apiTypeId: "openai-chat", version: 1 }],
    defaultApiType: { apiTypeId: "openai-chat", version: 1 },
};

function form(proxySelection: "system" | "direct" = "system") {
    return {
        label: "Team OpenAI",
        apiKey: "",
        credentialId: "",
        baseUrl: "https://api.openai.com/v1",
        connectionKey: "default",
        modelDiscovery: "manual" as const,
        modelDiscoveryUrl: "",
        manualModels: "gpt-5",
        apiType: "openai-chat@1",
        proxySelection,
    };
}

function mountDialog(options: { proxySelection?: "system" | "direct"; readonly?: boolean } = {}) {
    const editingConnection = {
        id: "connection-1",
        providerId: "openai",
        connectionKey: "default",
        apiTypeId: "openai-chat",
        apiTypeVersion: 1,
        operation: "chat",
        label: "Team OpenAI",
        scope: "USER",
        modelDiscovery: "manual",
        manualModels: ["gpt-5"],
        hasKey: true,
        enabled: true,
        status: "READY",
        revision: 1,
        proxySelection: options.proxySelection ?? "system",
    } as ProviderConnection;
    return mount(ProviderConnectionFormDialog, {
        props: {
            open: true,
            selectedProvider: provider,
            editingConnection,
            readonly: options.readonly ?? false,
            form: form(options.proxySelection),
            formScopeLabel: "User",
            formTemplates: [],
            discoveryOptions: [],
            discoveryLabel: "Manual",
            credentialChoice: "keep",
            credentialOptions: [],
            credentialsLoading: false,
            credentialsError: "",
            typeImpact: null,
            confirmedTypeChange: false,
            targetDefaultKey: "",
            saving: false,
            verifyingForm: false,
            pullingModels: false,
            pulledModelCount: 0,
            modelsError: false,
            modelDiscoveryFallbackUrl: "",
            modelDiscoveryUrlState: { kind: "empty", effective: "" },
        },
        global: {
            plugins: [i18n],
            stubs: { teleport: true },
        },
    });
}

describe("provider proxy selection (D-2034)", () => {
    it("normalizes missing or legacy values to system and keeps direct", () => {
        expect(normalizeProviderProxySelection(undefined)).toBe("system");
        expect(normalizeProviderProxySelection(null)).toBe("system");
        expect(normalizeProviderProxySelection("system")).toBe("system");
        expect(normalizeProviderProxySelection("direct")).toBe("direct");
        expect(normalizeProviderProxySelection("proxy:legacy")).toBe("system");
    });

    it("offers exactly the system and direct options", () => {
        const t = i18n.global.t as (key: string) => string;
        expect(providerProxyOptions(t).map((option) => option.value)).toEqual(["system", "direct"]);
    });

    it("defaults to system, explains the equivalence, and exposes no PAC/custom key", () => {
        const wrapper = mountDialog();
        const system = wrapper.get('[data-testid="provider-proxy-system"]');
        expect((system.element as HTMLInputElement).checked).toBe(true);
        expect(
            (wrapper.get('[data-testid="provider-proxy-direct"]').element as HTMLInputElement)
                .checked,
        ).toBe(false);
        expect(wrapper.text()).toContain("系统未配置代理时等同直连");
        expect(wrapper.text()).not.toContain("PAC");
        expect(wrapper.text()).not.toMatch(/自动发现|自定义代理/);
        expect(wrapper.findAll('input[name="provider-proxy-selection"]')).toHaveLength(2);
        wrapper.unmount();
    });

    it("shows direct when the connection stores direct", () => {
        const wrapper = mountDialog({ proxySelection: "direct" });
        expect(
            (wrapper.get('[data-testid="provider-proxy-direct"]').element as HTMLInputElement)
                .checked,
        ).toBe(true);
        wrapper.unmount();
    });

    it("emits the chosen proxy selection", async () => {
        const wrapper = mountDialog();
        await wrapper.get('[data-testid="provider-proxy-direct"]').setValue();
        expect(wrapper.emitted("update:form")?.at(-1)).toEqual(["proxySelection", "direct"]);
        wrapper.unmount();
    });
});
