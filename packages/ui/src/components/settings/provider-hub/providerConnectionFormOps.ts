/**
 * Provider Hub 连接表单动作：打开/关闭抽屉、重置表单、类型切换预览、表单校验。
 *
 * <p>从 `useProviderConnections` 整段外移：状态仍由 `UseProviderConnectionsInput` 持有，
 * 这里只做「读 input + 写表单」的动作，判据与顺序原样搬家。</p>
 */
import { nextTick } from "vue";
import { toast } from "vue-sonner";
import type { RuntimeTranslate } from "../../../i18n/useT";
import { logger } from "../../../lib/logger";
import { validateField } from "../../../lib/formValidation";
import { getConnectionTypeImpact } from "../../../services/providerConnectionService";
import { listVisibleTemplates, templateKey } from "../../../services/apiRequestTemplates";
import type { ProviderConnection, ProviderDefinition } from "../../../types/providerConnection";
import { normalizeProviderProxySelection } from "./providerHubDisplay";
import type { UseProviderConnectionsInput } from "./useProviderConnections";

interface FormOpsContext {
    input: UseProviderConnectionsInput;
    t: RuntimeTranslate;
    loadCredentialOptions: () => Promise<void>;
}
export function createProviderConnectionFormOps(ctx: FormOpsContext) {
    const input = ctx.input;
    const t = ctx.t;
    const { loadCredentialOptions } = ctx;

    function resetForm(provider: ProviderDefinition, connection?: ProviderConnection) {
        input.selectedProvider.value = provider;
        input.editingConnection.value = connection ?? null;
        input.resourceLimits.value = null;
        input.formScope.value = connection?.scope ?? input.propsScope;
        input.form.label =
            connection?.label ??
            t("settings.providerHub.connectionNameFallback", {
                name: provider.displayName,
            });
        input.form.apiKey = "";
        input.form.credentialId = "";
        input.credentialChoice.value = connection ? "keep" : "inline";
        input.credentialsError.value = "";
        void loadCredentialOptions();
        input.form.apiType =
            (connection?.apiTypeId ?? provider.defaultApiType.apiTypeId) +
            "@" +
            (connection?.apiTypeVersion ?? provider.defaultApiType.version);
        input.typeImpact.value = null;
        input.confirmedTypeChange.value = false;
        input.targetDefaultKey.value = "";
        const pair = provider.supportedApiTypes.find(
            (item) =>
                item.apiTypeId === (connection?.apiTypeId ?? provider.defaultApiType.apiTypeId) &&
                item.version === (connection?.apiTypeVersion ?? provider.defaultApiType.version),
        );
        input.form.baseUrl =
            connection?.baseUrl ??
            (pair?.defaultBaseUrl !== undefined ? pair.defaultBaseUrl : provider.defaultBaseUrl) ??
            "";
        input.form.connectionKey = connection?.connectionKey ?? "default";
        input.form.modelDiscovery =
            connection?.modelDiscovery ?? pair?.modelDiscovery ?? provider.modelDiscovery;
        input.form.modelDiscoveryUrl = connection?.modelDiscoveryUrl ?? "";
        input.form.manualModels = connection?.manualModels.join("\n") ?? "";
        input.form.proxySelection = normalizeProviderProxySelection(connection?.proxySelection);
    }

    async function previewTypeChange() {
        const connection = input.editingConnection.value;
        const pair = input.formType.value;
        input.typeImpact.value = null;
        input.confirmedTypeChange.value = false;
        input.targetDefaultKey.value = "";
        if (!pair) return;
        input.form.baseUrl =
            pair.defaultBaseUrl ?? input.selectedProvider.value?.defaultBaseUrl ?? "";
        input.form.modelDiscovery =
            pair.modelDiscovery ?? input.selectedProvider.value?.modelDiscovery ?? "manual";
        input.form.modelDiscoveryUrl = "";
        try {
            if (connection) {
                const impact = await getConnectionTypeImpact(
                    connection.id,
                    pair.apiTypeId,
                    pair.version,
                );
                if (
                    input.editingConnection.value?.id !== connection.id ||
                    input.formType.value !== pair
                )
                    return;
                input.typeImpact.value = impact;
            }
            const options = await listVisibleTemplates();
            if (input.formType.value !== pair) return;
            input.templateOptions.value = options;
        } catch (cause) {
            logger.warn("Connection Type impact failed", cause);
            toast.error(
                cause instanceof Error
                    ? cause.message
                    : t("settings.providerHub.toastImpactFailed"),
            );
        }
    }

    function openPicker() {
        if (input.propsReadonly.value) return;
        input.pickerSearch.value = "";
        input.modalOpen.value = true;
    }

    function openConnect(provider: ProviderDefinition) {
        input.modalOpen.value = false;
        resetForm(provider);
        input.formOpen.value = true;
    }

    async function configureFirstMissingKey() {
        const first = input.needsKeyConnections.value[0];
        if (!first) return;
        input.search.value = "";
        input.selectedConnectionId.value = first.id;
        await nextTick();
        input.focusDetailCredential();
    }

    function closeForm() {
        if (input.saving.value) return;
        input.formOpen.value = false;
        input.selectedProvider.value = null;
        input.editingConnection.value = null;
        input.form.apiKey = "";
    }

    function validateForm(): boolean {
        const provider = input.selectedProvider.value;
        if (!provider) return false;
        const pair = input.formType.value;
        if (!pair) return false;
        const existing = input.editingConnection.value;
        const label = input.form.label.trim();
        if (!label) {
            toast.error(t("settings.providerHub.toastLabelRequired"));
            return false;
        }
        if ([...label].length > 40) {
            toast.error(t("settings.providerHub.toastLabelTooLong"));
            return false;
        }
        // oxlint-disable-next-line no-control-regex -- 有意匹配控制字符
        if (/[\u0000-\u001f\u007f-\u009f\u2028\u2029]/.test(label)) {
            toast.error(t("settings.providerHub.toastLabelControl"));
            return false;
        }
        const duplicateLabel = input.connections.value.some(
            (item) =>
                item.id !== existing?.id &&
                item.providerId === provider.id &&
                item.scope === input.formScope.value &&
                item.label.trim().toLowerCase() === label.toLowerCase(),
        );
        const changedType =
            existing &&
            (existing.apiTypeId !== pair.apiTypeId || existing.apiTypeVersion !== pair.version);
        const defaultTemplate = input.formTemplates.value.find(
            (item) => templateKey(item) === input.targetDefaultKey.value,
        );
        if (
            changedType &&
            (!input.typeImpact.value ||
                !input.confirmedTypeChange.value ||
                (input.formOperation.value === "chat" && !defaultTemplate))
        ) {
            toast.error(t("settings.providerHub.toastTypePreviewRequired"));
            return false;
        }
        const inlineKey = input.form.apiKey.trim();
        const linkedCredentialId = input.form.credentialId.trim();
        const keepingBinding =
            input.credentialChoice.value === "keep" &&
            !!input.editingConnection.value?.credentialId;
        if (
            provider.credential.required &&
            !keepingBinding &&
            !input.editingConnection.value &&
            !linkedCredentialId &&
            !inlineKey
        ) {
            toast.error(t("settings.providerHub.toastApiKeyRequired"));
            return false;
        }
        const connectionKey = input.form.connectionKey.trim();
        if (!/^[a-z0-9]+(?:-[a-z0-9]+)*$/.test(connectionKey) || connectionKey.length > 64) {
            toast.error(t("settings.providerHub.toastKeyInvalid"));
            return false;
        }
        if (input.form.modelDiscovery === "remote-models" && input.form.modelDiscoveryUrl.trim()) {
            const issue = validateField(
                "provider.modelDiscoveryUrl",
                input.form.modelDiscoveryUrl,
            ).primaryIssue;
            if (issue) {
                toast.error(t(issue.messageKey));
                return false;
            }
            if (input.modelDiscoveryUrlState.value.kind === "cross-origin")
                toast.warning(t("settings.providerHub.modelDiscoveryUrlCrossOrigin"));
            toast.error(t("settings.providerHub.modelDiscoveryUrlUnsupported"));
            return false;
        }
        if (duplicateLabel) toast.warning(t("settings.providerHub.toastLabelDuplicate"));
        if (input.limitsHasError()) {
            toast.error(t("settings.providerHub.limitsPositiveInteger"));
            return false;
        }
        return true;
    }

    return {
        configureFirstMissingKey,
        closeForm,
        openConnect,
        openPicker,
        previewTypeChange,
        resetForm,
        validateForm,
    };
}
