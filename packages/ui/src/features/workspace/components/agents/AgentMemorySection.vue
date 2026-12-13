<script setup lang="ts">
import { computed, ref, toRef } from "vue";
import { useT } from "@/i18n/useT";
import type { WorkspaceAgentBinding } from "../../../../composables/api";
import type { WorkspaceAgentsPanelReactive } from "../../composables/useWorkspaceAgentsPanel";
import { validateField } from "../../../../lib/formValidation";
import { formatDateTime } from "../../../../lib/dateFormat";
import { Switch } from "../../../../components/ui/switch";

/** 记忆面板：读写都经 `panel` 的会话级状态，本组件不自持请求。 */
const props = defineProps<{ panel: WorkspaceAgentsPanelReactive; agent: WorkspaceAgentBinding }>();
const t = useT();
const memoryPrincipalId = toRef(props.panel, "memoryPrincipalId");
const memories = toRef(props.panel, "memories");
const memoryState = toRef(props.panel, "memoryState");
const memoryError = toRef(props.panel, "memoryError");
const memoryCreateOpen = toRef(props.panel, "memoryCreateOpen");
const memoryCreateContent = toRef(props.panel, "memoryCreateContent");
const memoryCreatePinned = toRef(props.panel, "memoryCreatePinned");
const memoryEditingId = toRef(props.panel, "memoryEditingId");
const memoryEditContent = toRef(props.panel, "memoryEditContent");
const memoryEditPinned = toRef(props.panel, "memoryEditPinned");
const memoryPendingArchiveId = toRef(props.panel, "memoryPendingArchiveId");
const memoryWriteBusy = toRef(props.panel, "memoryWriteBusy");
const memoryActionError = toRef(props.panel, "memoryActionError");
const memoryToggleBusy = toRef(props.panel, "memoryToggleBusy");
const memoryToggleError = toRef(props.panel, "memoryToggleError");
const showArchivedMemories = toRef(props.panel, "showArchivedMemories");
const archiveStatusSupported = toRef(props.panel, "archiveStatusSupported");
const capabilityState = toRef(props.panel, "capabilityState");
const canWriteMemories = toRef(props.panel, "canWriteMemories");
const memoryEnabled = toRef(props.panel, "memoryEnabled");
const memoryTypesMissing = toRef(props.panel, "memoryTypesMissing");
/** 新建记忆的内容必填、多行：走 textarea.required.2000（允许换行，上限 2000 码点）。 */
const tried = ref(false);
const memoryContentValidation = computed(() =>
    validateField("textarea.required.2000", memoryCreateContent.value, { touched: tried.value }),
);

/** 保存入口：置位 tried 后交给 panel，非法值挡在提交前。 */
function submitMemoryCreateChecked(): void {
    tried.value = true;
    if (memoryContentValidation.value.submitDisabled) return;
    submitMemoryCreate(props.agent.principalId);
}

const memoryOriginLabel = props.panel.memoryOriginLabel;
const loadMemories = props.panel.loadMemories;
const toggleShowArchived = props.panel.toggleShowArchived;
const toggleMemories = props.panel.toggleMemories;
const toggleMemoryEnabled = props.panel.toggleMemoryEnabled;
const openMemoryCreate = props.panel.openMemoryCreate;
const cancelMemoryCreate = props.panel.cancelMemoryCreate;
const submitMemoryCreate = props.panel.submitMemoryCreate;
const startEditMemory = props.panel.startEditMemory;
const cancelEditMemory = props.panel.cancelEditMemory;
const saveEditMemory = props.panel.saveEditMemory;
const requestArchiveMemory = props.panel.requestArchiveMemory;
const cancelArchiveMemory = props.panel.cancelArchiveMemory;
const confirmArchiveMemory = props.panel.confirmArchiveMemory;
</script>

