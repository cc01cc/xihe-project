<script setup lang="ts">
import { computed, onMounted, ref, toRef } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import type { WorkspaceAgentBinding } from "../../../../composables/api";
import type { WorkspaceAgentsPanelReactive } from "../../composables/useWorkspaceAgentsPanel";
import AgentMemorySection from "./AgentMemorySection.vue";
import AgentMemoryDisclosure from "./AgentMemoryDisclosure.vue";
import { formatDateTime } from "../../../../lib/dateFormat";
import { logger } from "../../../../lib/logger";
import { useConfigStore } from "../../../../stores/config";
import { Switch } from "../../../../components/ui/switch";
import {
    AGENT_MEMORY_PARTITIONS,
    downloadMemoryExport,
    ownedByAgent,
    partitionLabelKey,
    type AgentMemoryPartition,
    type MyMemoryRow,
} from "../agentMemoryPartitions";

/**
 * Partition shell around the frozen agent-private memory section.
 *
 * <p>`AgentMemorySection` remains the only write/read face for the agent partition, so this
 * this component does not duplicate its editor. "Mine" reads the current user's owned rows from the
 * export face. "Other users" is a disabled metadata slot because no wire route exists.</p>
 */
const props = defineProps<{
    panel: WorkspaceAgentsPanelReactive;
    agent: WorkspaceAgentBinding;
    workspaceId: string;
}>();
const t = useT();
const runtimeT = useRuntimeT();

const myMemories = toRef(props.panel, "myMemories");
const myMemoryState = toRef(props.panel, "myMemoryState");
const myMemoryError = toRef(props.panel, "myMemoryError");
const myMemoryBusyId = toRef(props.panel, "myMemoryBusyId");
const myMemoryActionError = toRef(props.panel, "myMemoryActionError");
const myMemoryExportBusy = toRef(props.panel, "myMemoryExportBusy");
const exportMyMemories = props.panel.exportMyMemories;
const requestDeleteMyMemory = props.panel.requestDeleteMyMemory;
const cancelDeleteMyMemory = props.panel.cancelDeleteMyMemory;
const confirmDeleteMyMemory = props.panel.confirmDeleteMyMemory;
const configStore = useConfigStore();

const openPartition = ref<AgentMemoryPartition>("agent_private");
const pendingDeleteId = ref<string | null>(null);

const mineRows = computed<MyMemoryRow[]>(() => myMemories.value ?? []);
const agentPrincipalId = computed(() => props.agent.principalId);
const MEMORY_INJECTION_OPT_OUT_KEY = "memoryInjectionOptOut";
const memoryInjectionOptOut = ref<boolean | null>(null);
const memoryInjectionState = ref<"loading" | "ready" | "failed">("loading");
const memoryInjectionError = ref("");
const memoryInjectionActionError = ref("");
const memoryInjectionBusy = ref(false);
let memoryInjectionGeneration = 0;

function partitionTestId(partition: AgentMemoryPartition): string {
    return `agent-memory-partition-${partition}`;
}

function readMemoryInjectionOptOut(entries: Record<string, string>): boolean {
    const raw = entries[MEMORY_INJECTION_OPT_OUT_KEY]?.trim().toLowerCase();
    if (raw === undefined || raw === "" || raw === "false") return false;
    if (raw === "true") return true;
    throw new Error("user-preference.memoryInjectionOptOut is not a boolean string");
}

async function loadMemoryInjectionOptOut(): Promise<void> {
    const ticket = ++memoryInjectionGeneration;
    memoryInjectionState.value = "loading";
    memoryInjectionError.value = "";
    memoryInjectionActionError.value = "";
    try {
        const entries = await configStore.fetchDomain("user-preference");
        if (ticket !== memoryInjectionGeneration) return;
        memoryInjectionOptOut.value = readMemoryInjectionOptOut(entries);
        memoryInjectionState.value = "ready";
    } catch (cause) {
        if (ticket !== memoryInjectionGeneration) return;
        memoryInjectionOptOut.value = null;
        memoryInjectionError.value = t("workspace.agentMemoryInjectionLoadFailed");
        memoryInjectionState.value = "failed";
        logger.warn("Load memory injection opt-out failed", cause);
    }
}

