<script setup lang="ts">
/**
 * 会话设置的「模型」段，继承与覆盖两态。
 *
 * <p>唯一的模型段实现。父面板 `SessionContextPanel.vue` 只挂载本组件，不保留重复逻辑。</p>
 *
 * <p><b>两态</b>：继承 = 会话行四列不完整；覆盖 = 四列齐全（与 CP
 * `isModelBindingComplete` 同口径）。覆盖态展示 provider / connection / model 与模板 pin，
 * 并提供建立/改写覆盖与「切回继承」两条写路径。</p>
 *
 * <p><b>两条写路径不混</b>：建立/改写走既有 `PATCH /api/v1/sessions/{id}` 的四元组 + 所选连接
 * revision；清除必须用 `clearModelBinding: true`，不能用四列全空（CP 把 `null`
 * 当"未提供"，全空是 no-op）。</p>
 */
import { computed, ref, watch } from "vue";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import { toast } from "vue-sonner";
import { request, type ApiSession } from "../../../../composables/api";
import { useAuthStore } from "../../../../stores/auth";
import { useConfigStore } from "../../../../stores/config";
import { useSessionStore } from "../../../../stores/session";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { logger } from "../../../../lib/logger";
import { causeErrorToastText, presentCauseError } from "../../../../lib/errorMessages";
import { getProviderInfo } from "../../../../types/provider";
import {
    chatConnectionsOf,
    connectionInvisible as isConnectionInvisible,
    connectionModelsOf,
    connectionOptionsOf,
    draftComplete as isDraftComplete,
    draftFromSession,
    draftPartial as isDraftPartial,
    providerIdsOf,
    sessionModelStateOf,
    whitelistNoticeOf,
    type SessionModelDraft,
} from "./sessionModelDraft";
import SessionModelBindingSummary from "./SessionModelBindingSummary.vue";
import SessionModelBindingEditor from "./SessionModelBindingEditor.vue";

const props = defineProps<{ sessionId: string }>();

const t = useT();
const runtimeT = useRuntimeT();
const authStore = useAuthStore(),
    configStore = useConfigStore(),
    sessionStore = useSessionStore(),
    participantsStore = useSessionParticipantsStore();

const sessionRow = computed(() =>
    sessionStore.sessions.find((item) => item.id === props.sessionId),
);
const modelBinding = computed(() => sessionModelStateOf(sessionRow.value));
const modelOverride = computed(() => modelBinding.value.complete);
const modelBusy = ref(false),
    modelError = ref<string | null>(null);

const modelConnectionDisplay = computed(() => {
    const id = modelBinding.value.connectionId;
    if (!id) return "";
    const connection = configStore.providerConnections.find((item) => item.id === id);
    return (connection?.label ?? "").trim() || connection?.connectionKey || id;
});
const modelConnectionLine = computed(() =>
    t("sessionSettings.modelConnectionLine", {
        connection: modelConnectionDisplay.value,
        revision:
            typeof modelBinding.value.revision === "number"
                ? String(modelBinding.value.revision)
                : "—",
    }),
);

const modelTemplateLabel = computed(() => {
    const row = sessionRow.value;
    if (
        !row?.contextTemplateLayer ||
        !row.contextTemplateId ||
        row.contextTemplateVersion === null ||
        row.contextTemplateVersion === undefined
    )
        return null;
    const layerKeys: Record<string, string> = {
        instance: "settings.contextTemplate.layerInstance",
        user: "settings.contextTemplate.layerUser",
        workspace: "settings.contextTemplate.layerWorkspace",
    };
    const layer = layerKeys[row.contextTemplateLayer]
        ? runtimeT(layerKeys[row.contextTemplateLayer]!)
        : row.contextTemplateLayer;
    return `${layer} · ${row.contextTemplateId} v${row.contextTemplateVersion}`;
});

const inheritanceSource = computed(() =>
    configStore.getChatModelSource(props.sessionId, authStore.currentWorkspaceId),
);
const inheritanceSourceLabel = computed(() => {
    const source = inheritanceSource.value;
    if (source.status === "loading") return t("chat.composerMeta.modelSourceResolving");
    if (source.status === "unavailable") return t("chat.composerMeta.modelSourceUnknown");
    if (!source.provider || !source.model || source.source === "none")
        return t("chat.composerMeta.modelSourceNone");
    const label =
        source.source === "agent-principal"
            ? t("chat.composerMeta.modelSourcePrincipal")
            : source.source === "llm-profile"
              ? t("chat.composerMeta.modelSourceProfile")
              : t("chat.composerMeta.modelSourceSession");
    return `${label} · ${source.provider} · ${source.model}`;
});

/**
 * 本动作走既有 `PATCH /api/v1/sessions/{id}`，其写门是会话创建者本人
 * （`SessionService#lockCurrentForMutation` 的 `userId.equals`）。owner 事实来自会话读模型
 * `ownerUserId`（sessions.user_id 投影），不是参与者行或工作区角色名特判。
 */