<template>
    <div class="border-t pt-3" data-testid="agent-memory-section">
        <div class="flex items-center gap-2">
            <button
                type="button"
                class="flex flex-1 items-center justify-between gap-2 rounded-md border px-2 py-1 text-xs disabled:opacity-50"
                :data-testid="`agent-memory-toggle-${agent.principalId}`"
                :aria-expanded="memoryPrincipalId === agent.principalId"
                :aria-controls="`agent-memory-panel-${agent.principalId}`"
                @click="toggleMemories(agent)"
            >
                <span>{{ t("workspace.agentMemoryTitle") }}</span>
                <span class="text-xs text-muted-foreground">{{
                    canWriteMemories === true
                        ? t("workspace.agentMemoryWritableBadge")
                        : canWriteMemories === false
                          ? t("workspace.agentMemoryReadonlyBadge")
                          : capabilityState === "loading"
                            ? t("workspace.agentPermissionLoading")
                            : t("workspace.agentPermissionUnavailable")
                }}</span>
            </button>
            <!-- 启用记忆：与设置页同一个 Switch（reka-ui），不混用 checkbox。 -->
            <label
                v-if="canWriteMemories === true"
                class="flex shrink-0 items-center gap-1.5 text-xs text-muted-foreground"
            >
                <Switch
                    :model-value="memoryEnabled"
                    :disabled="memoryToggleBusy"
                    :data-testid="`agent-memory-enabled-${agent.principalId}`"
                    @update:model-value="(next: boolean) => toggleMemoryEnabled(agent, next)"
                />
                {{ t("workspace.agentMemoryEnabledToggle") }}
            </label>
        </div>
        <!--
        契约：`types: []` 等价"记忆实际不写入" ⇒ 开关开着也不生效。
        照实提示，**不**把开关画成"关" —— 那样用户点了没反应，是另一种谎。

        **必须在这一行 flex 之外**：上面那行是 `flex items-center`，把这段放进
        去会跟 `flex-1` 的折叠按钮抢宽度（窄档折行、按钮文字被挤）。
    -->
        <p
            v-if="memoryTypesMissing && canWriteMemories === true"
            class="mt-1 text-xs text-amber-600 dark:text-amber-500"
            :data-testid="`agent-memory-no-types-${agent.principalId}`"
        >
            {{ t("workspace.agentMemoryNoTypes") }}
        </p>
        <div
            v-if="memoryPrincipalId === agent.principalId"
            :id="`agent-memory-panel-${agent.principalId}`"
            class="mt-2 space-y-2"
            :data-testid="`agent-memory-panel-${agent.principalId}`"
        >
            <!-- 有 MEMORY_WRITE 时把只读提示换成写入入口；
             没有权限时保留只读提示（不留任何看起来能用的控件）。 -->
            <p
                v-if="canWriteMemories !== true"
                class="text-xs text-muted-foreground"
                data-testid="agent-memory-readonly-hint"
            >
                {{
                    canWriteMemories === false
                        ? t("workspace.agentMemoryReadonlyHint")
                        : capabilityState === "loading"
                          ? t("workspace.agentPermissionLoading")
                          : t("workspace.agentPermissionUnavailable")
                }}
            </p>
            <div v-else class="space-y-2">
                <div class="flex items-center justify-between gap-2">
                    <label class="flex items-center gap-1.5 text-xs text-muted-foreground">
                        <Switch
                            :model-value="showArchivedMemories"
                            :disabled="!archiveStatusSupported"
                            :data-testid="`agent-memory-show-archived-${agent.principalId}`"
                            @update:model-value="toggleShowArchived(agent)"
                        />
                        {{ t("workspace.agentMemoryShowArchived") }}
                    </label>
                    <button
                        type="button"
                        class="rounded-md bg-primary px-2 py-1 text-xs text-primary-foreground disabled:opacity-50"
                        :data-testid="`agent-memory-create-open-${agent.principalId}`"
                        :disabled="memoryWriteBusy || !memoryEnabled"
                        @click="openMemoryCreate"
                    >
                        {{ t("workspace.agentMemoryCreateOpen") }}
                    </button>
                </div>
                <p
                    v-if="!archiveStatusSupported"
                    class="text-xs text-muted-foreground"
                    :data-testid="`agent-memory-archived-unsupported-${agent.principalId}`"
                >
                    {{ t("workspace.agentMemoryArchivedUnsupported") }}
                </p>
                <div
                    v-if="memoryCreateOpen"
                    class="space-y-2 rounded-md border p-2"
                    :data-testid="`agent-memory-create-form-${agent.principalId}`"
                >
                    <label class="block text-xs text-muted-foreground">
                        {{ t("workspace.agentMemoryContentLabel") }}
                        <textarea
                            v-model="memoryCreateContent"
                            data-form-field="textarea.required.2000"
                            class="mt-1 w-full rounded-md border px-2 py-1 text-xs"
                            rows="3"
                            :data-testid="`agent-memory-create-content-${agent.principalId}`"
                        />
                    </label>
                    <div class="flex flex-wrap items-center gap-3">
                        <label class="flex items-center gap-1.5 text-xs text-muted-foreground">
                            <Switch
                                :model-value="memoryCreatePinned"
                                :data-testid="`agent-memory-create-pinned-${agent.principalId}`"
                                @update:model-value="(next: boolean) => (memoryCreatePinned = next)"
                            />
                            {{ t("workspace.agentMemoryPinnedToggle") }}
                        </label>
                        <div class="ml-auto flex gap-2">
                            <button
                                type="button"
                                class="rounded-md border px-2 py-1 text-xs"
                                :data-testid="`agent-memory-create-cancel-${agent.principalId}`"
                                @click="cancelMemoryCreate"
                            >
                                {{ t("workspace.cancel") }}
                            </button>
                            <button
                                type="button"
                                class="rounded-md bg-primary px-2 py-1 text-xs text-primary-foreground disabled:opacity-50"
                                :data-testid="`agent-memory-create-save-${agent.principalId}`"
                                :disabled="
                                    memoryWriteBusy || memoryContentValidation.submitDisabled
                                "
                                @click="submitMemoryCreateChecked"
                            >
                                {{ t("workspace.agentMemorySave") }}
                            </button>
                        </div>
                    </div>
                </div>
                <p
                    v-if="memoryContentValidation.showError"
                    class="text-xs text-destructive"
                    :data-testid="`agent-memory-create-content-error-${agent.principalId}`"
                >
                    {{ t(memoryContentValidation.primaryIssue!.messageKey) }}
                </p>
                <p
                    v-if="memoryActionError"
                    role="alert"
                    class="text-xs text-destructive"
                    data-testid="agent-memory-action-error"
                >
                    {{ memoryActionError }}
                </p>
                <p
                    v-if="memoryToggleError"
                    role="alert"
                    class="text-xs text-destructive"
                    data-testid="agent-memory-toggle-error"
                >
                    {{ memoryToggleError }}
                </p>
            </div>
            <p
                v-if="!memoryEnabled"
                class="text-xs text-muted-foreground"
                data-testid="agent-memory-disabled-hint"
            >
                {{ t("workspace.agentMemoryDisabledHint") }}
            </p>
            <p
                v-if="memoryState === 'loading'"
                role="status"
                class="text-xs text-muted-foreground"
                data-testid="agent-memory-loading"
            >
                {{ t("workspace.agentMemoryLoading") }}
            </p>
            <div
                v-else-if="memoryState === 'failed'"
                class="space-y-1"
                data-testid="agent-memory-failed"
            >
                <p role="alert" class="text-xs text-destructive">
                    {{ memoryError }}
                </p>
                <button
                    type="button"
                    class="rounded-md border px-2 py-1 text-xs"
                    :data-testid="`agent-memory-retry-${agent.principalId}`"
                    @click="loadMemories(agent.principalId)"
                >
                    {{ t("workspace.agentMemoryRetry") }}
                </button>
            </div>
            <div v-else-if="memories.length === 0" class="space-y-2">
                <p
                    class="rounded-md border border-dashed p-3 text-xs text-muted-foreground"
                    data-testid="agent-memory-empty"
                >
                    {{ t("workspace.agentMemoryEmpty") }}
                </p>
                <!-- 空态要给下一步动作，而不是只有一行灰字（用户裁定 v2）。 -->
                <div v-if="canWriteMemories === true" class="flex justify-center">
                    <button
                        type="button"
                        class="rounded-md bg-primary px-3 py-1 text-xs text-primary-foreground"
                        :data-testid="`agent-memory-empty-cta-${agent.principalId}`"
                        @click="openMemoryCreate"
                    >
                        {{ t("workspace.agentMemoryEmptyCta") }}
                    </button>
                </div>
            </div>
            <ul
                v-else
                class="space-y-2"
                :class="memoryEnabled ? '' : 'opacity-60'"
                data-testid="agent-memory-list"
            >
                <li
                    v-for="memory in memories"
                    :key="memory.id"
                    class="rounded-md border p-2"
                    :data-testid="`agent-memory-item-${memory.id}`"
                >
                    <div class="flex flex-wrap items-center gap-1.5 text-xs">
                        <!-- 来源 chip：CP 未透出 origin 时不渲染（不回落到默认值）。 -->
                        <span
                            v-if="memory.origin"
                            class="rounded border px-1.5 py-0.5 text-muted-foreground"
                            :data-testid="`agent-memory-origin-${memory.id}`"
                            :data-memory-origin="memory.origin"
                        >
                            {{ memoryOriginLabel(memory.origin) }}
                        </span>
                        <!-- pinned 是 CP 的值，UI 只照显示（不猜默认、不重排）。 -->
                        <span
                            v-if="memory.pinned"
                            class="rounded border border-amber-500/40 px-1.5 py-0.5 text-amber-600"
                            :data-testid="`agent-memory-pinned-${memory.id}`"
                        >
                            {{ t("workspace.agentMemoryPinned") }}
                        </span>
                        <span
                            class="text-muted-foreground"
                            :data-testid="`agent-memory-updated-${memory.id}`"
                        >
                            {{ t("workspace.agentMemoryUpdatedAt") }}:
                            {{ formatDateTime(memory.updatedAt) }}
                        </span>
                        <!-- 行内操作只在有 MEMORY_WRITE 时出现。 -->
                        <span
                            v-if="canWriteMemories === true && memoryEditingId !== memory.id"
                            class="ml-auto flex gap-2"
                        >
                            <button
                                type="button"
                                class="rounded-md border px-2 py-0.5 text-xs"
                                :data-testid="`agent-memory-edit-${memory.id}`"
                                :disabled="memoryWriteBusy"
                                @click="startEditMemory(memory)"
                            >
                                {{ t("workspace.agentMemoryEdit") }}
                            </button>
                            <button
                                type="button"
                                class="rounded-md border px-2 py-0.5 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground disabled:opacity-50"
                                :data-testid="`agent-memory-archive-${memory.id}`"
                                :disabled="memoryWriteBusy || !memoryEnabled"
                                @click="requestArchiveMemory(memory.id)"
                            >
                                {{ t("workspace.agentMemoryArchive") }}
                            </button>
                        </span>
                    </div>
                    <div
                        v-if="memoryEditingId === memory.id"
                        class="mt-2 space-y-2"
                        :data-testid="`agent-memory-edit-form-${memory.id}`"
                    >
                        <textarea
                            v-model="memoryEditContent"
                            class="w-full rounded-md border px-2 py-1 text-xs"
                            rows="3"
                            :data-testid="`agent-memory-edit-content-${memory.id}`"
                        />
                        <div class="flex flex-wrap items-center gap-3 text-xs">
                            <label class="flex items-center gap-1.5 text-muted-foreground">
                                <Switch
                                    :model-value="memoryEditPinned"
                                    :data-testid="`agent-memory-edit-pinned-${memory.id}`"
                                    @update:model-value="
                                        (next: boolean) => (memoryEditPinned = next)
                                    "
                                />
                                {{ t("workspace.agentMemoryPinnedToggle") }}
                            </label>
                            <div class="ml-auto flex gap-2">
                                <button
                                    type="button"
                                    class="rounded-md border px-2 py-1 text-xs"
                                    :data-testid="`agent-memory-edit-cancel-${memory.id}`"
                                    @click="cancelEditMemory"
                                >
                                    {{ t("workspace.cancel") }}
                                </button>
                                <button
                                    type="button"
                                    class="rounded-md bg-primary px-2 py-1 text-xs text-primary-foreground disabled:opacity-50"
                                    :data-testid="`agent-memory-edit-save-${memory.id}`"
                                    :disabled="memoryWriteBusy || !memoryEditContent.trim()"
                                    @click="saveEditMemory(agent.principalId, memory.id)"
                                >
                                    {{ t("workspace.agentMemorySave") }}
                                </button>
                            </div>
                        </div>
                    </div>
                    <div
                        v-if="memoryPendingArchiveId === memory.id"
                        class="mt-2 flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/40 bg-background px-2 py-1 text-xs"
                        :data-testid="`agent-memory-archive-confirm-${memory.id}`"
                    >
                        <span>{{ t("workspace.agentMemoryArchiveConfirm") }}</span>
                        <span class="flex gap-2">
                            <button
                                type="button"
                                class="rounded-md border px-2 py-0.5 text-xs"
                                :data-testid="`agent-memory-archive-cancel-${memory.id}`"
                                @click="cancelArchiveMemory"
                            >
                                {{ t("workspace.cancel") }}
                            </button>
                            <button
                                type="button"
                                class="rounded-md border border-destructive/50 px-2 py-0.5 text-xs text-destructive disabled:opacity-50"
                                :data-testid="`agent-memory-archive-confirm-button-${memory.id}`"
                                :disabled="memoryWriteBusy"
                                @click="confirmArchiveMemory(agent.principalId, memory.id)"
                            >
                                {{ t("workspace.agentMemoryArchiveConfirmAction") }}
                            </button>
                        </span>
                    </div>
                    <p
                        v-if="memoryEditingId !== memory.id"
                        class="mt-1 max-h-40 overflow-y-auto whitespace-pre-wrap break-words text-xs"
                        :data-testid="`agent-memory-content-${memory.id}`"
                    >
                        {{ memory.content }}
                    </p>
                </li>
            </ul>
        </div>
    </div>
</template>
