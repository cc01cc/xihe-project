/**
 * Provider Hub 连接的持久化动作：保存 / 校验 / 设默认 / 删除。
 *
 * <p>从 `useProviderConnections` 整段外移：状态仍由 `UseProviderConnectionsInput` 持有，
 * 这里只做「读 input + 调服务」的动作，判据与顺序原样搬家。</p>
 */
import { toast } from "vue-sonner";
import type { RuntimeTranslate } from "../../../i18n/useT";
import { logger } from "../../../lib/logger";
import { ApiError } from "../../../composables/api";
import {
    createProviderConnection,
    deleteProviderConnection,
    getDeleteImpact,
    updateProviderConnection,
    verifyProviderConnection,
} from "../../../services/providerConnectionService";
import { templateKey } from "../../../services/apiRequestTemplates";
import type {
    ProviderConnection,
    ProviderConnectionInput,
} from "../../../types/providerConnection";
import { verifyFailureText } from "../providerHubUx";
import type { UseProviderConnectionsInput } from "./useProviderConnections";

interface PersistenceContext {
    input: UseProviderConnectionsInput;
    t: RuntimeTranslate;
    validateForm: () => boolean;
    load: () => Promise<void>;
    closeForm: () => void;
    watchVerifyTerminal: (connectionId: string) => void;
    reportVerifyReady: (connection: ProviderConnection) => Promise<void>;
}
export function createProviderConnectionPersistence(ctx: PersistenceContext) {
    const input = ctx.input;
    const t = ctx.t;
    const { validateForm, load, closeForm, watchVerifyTerminal, reportVerifyReady } = ctx;

    async function save() {
        if (!validateForm()) return;
        const provider = input.selectedProvider.value!;
        const pair = input.formType.value!;
        const existing = input.editingConnection.value;
        const label = input.form.label.trim();
        const connectionKey = input.form.connectionKey.trim();
        const inlineKey = input.form.apiKey.trim();
        const linkedCredentialId = input.form.credentialId.trim();
        const changedType =
            existing &&
            (existing.apiTypeId !== pair.apiTypeId || existing.apiTypeVersion !== pair.version);
        const defaultTemplate = input.formTemplates.value.find(
            (item) => templateKey(item) === input.targetDefaultKey.value,
        );
        input.saving.value = true;
        try {
            const payload: ProviderConnectionInput = {
                providerId: provider.id,
                label,
                scope: input.formScope.value,
                connectionKey,
                apiTypeId: pair.apiTypeId,
                apiTypeVersion: pair.version,
                ...(existing
                    ? {
                          expectedRevision:
                              input.typeImpact.value?.connectionRevision ?? existing.revision,
                      }
                    : {}),
                ...(changedType
                    ? {
                          confirmedTypeChange: true,
                          ...(defaultTemplate
                              ? {
                                    connectionDefaultTemplateRef: {
                                        layer: defaultTemplate.layer,
                                        templateId: defaultTemplate.templateId,
                                        version: defaultTemplate.version,
                                    },
                                }
                              : {}),
                      }
                    : {}),
                ...(input.credentialChoice.value === "bind" && linkedCredentialId
                    ? { credentialId: linkedCredentialId }
                    : {}),
                ...(input.credentialChoice.value === "inline" && inlineKey
                    ? { apiKey: inlineKey }
                    : {}),
                baseUrl: input.form.baseUrl.trim(),
                modelDiscovery: input.form.modelDiscovery,
                proxySelection: input.form.proxySelection,
                manualModels: input.form.manualModels
                    .split(/[,\n]/)
                    .map((item) => item.trim())
                    .filter(Boolean),
                ...(existing && input.resourceLimits.value ? input.resourceLimits.value : {}),
            };
            const connection = existing
                ? await updateProviderConnection(existing.id, payload)
                : await createProviderConnection(payload);
            input.selectedConnectionId.value = connection.id;
            input.configStore.invalidateProviderConnections();
            await load();
            toast.success(t("settings.providerHub.toastSaved"));
            if (connection.hasKey || connection.credentialId) {
                input.editingConnection.value = connection;
                input.credentialChoice.value = "keep";
                input.form.apiKey = "";
                input.form.credentialId = "";
                await verifyOnly();
            }
        } catch (cause: unknown) {
            logger.warn("Provider Hub save failed", cause);
            const problem = cause instanceof ApiError ? cause.problem : undefined;
            if (problem?.code === "PROVIDER_CONNECTION_LABEL_CONFLICT") {
                toast.error(t("settings.providerHub.toastLabelConflict"));
            } else if (
                problem?.code === "PROVIDER_CONNECTION_INVALID" &&
                problem.field === "label"
            ) {
                toast.error(t("settings.providerHub.toastLabelInvalid"));
            } else {
                toast.error(
                    cause instanceof Error
                        ? cause.message
                        : t("settings.providerHub.toastSaveFailed"),
                );
            }
            return;
        } finally {
            input.saving.value = false;
        }
        closeForm();
    }

    async function saveConnectionInput(payload: ProviderConnectionInput) {
        const connection = input.activeConnection.value;
        if (!connection || input.propsReadonly.value || input.savingConnection.value) return;
        const label = payload.label.trim();
        const duplicate = input.connections.value.some(
            (item) =>
                item.id !== connection.id &&
                item.providerId === payload.providerId &&
                item.scope === payload.scope &&
                item.label.trim().toLowerCase() === label.toLowerCase(),
        );
        if (duplicate) {
            toast.warning(t("settings.providerHub.toastLabelDuplicate"));
            return;
        }
        input.savingConnection.value = true;
        try {
            const updated = await updateProviderConnection(connection.id, payload);
            input.selectedConnectionId.value = updated.id;
            input.configStore.invalidateProviderConnections();
            await load();
            toast.success(t("settings.providerHub.toastSaved"));
        } catch (cause: unknown) {
            logger.warn("Provider Hub inline save failed", cause);
            const problem = cause instanceof ApiError ? cause.problem : undefined;
            if (problem?.code === "PROVIDER_CONNECTION_LABEL_CONFLICT") {
                toast.error(t("settings.providerHub.toastLabelConflict"));
            } else if (
                problem?.code === "PROVIDER_CONNECTION_INVALID" &&
                problem.field === "label"
            ) {
                toast.error(t("settings.providerHub.toastLabelInvalid"));
            } else {
                toast.error(
                    cause instanceof Error
                        ? cause.message
                        : t("settings.providerHub.toastSaveFailed"),
                );
            }
        } finally {
            input.savingConnection.value = false;
        }
    }

    async function saveDetailKey(apiKey: string) {
        const connection = input.activeConnection.value;
        const key = apiKey.trim();
        if (!connection || input.propsReadonly.value || input.savingConnection.value) return;
        if (!key) {
            toast.error(t("settings.providerHub.toastApiKeyRequired"));
            return;
        }
        input.savingConnection.value = true;
        try {
            const updated = await updateProviderConnection(connection.id, {
                apiKey: key,
                expectedRevision: connection.revision,
            });
            input.selectedConnectionId.value = updated.id;
            input.configStore.invalidateProviderConnections();
            await load();
            toast.success(t("settings.providerHub.credentialSaved"));
            // saving a new key must not leave the row in VERIFYING until a
            // second click. Reuse the existing verify entry, then let the terminal watcher
            // land the final READY / failure state.
            input.verifyTimeouts.clear(updated.id);
            const result = await verifyProviderConnection(updated.id);
            input.configStore.invalidateProviderConnections();
            await load();
            watchVerifyTerminal(updated.id);
            if (result.connection.status !== "READY") {
                toast.error(
                    t("settings.providerHub.toastStatus", {
                        status: input.statusLabel(result.connection.status),
                    }),
                );
            } else {
                await reportVerifyReady(result.connection);
            }
        } catch (cause: unknown) {
            logger.warn("Provider Hub credential save failed", cause);
            toast.error(
                cause instanceof Error && cause.message
                    ? cause.message
                    : t("settings.providerHub.toastSaveFailed"),
            );
        } finally {
            input.savingConnection.value = false;
        }
    }

    async function verifyOnly() {
        if (!validateForm()) return;
        const connection = input.editingConnection.value;
        if (!connection) {
            toast.error(t("settings.providerHub.verifyNeedsSave"));
            return;
        }
        const draftKey =
            input.credentialChoice.value === "inline" && input.form.apiKey.trim().length > 0;
        const storedBinding = connection.credentialId ?? "";
        const bindingChanged =
            input.credentialChoice.value === "bind" &&
            input.form.credentialId.trim() !== storedBinding;
        if (draftKey || bindingChanged) {
            toast.error(t("settings.providerHub.verifyNeedsSave"));
            return;
        }
        if (!connection.hasKey && !connection.credentialId) {
            toast.error(t("settings.providerHub.toastApiKeyRequired"));
            return;
        }
        input.verifyTimeouts.clear(connection.id);
        input.verifyingForm.value = true;
        try {
            const result = await verifyProviderConnection(connection.id);
            input.configStore.invalidateProviderConnections();
            await load();
            watchVerifyTerminal(connection.id);
            if (result.connection.status === "READY") {
                await reportVerifyReady(result.connection);
            } else {
                toast.error(
                    t("settings.providerHub.toastStatus", {
                        status: input.statusLabel(result.connection.status),
                    }),
                );
            }
        } catch (cause: unknown) {
            logger.warn("Provider Hub form verification failed", cause);
            toast.error(verifyFailureText(t, cause, t("settings.providerHub.toastVerifyFailed")));
        } finally {
            input.verifyingForm.value = false;
        }
    }

    async function verify(connection: ProviderConnection) {
        input.verifyTimeouts.clear(connection.id);
        input.verifyingId.value = connection.id;
        try {
            const result = await verifyProviderConnection(connection.id);
            input.configStore.invalidateProviderConnections();
            await load();
            watchVerifyTerminal(connection.id);
            if (result.connection.status === "READY") {
                await reportVerifyReady(result.connection);
            } else {
                toast.error(
                    t("settings.providerHub.toastStatus", {
                        status: input.statusLabel(result.connection.status),
                    }),
                );
            }
        } catch (cause: unknown) {
            logger.warn("Provider Hub verification failed", cause);
            toast.error(verifyFailureText(t, cause, t("settings.providerHub.toastVerifyFailed")));
        } finally {
            input.verifyingId.value = null;
        }
    }

    async function setAsDefault(connection: ProviderConnection, modelOverride?: string) {
        if (input.propsReadonly.value || input.savingDefault.value) return;
        const models = input.chatModelsOf(connection);
        const profile = input.storedProfile.value;
        const model =
            modelOverride ??
            (profile && models.includes(profile.model) ? profile.model : models[0]);
        if (!model) {
            toast.error(t("settings.providerHub.toastNoModel"));
            return;
        }
        input.savingDefault.value = true;
        try {
            await input.configStore.putLayerConfig(input.currentLayer.value, "model-config", {
                body: {
                    ...input.layerLlmEntries.value,
                    profile: JSON.stringify({
                        providerId: connection.providerId,
                        connectionKey: connection.connectionKey,
                        model,
                    }),
                },
            });
            await input.configStore.loadLayerDomains(input.currentLayer.value);
            input.refreshProfileWarning();
            toast.success(
                modelOverride
                    ? t("settings.providerHub.toastDefaultModelUpdated")
                    : t("settings.providerHub.toastDefaultConnectionUpdated"),
            );
        } catch (cause) {
            logger.warn("Set default failed", cause);
            toast.error(
                cause instanceof Error
                    ? cause.message
                    : t("settings.providerHub.toastDefaultUpdateFailed"),
            );
        } finally {
            input.savingDefault.value = false;
        }
    }

    async function remove(connection: ProviderConnection) {
        input.deleteError.value = "";
        input.deleteImpact.value = null;
        input.deleteTarget.value = connection;
        input.deleteImpactLoading.value = true;
        try {
            input.deleteImpact.value = await getDeleteImpact(connection.id);
        } catch (cause: unknown) {
            logger.warn("Provider Hub delete impact failed", cause);
            input.deleteError.value =
                cause instanceof Error
                    ? cause.message
                    : t("settings.providerHub.toastDeletePreviewFailed");
        } finally {
            input.deleteImpactLoading.value = false;
        }
    }

    function closeDeleteDialog() {
        input.deleteTarget.value = null;
        input.deleteImpact.value = null;
        input.deleteError.value = "";
    }

    function cancelDelete() {
        if (input.deleting.value) return;
        closeDeleteDialog();
    }

    async function confirmDelete() {
        const target = input.deleteTarget.value;
        if (!target || input.deleting.value) return;
        input.deleting.value = true;
        input.deleteError.value = "";
        try {
            await deleteProviderConnection(target.id);
            input.configStore.invalidateProviderConnections();
            await load();
            toast.success(t("settings.providerHub.toastDeleted"));
            closeDeleteDialog();
        } catch (cause: unknown) {
            logger.warn("Provider Hub delete failed", cause);
            input.deleteError.value =
                cause instanceof Error
                    ? cause.message
                    : t("settings.providerHub.toastDeleteFailed");
        } finally {
            input.deleting.value = false;
        }
    }

    return {
        cancelDelete,
        closeDeleteDialog,
        confirmDelete,
        remove,
        save,
        saveConnectionInput,
        saveDetailKey,
        setAsDefault,
        verify,
        verifyOnly,
    };
}