const isSessionOwner = computed(
    () =>
        Boolean(sessionRow.value?.ownerUserId) &&
        sessionRow.value?.ownerUserId === authStore.user?.id,
);
const canWriteModel = computed(() => isSessionOwner.value);
const permissionKnown = computed(() => participantsStore.participants !== null);
const permissionUnreadable = computed(
    () =>
        participantsStore.participants === null &&
        (participantsStore.forbidden || Boolean(participantsStore.error)),
);
const readOnlyReason = computed(() =>
    permissionUnreadable.value
        ? t("sessionSettings.modelPermissionUnreadable")
        : permissionKnown.value
          ? t("sessionSettings.modelNoPermission")
          : t("sessionSettings.modelPermissionUnknown"),
);

const modelDraft = ref<SessionModelDraft>(draftFromSession(sessionRow.value)),
    modelDraftDirty = ref(false);

watch(
    () => [
        props.sessionId,
        sessionRow.value?.modelProvider,
        sessionRow.value?.modelName,
        sessionRow.value?.providerConnectionId,
        sessionRow.value?.connectionRevision,
    ],
    () => {
        if (modelDraftDirty.value) return;
        modelDraft.value = draftFromSession(sessionRow.value);
    },
    { immediate: true },
);

const chatConnections = computed(() => chatConnectionsOf(configStore.providerConnections));
const providerOptions = computed(() =>
    providerIdsOf(chatConnections.value, modelDraft.value.provider).map((id) => ({
        id,
        label: getProviderInfo(id)?.name ?? id,
    })),
);
const connectionOptions = computed(() =>
    connectionOptionsOf(chatConnections.value, modelDraft.value.provider),
);
const selectedConnection = computed(
    () => chatConnections.value.find((item) => item.id === modelDraft.value.connectionId) ?? null,
);
const modelOptions = computed(() =>
    connectionModelsOf(
        selectedConnection.value,
        configStore.modelCache.providers,
        modelDraft.value.model,
    ),
);
const draftComplete = computed(() => isDraftComplete(modelDraft.value));
const draftPartial = computed(() => isDraftPartial(modelDraft.value));
const connectionInvisible = computed(() =>
    isConnectionInvisible(
        modelBinding.value.connectionId,
        configStore.providerConnections,
        configStore.providerConnectionsLoaded,
    ),
);
const whitelistNotice = computed(() => whitelistNoticeOf(modelDraft.value));

function markDraft(next: Partial<SessionModelDraft>): void {
    modelDraft.value = { ...modelDraft.value, ...next };
    modelDraftDirty.value = true;
    modelError.value = null;
}
function selectProvider(provider: string): void {
    markDraft({ provider, connectionId: "", model: "", connectionRevision: null });
}
function selectConnection(connectionId: string): void {
    const connection = chatConnections.value.find((item) => item.id === connectionId) ?? null;
    const models = connection
        ? connectionModelsOf(connection, configStore.modelCache.providers, "")
        : [];
    markDraft({
        connectionId,
        connectionRevision: connection?.revision ?? null,
        model: models[0] ?? "",
    });
}
function selectModel(model: string): void {
    markDraft({ model });
}

async function refreshSources(): Promise<void> {
    const sessionId = props.sessionId;
    if (!sessionId || !authStore.isAuthenticated) return;
    const row = sessionRow.value;
    if (!row) return;
    if (modelBinding.value.complete) {
        configStore.setSessionModel(sessionId, {
            provider: modelBinding.value.provider,
            model: modelBinding.value.model,
            connectionId: modelBinding.value.connectionId,
            connectionRevision: modelBinding.value.revision ?? undefined,
        });
    } else {
        configStore.setSessionModel(sessionId, { provider: "", model: "" });
    }
    await configStore.ensureChatModelSource(sessionId, authStore.currentWorkspaceId);
}

async function saveOverride(): Promise<void> {
    const sessionId = props.sessionId;
    if (!sessionId || modelBusy.value || !canWriteModel.value) return;
    if (!draftComplete.value || draftPartial.value) return;
    if (!selectedConnection.value || modelDraft.value.connectionRevision === null) {
        modelError.value = t("sessionSettings.modelConnectionNotReady");
        return;
    }
    modelBusy.value = true;
    modelError.value = null;
    try {
        const updated = await sessionStore.updateSession(sessionId, {
            modelProvider: modelDraft.value.provider,
            modelName: modelDraft.value.model,
            providerConnectionId: modelDraft.value.connectionId,
            connectionRevision: modelDraft.value.connectionRevision,
        });
        if (props.sessionId !== sessionId) return;
        configStore.setSessionModel(sessionId, {
            provider: updated.modelProvider ?? "",
            model: updated.modelName ?? "",
            connectionId: updated.providerConnectionId,
            connectionRevision: updated.connectionRevision,
        });
        modelDraftDirty.value = false;
        modelDraft.value = draftFromSession(updated);
        toast.success(t("sessionSettings.modelSaved"));
    } catch (cause) {
        if (props.sessionId !== sessionId) return;
        modelError.value = presentCauseError(
            widenTranslate(t),
            cause,
            t("sessionSettings.modelSaveFailed"),
        ).copy;
        toast.error(
            causeErrorToastText(widenTranslate(t), cause, t("sessionSettings.modelSaveFailed")),
        );
        logger.warn("Session model binding save failed", cause);
    } finally {
        modelBusy.value = false;
    }
}

