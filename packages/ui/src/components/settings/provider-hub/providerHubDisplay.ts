import type { ModelPricing } from "../../../types/provider";
import type { ProviderDefinition, ProviderProxySelection } from "../../../types/providerConnection";
import type { TemplateOption } from "../../../services/apiRequestTemplates";
import type { TypedTranslate } from "../../../i18n/useT";

export interface ProviderHubDiscoveryOption {
    value: ProviderDefinition["modelDiscovery"];
    label: string;
}

export function providerHubDiscoveryOptions(t: TypedTranslate): ProviderHubDiscoveryOption[] {
    return [
        { value: "auto", label: t("settings.providerHub.discoveryAuto") },
        { value: "remote-models", label: t("settings.providerHub.discoveryRemote") },
        { value: "curated", label: t("settings.providerHub.discoveryCurated") },
        { value: "manual", label: t("settings.providerHub.discoveryManual") },
    ];
}

export function discoveryLabelOf(
    options: readonly ProviderHubDiscoveryOption[],
    mode: ProviderDefinition["modelDiscovery"],
): string {
    return options.find((option) => option.value === mode)?.label ?? mode;
}

export function formatModalities(t: TypedTranslate, modalities?: string[]): string {
    return modalities?.length ? modalities.join(" / ") : t("settings.providerHub.unknown");
}

export function formatTokenCount(t: TypedTranslate, value?: number): string {
    return value === undefined ? t("settings.providerHub.unknown") : value.toLocaleString();
}

export function formatPricing(t: TypedTranslate, pricing?: ModelPricing): string {
    if (!pricing) return t("settings.providerHub.unknown");
    return t("settings.providerHub.pricingFormat", {
        currency: pricing.currency,
        input: pricing.input,
        unit: pricing.unit,
        output: pricing.output,
    });
}

export function adapterLabel(t: TypedTranslate, provider: ProviderDefinition): string {
    return {
        "native-litellm": t("settings.providerHub.adapterNative"),
        "openai-compatible": t("settings.providerHub.adapterOpenAi"),
        "manual-model": t("settings.providerHub.adapterManual"),
    }[provider.adapter];
}

export function pickerGroupLabel(t: TypedTranslate, provider: ProviderDefinition): string {
    // 按协议族（catalog adapter）一级分组，未来可加组（如 Anthropic）。
    if (provider.adapter === "openai-compatible") return t("settings.providerHub.groupOpenAi");
    if (provider.adapter === "native-litellm") return t("settings.providerHub.groupNative");
    return t("settings.providerHub.groupLocal");
}

export function templateOptionLabel(item: TemplateOption): string {
    const name = item.name.trim();
    const version = String(item.version);
    const existing = /(?:^|[\s·])v([\w.]+)$/.exec(name);
    if (existing && existing[1] === version) return name;
    return name + " v" + version;
}

/**
 * MVP 只暴露 `system` / `direct` 两档，缺省（null）按 `system` 解析。
 *
 * <p>`proxy:<key>` 注册表值只在后 MVP 出现；MVP 表单没有对应入口，因此这里收敛到
 * `system` 展示，保存行为仍由 CP 的 `validateProviderConnectionSelection` 复核。</p>
 */
export function normalizeProviderProxySelection(
    value: string | null | undefined,
): ProviderProxySelection {
    return value === "direct" ? "direct" : "system";
}

export interface ProviderProxyOption {
    value: ProviderProxySelection;
    label: string;
}

export function providerProxyOptions(t: TypedTranslate): ProviderProxyOption[] {
    return [
        { value: "system", label: t("settings.providerHub.proxySystem") },
        { value: "direct", label: t("settings.providerHub.proxyDirect") },
    ];
}