async function setMemoryInjectionOptOut(next: boolean): Promise<void> {
    if (
        memoryInjectionBusy.value ||
        memoryInjectionState.value !== "ready" ||
        memoryInjectionOptOut.value === null
    ) {
        return;
    }
    const previous = memoryInjectionOptOut.value;
    memoryInjectionBusy.value = true;
    memoryInjectionActionError.value = "";
    try {
        await configStore.putLayerConfig("user", "user-preference", {
            body: {
                [MEMORY_INJECTION_OPT_OUT_KEY]: next ? "true" : "false",
            },
        });
        memoryInjectionOptOut.value = next;
    } catch (cause) {
        memoryInjectionOptOut.value = previous;
        memoryInjectionActionError.value = t("workspace.agentMemoryInjectionSaveFailed");
        logger.warn("Save memory injection opt-out failed", cause);
    } finally {
        memoryInjectionBusy.value = false;
    }
}

function isActive(partition: AgentMemoryPartition): boolean {
    return openPartition.value === partition;
}

function open(partition: AgentMemoryPartition): void {
    if (partition === "other_users") return;
    openPartition.value = partition;
    if (partition === "mine") void props.panel.loadMyMemories();
}

function rowTestId(row: MyMemoryRow): string {
    return `agent-memory-mine-${row.id}`;
}

function ownerLabel(row: MyMemoryRow): string {
    const principalLabel = row.principalId ?? t("workspace.agentMemoryOwnerUnknown");
    return t("workspace.agentMemoryMineOwner", { principal: principalLabel });
}

function exportMine(): void {
    // The action owns the request and inline failure copy; the shell owns the concrete download.
    void Promise.resolve(exportMyMemories()).then((bundle) => {
        if (bundle) downloadMemoryExport(bundle);
    });
}

function askDelete(row: MyMemoryRow): void {
    pendingDeleteId.value = row.id;
    requestDeleteMyMemory(row.id);
}

async function confirmDelete(row: MyMemoryRow): Promise<void> {
    await confirmDeleteMyMemory(row.id);
    if (!myMemoryActionError.value) pendingDeleteId.value = null;
}

function cancelDelete(): void {
    pendingDeleteId.value = null;
    cancelDeleteMyMemory();
}

onMounted(() => {
    void loadMemoryInjectionOptOut();
});
</script>