async function clearOverride(): Promise<void> {
    const sessionId = props.sessionId;
    if (!sessionId || modelBusy.value || !modelOverride.value || !canWriteModel.value) return;
    modelBusy.value = true;
    modelError.value = null;
    try {
        const updated = await request<ApiSession>("/sessions/" + encodeURIComponent(sessionId), {
            method: "PATCH",
            body: JSON.stringify({ clearModelBinding: true }),
        });
        if (props.sessionId !== sessionId) return;
        sessionStore.applySessionRecord(updated);
        configStore.setSessionModel(sessionId, { provider: "", model: "" });
        modelDraftDirty.value = false;
        modelDraft.value = draftFromSession(sessionRow.value);
        toast.success(t("sessionSettings.modelCleared"));
    } catch (cause) {
        if (props.sessionId !== sessionId) return;
        modelError.value = presentCauseError(
            widenTranslate(t),
            cause,
            t("sessionSettings.modelClearFailed"),
        ).copy;
        toast.error(
            causeErrorToastText(widenTranslate(t), cause, t("sessionSettings.modelClearFailed")),
        );
        logger.warn("Session model binding clear failed", cause);
    } finally {
        modelBusy.value = false;
    }
}

watch(
    () => [
        props.sessionId,
        sessionRow.value?.updatedAt,
        sessionRow.value?.modelProvider,
        sessionRow.value?.modelName,
        sessionRow.value?.providerConnectionId,
        sessionRow.value?.connectionRevision,
    ],
    ([sessionId]) => {
        modelError.value = null;
        if (typeof sessionId === "string" && sessionId) void refreshSources();
    },
    { immediate: true },
);
</script>

<template>
    <div class="min-w-0 px-3 py-2" data-testid="session-settings-section-model">
        <div class="mb-1 flex min-w-0 items-center justify-between gap-2">
            <span class="truncate text-muted-foreground">{{
                t("sessionSettings.modelLabel")
            }}</span>
            <span
                v-if="modelOverride"
                data-testid="session-model-state-badge"
                class="shrink-0 rounded border border-amber-500/40 bg-amber-500/10 px-1.5 py-0.5 text-xs text-amber-800 dark:text-amber-300"
            >
                {{ t("sessionSettings.modelOverrideBadge") }}
            </span>
        </div>

        <p
            v-if="!sessionRow"
            data-testid="session-model-unavailable"
            class="text-xs text-muted-foreground"
        >
            {{ t("sessionSettings.modelStateUnavailable") }}
        </p>

        <template v-else>
            <SessionModelBindingSummary
                :override="modelOverride"
                :provider="modelBinding.provider"
                :model="modelBinding.model"
                :connection-line="modelConnectionLine"
                :connection-invisible="connectionInvisible"
                :template-label="modelTemplateLabel"
                :source-text="
                    modelOverride
                        ? t('sessionSettings.modelOverrideSource')
                        : inheritanceSourceLabel
                "
                :source-status="inheritanceSource.status"
            />

            <SessionModelBindingEditor
                :session-id="sessionId"
                :provider="modelDraft.provider"
                :connection-id="modelDraft.connectionId"
                :model="modelDraft.model"
                :provider-options="providerOptions"
                :connection-options="connectionOptions"
                :model-options="modelOptions"
                :busy="modelBusy"
                :dirty="modelDraftDirty"
                :complete="draftComplete"
                :partial="draftPartial"
                :editable="canWriteModel"
                :no-connections="chatConnections.length === 0"
                :catalog-failed="
                    configStore.providerConnectionsError || Boolean(configStore.modelError)
                "
                :whitelist-notice="whitelistNotice"
                :read-only-reason="readOnlyReason"
                @select-provider="selectProvider"
                @select-connection="selectConnection"
                @select-model="selectModel"
                @save="saveOverride"
            />

            <div
                v-if="modelOverride"
                class="mt-1.5 flex min-w-0 flex-wrap items-center gap-2"
                data-testid="session-model-actions"
            >
                <button
                    type="button"
                    data-testid="session-model-clear"
                    class="shrink-0 rounded-md border px-2 py-0.5 text-xs hover:bg-muted focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-50"
                    :disabled="modelBusy || !canWriteModel"
                    :title="canWriteModel ? undefined : readOnlyReason"
                    @click="clearOverride"
                >
                    {{ t("sessionSettings.modelClear") }}
                </button>
                <span
                    v-if="!canWriteModel"
                    class="min-w-0 truncate text-xs text-muted-foreground"
                    :title="readOnlyReason"
                >
                    {{ readOnlyReason }}
                </span>
            </div>
            <p
                v-if="modelError"
                data-testid="session-model-error"
                role="alert"
                class="mt-1 line-clamp-2 text-xs text-destructive"
            >
                {{ modelError }}
            </p>
        </template>
    </div>
</template>