<template>
    <div class="space-y-3 border-t pt-3" data-testid="agent-memory-partitions">
        <AgentMemoryDisclosure :workspace-id="workspaceId" :agent="agent" />
        <section
            class="rounded-md border bg-muted/20 p-2"
            data-testid="agent-memory-injection-preference"
        >
            <div class="flex flex-wrap items-start justify-between gap-3">
                <div class="min-w-0">
                    <p class="text-xs font-medium">
                        {{ t("workspace.agentMemoryInjectionTitle") }}
                    </p>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ t("workspace.agentMemoryInjectionHint") }}
                    </p>
                </div>
                <div class="flex shrink-0 items-center gap-2 text-xs">
                    <span class="text-muted-foreground">
                        {{
                            memoryInjectionState === "loading"
                                ? t("workspace.agentMemoryInjectionChecking")
                                : memoryInjectionState === "failed"
                                  ? t("workspace.agentMemoryInjectionUnknown")
                                  : memoryInjectionOptOut
                                    ? t("workspace.agentMemoryInjectionOptedOut")
                                    : t("workspace.agentMemoryInjectionAllowed")
                        }}
                    </span>
                    <Switch
                        :model-value="memoryInjectionOptOut === true"
                        :disabled="memoryInjectionState !== 'ready' || memoryInjectionBusy"
                        :aria-label="
                            memoryInjectionOptOut === true
                                ? t('workspace.agentMemoryInjectionResumeAria')
                                : t('workspace.agentMemoryInjectionAria')
                        "
                        data-testid="agent-memory-injection-opt-out"
                        @update:model-value="(next: boolean) => void setMemoryInjectionOptOut(next)"
                    />
                </div>
            </div>
            <p
                v-if="memoryInjectionState === 'loading'"
                role="status"
                class="mt-1 text-xs text-muted-foreground"
                data-testid="agent-memory-injection-loading"
            >
                {{ t("workspace.agentMemoryInjectionLoading") }}
            </p>
            <div
                v-else-if="memoryInjectionState === 'failed'"
                class="mt-1 space-y-1"
                data-testid="agent-memory-injection-failed"
            >
                <p role="alert" class="text-xs text-destructive">
                    {{ memoryInjectionError }}
                </p>
                <button
                    type="button"
                    class="rounded-md border px-2 py-1 text-xs"
                    data-testid="agent-memory-injection-retry"
                    @click="loadMemoryInjectionOptOut"
                >
                    {{ t("workspace.agentMemoryInjectionRetry") }}
                </button>
            </div>
            <p
                v-if="memoryInjectionActionError"
                role="alert"
                class="mt-1 text-xs text-destructive"
                data-testid="agent-memory-injection-action-error"
            >
                {{ memoryInjectionActionError }}
            </p>
        </section>
        <div
            class="flex flex-wrap gap-2"
            role="tablist"
            :aria-label="t('workspace.agentMemoryPartitionAria')"
        >
            <button
                v-for="partition in AGENT_MEMORY_PARTITIONS"
                :key="partition"
                type="button"
                role="tab"
                class="rounded-md border px-2 py-1 text-xs disabled:opacity-50"
                :class="
                    isActive(partition) ? 'border-primary text-primary' : 'text-muted-foreground'
                "
                :aria-selected="isActive(partition)"
                :aria-disabled="partition === 'other_users'"
                :disabled="partition === 'other_users'"
                :data-testid="partitionTestId(partition)"
                @click="open(partition)"
            >
                {{ runtimeT(partitionLabelKey(partition)) }}
            </button>
        </div>
        <p class="text-xs text-muted-foreground" data-testid="agent-memory-others-disabled-reason">
            <span class="font-medium">{{ runtimeT(partitionLabelKey("other_users")) }}</span>
            <span> · {{ t("workspace.agentMemoryOthersUnavailable") }}</span>
        </p>

        <div
            v-if="openPartition === 'agent_private'"
            role="tabpanel"
            :data-testid="partitionTestId('agent_private') + '-body'"
        >
            <AgentMemorySection :panel="panel" :agent="agent" />
        </div>

        <div
            v-else-if="openPartition === 'mine'"
            role="tabpanel"
            :data-testid="partitionTestId('mine') + '-body'"
            class="space-y-2"
        >
            <p class="text-xs text-muted-foreground" data-testid="agent-memory-mine-hint">
                {{ t("workspace.agentMemoryMineHint") }}
            </p>
            <p
                v-if="myMemoryError"
                role="alert"
                class="text-xs text-destructive"
                data-testid="agent-memory-mine-error"
            >
                {{ myMemoryError }}
            </p>
            <p
                v-if="myMemoryState === 'loading'"
                role="status"
                class="text-xs text-muted-foreground"
                data-testid="agent-memory-mine-loading"
            >
                {{ t("workspace.agentMemoryLoading") }}
            </p>
            <p
                v-else-if="myMemoryState === 'ready' && mineRows.length === 0"
                class="rounded-md border border-dashed p-3 text-xs text-muted-foreground"
                data-testid="agent-memory-mine-empty"
            >
                {{ t("workspace.agentMemoryMineEmpty") }}
            </p>
            <div v-else-if="myMemoryState === 'ready'" class="space-y-2">
                <div class="flex flex-wrap items-center gap-2">
                    <button
                        type="button"
                        class="rounded-md border px-2 py-1 text-xs disabled:opacity-50"
                        data-testid="agent-memory-mine-export"
                        :disabled="myMemoryExportBusy"
                        @click="exportMine"
                    >
                        {{
                            myMemoryExportBusy
                                ? t("workspace.agentMemoryMineExporting")
                                : t("workspace.agentMemoryMineExport")
                        }}
                    </button>
                    <span
                        v-if="myMemoryActionError"
                        role="alert"
                        class="text-xs text-destructive"
                        data-testid="agent-memory-mine-action-error"
                    >
                        {{ myMemoryActionError }}
                    </span>
                </div>
                <ul class="space-y-2" data-testid="agent-memory-mine-list">
                    <li
                        v-for="row in mineRows"
                        :key="row.id"
                        class="rounded-md border p-2"
                        :data-testid="rowTestId(row)"
                    >
                        <div class="flex flex-wrap items-center gap-1.5 text-xs">
                            <span class="rounded border px-1.5 py-0.5 text-muted-foreground">
                                {{
                                    ownedByAgent(row, agent.principalId)
                                        ? t("workspace.agentMemoryMineShared")
                                        : t("workspace.agentMemoryMinePersonal")
                                }}
                            </span>
                            <span class="text-muted-foreground">{{ ownerLabel(row) }}</span>
                            <span class="text-muted-foreground">
                                {{ t("workspace.agentMemoryUpdatedAt") }}:
                                {{ formatDateTime(row.updatedAt) }}
                            </span>
                            <span class="ml-auto flex gap-2">
                                <button
                                    type="button"
                                    class="rounded-md border px-2 py-0.5 text-xs text-destructive disabled:opacity-50"
                                    :data-testid="`agent-memory-mine-delete-${row.id}`"
                                    :disabled="myMemoryBusyId === row.id"
                                    @click="askDelete(row)"
                                >
                                    {{ t("workspace.agentMemoryMineDelete") }}
                                </button>
                            </span>
                        </div>
                        <p
                            class="mt-1 max-h-40 overflow-y-auto whitespace-pre-wrap break-words text-xs"
                            :data-testid="`agent-memory-mine-content-${row.id}`"
                        >
                            {{ row.content }}
                        </p>
                        <div
                            v-if="pendingDeleteId === row.id"
                            class="mt-2 flex flex-wrap items-center justify-between gap-2 rounded-md border border-destructive/40 bg-background px-2 py-1 text-xs"
                            :data-testid="`agent-memory-mine-delete-confirm-${row.id}`"
                        >
                            <span>{{ t("workspace.agentMemoryMineDeleteConfirm") }}</span>
                            <span class="flex gap-2">
                                <button
                                    type="button"
                                    class="rounded-md border px-2 py-0.5 text-xs"
                                    :data-testid="`agent-memory-mine-delete-cancel-${row.id}`"
                                    @click="cancelDelete"
                                >
                                    {{ t("workspace.cancel") }}
                                </button>
                                <button
                                    type="button"
                                    class="rounded-md border border-destructive/50 px-2 py-0.5 text-xs text-destructive disabled:opacity-50"
                                    :data-testid="`agent-memory-mine-delete-confirm-action-${row.id}`"
                                    :disabled="myMemoryBusyId === row.id"
                                    @click="confirmDelete(row)"
                                >
                                    {{ t("workspace.agentMemoryMineDeleteConfirmAction") }}
                                </button>
                            </span>
                        </div>
                    </li>
                </ul>
            </div>
            <p
                v-else-if="myMemoryState === 'failed'"
                class="text-xs text-muted-foreground"
                data-testid="agent-memory-mine-unavailable"
            >
                {{ t("workspace.agentMemoryMineUnavailable") }}
            </p>
        </div>

        <div
            v-else
            role="tabpanel"
            :data-testid="partitionTestId('other_users') + '-body'"
            class="rounded-md border border-dashed p-3 text-xs text-muted-foreground"
        >
            {{ t("workspace.agentMemoryOthersUnavailable") }}
            <span class="sr-only">{{ agentPrincipalId }}</span>
        </div>
    </div>
</template>
