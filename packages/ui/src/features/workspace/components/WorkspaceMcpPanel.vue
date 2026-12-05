<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { Switch } from "../../../components/ui/switch";
import { api } from "../../../composables/api";
import { logger } from "../../../lib/logger";
import { resourcePath } from "../../../lib/settingsIa";
import {
    fetchWorkspaceMcpDisabled,
    fetchWorkspaceMcpEffective,
    saveWorkspaceMcpDisabled,
    type WorkspaceMcpTool,
} from "../../../services/workspaceMcp";
import McpBudgetPanel from "../../resources/mcp/McpBudgetPanel.vue";

/**
 * task-1505 / tool-and-mcp-design §7：工作区「工具」页里的 MCP 开关列表。
 *
 * <p>实例注册表是 MCP 的唯一注册点，工作区默认全继承；本面板**只维护关闭清单**：
 * 不提供新建 / 编辑 / 删除入口，也不展示凭据引用与出口地址（`mcp-effective` 本就不返回）。
 * 注册与地址管理在实例资源区的「工具 → MCP」。</p>
 *
 * <p>写失败按**逐行回滚**处理：先把开关切成目标态，PUT 失败后只把这一行恢复并给行内提示，
 * 不整表刷新 —— 用户其它行的操作与滚动位置都保留。</p>
 */
const props = withDefaults(
    defineProps<{
        workspaceId: string;
        readonly?: boolean;
        /** 关闭清单的写权限（工作区 owner / `workspace:admin` 能力位）；CP 仍是权威。 */
        canManage?: boolean;
    }>(),
    { readonly: false, canManage: false },
);

const { t, te } = useI18n();
const router = useRouter();

interface Row extends WorkspaceMcpTool {
    pending: boolean;
    error: string;
}

interface McpHostLane {
    lane: "host" | "mxc" | "docker-frozen" | "unsupported";
    hostProcess: boolean;
    entersMxcSandbox: boolean;
    pathScopeAdvisoryOnly: boolean;
    available: boolean;
    reason?: string | null;
}

interface McpCapabilityStatus {
    executionMode?: "docker" | "windows-mxc" | "windows-host";
    hostLane?: McpHostLane;
}

type McpCapabilityLane = "host" | "mxc" | "docker-frozen" | "unknown";

const rows = ref<Row[]>([]);
const loading = ref(true);
const loadError = ref("");
const capability = ref<McpCapabilityStatus | null>(null);
/** `null` = 关闭清单尚未读成功；此时禁止写，避免 PUT 覆盖掉没读到的条目。 */
const disabledNames = ref<Set<string> | null>(null);
const settingsError = ref("");

const writable = computed(() => !props.readonly && props.canManage);
const canToggle = computed(() => writable.value && disabledNames.value !== null);
const readOnlyReason = computed(() => {
    if (writable.value && settingsError.value) {
        return t("workspace.mcpWorkspaceSettingsFailed");
    }
    if (props.readonly) return t("workspace.mcpWorkspaceReadonly");
    return t("workspace.mcpWorkspaceOwnerOnly");
});
const capabilityLane = computed<McpCapabilityLane>(() => {
    const lane = capability.value?.hostLane?.lane;
    if (lane === "docker-frozen" || capability.value?.executionMode === "docker") {
        return "docker-frozen";
    }
    if (lane === "host" || capability.value?.executionMode === "windows-host") return "host";
    if (lane === "mxc" || capability.value?.executionMode === "windows-mxc") return "mxc";
    return "unknown";
});
const capabilityLines = computed<string[]>(() => {
    switch (capabilityLane.value) {
        case "docker-frozen":
            return [
                t("workspace.mcpCapabilityDockerFrozen"),
                t("workspace.mcpCapabilityDockerNoFallback"),
            ];
        case "host":
            return [
                t("workspace.mcpCapabilityHostProcess"),
                t("workspace.mcpCapabilityHostAdvisory"),
            ];
        case "mxc":
            return [
                t("workspace.mcpCapabilityMxcHostProcess"),
                t("workspace.mcpCapabilityMxcBoundary"),
            ];
        default:
            return [t("workspace.mcpCapabilityUnknown")];
    }
});

function transportLabel(value: string): string {
    const normalized = value.replace(/[^a-z]/gi, "").toLowerCase();
    const key = `settings.instanceResources.mcp.transport${normalized.replace(/^./, (char) =>
        char.toUpperCase(),
    )}`;
    return normalized.length > 0 && te(key) ? t(key) : value;
}

function toRows(tools: WorkspaceMcpTool[], disabled: Set<string>): Row[] {
    const next: Row[] = tools.map((tool) => ({
        ...tool,
        enabled: tool.enabled && !disabled.has(tool.name),
        pending: false,
        error: "",
    }));
    // CP 的 effective 只返回「已启用且未关闭」⇒ 已关闭的名字要补行，否则 owner 无法重新打开。
    const known = new Set(next.map((row) => row.name));
    for (const name of disabled) {
        if (known.has(name)) continue;
        next.push({
            name,
            transport: "",
            providerLabel: "",
            enabled: false,
            pending: false,
            error: "",
        });
    }
    return next.sort((left, right) => left.name.localeCompare(right.name));
}

async function load(): Promise<void> {
    loading.value = true;
    loadError.value = "";
    settingsError.value = "";
    capability.value = null;
    try {
        const [toolsResult, capabilityResult] = await Promise.allSettled([
            fetchWorkspaceMcpEffective(props.workspaceId),
            api.getMcpServerStatus(props.workspaceId),
        ]);
        if (toolsResult.status === "rejected") throw toolsResult.reason;
        const tools = toolsResult.value;
        if (capabilityResult.status === "fulfilled") {
            capability.value = capabilityResult.value as McpCapabilityStatus;
        }
        let disabled = new Set<string>();
        if (writable.value) {
            try {
                disabled = new Set(await fetchWorkspaceMcpDisabled(props.workspaceId));
                disabledNames.value = disabled;
            } catch (cause) {
                // 读不到关闭清单就不允许写：整体 PUT 会把没读到的条目重新打开。
                disabledNames.value = null;
                settingsError.value = t("workspace.mcpWorkspaceSettingsFailed");
                logger.warn("Failed to read workspace MCP disabled list", cause);
            }
        }
        rows.value = toRows(tools, disabled);
    } catch (cause) {
        loadError.value = t("workspace.mcpWorkspaceLoadFailed");
        rows.value = [];
        logger.warn("Failed to load effective workspace MCP tools", cause);
    } finally {
        loading.value = false;
    }
}

let writeChain: Promise<void> = Promise.resolve();

/**
 * 逐行开关：先落目标态，PUT 失败只回滚这一行。写请求串行 —— 每次 PUT 都是整体关闭清单，
 * 并发发送会让后到的旧快照覆盖新状态。
 */
async function toggleRow(row: Row, next: boolean): Promise<void> {
    if (!canToggle.value || row.pending) return;
    const previous = row.enabled;
    row.enabled = next;
    row.pending = true;
    row.error = "";
    // 前一笔异常不能卡死队列：吞掉上一环的 rejection，本笔自己把失败处理成行内回滚。
    writeChain = writeChain
        .catch(() => undefined)
        .then(async () => {
            const disabled = rows.value.filter((item) => !item.enabled).map((item) => item.name);
            try {
                await saveWorkspaceMcpDisabled(props.workspaceId, disabled);
                disabledNames.value = new Set(disabled);
            } catch (cause) {
                if (row.enabled === next) row.enabled = previous;
                row.error = t("workspace.mcpWorkspaceToggleFailed");
                logger.warn(`Failed to update workspace MCP switch for ${row.name}`, cause);
            } finally {
                row.pending = false;
            }
        });
    await writeChain;
}

function goToInstanceMcp(): void {
    void router.push({ path: resourcePath("mcp"), query: { layer: "INSTANCE" } });
}

onMounted(load);
watch(() => props.workspaceId, load);
</script>

<template>
    <div class="border rounded-lg mb-2 overflow-hidden" data-testid="workspace-mcp-panel">
        <div class="flex items-start justify-between gap-3 px-4 py-3 bg-muted/30">
            <div class="min-w-0">
                <div class="text-sm font-medium">{{ t("settings.domainMcp") }}</div>
                <p class="mt-0.5 text-xs text-muted-foreground">
                    {{ t("workspace.mcpWorkspaceSubtitle") }}
                </p>
            </div>
            <button
                v-if="loadError"
                type="button"
                class="shrink-0 rounded px-2 py-1 text-xs text-muted-foreground transition-colors hover:bg-accent hover:text-foreground"
                @click="load"
            >
                {{ t("common.retry") }}
            </button>
        </div>

        <div
            class="border-t px-4 py-3 text-xs"
            data-testid="workspace-mcp-capability"
            :data-lane="capabilityLane"
        >
            <p class="font-medium">{{ t("workspace.mcpCapabilityTitle") }}</p>
            <ul class="mt-1 space-y-1 text-muted-foreground">
                <li
                    v-for="(line, index) in capabilityLines"
                    :key="`${capabilityLane}-${index}`"
                    data-testid="workspace-mcp-capability-line"
                >
                    {{ line }}
                </li>
            </ul>
        </div>

        <div class="px-4 pb-3">
            <p v-if="loading" class="py-2 text-xs text-muted-foreground">
                {{ t("common.loading") }}
            </p>

            <p v-else-if="loadError" role="alert" class="py-2 text-xs text-destructive">
                {{ loadError }}
            </p>

            <div v-else-if="rows.length === 0" data-testid="workspace-mcp-empty" class="py-3">
                <p class="text-sm font-medium">{{ t("workspace.mcpWorkspaceEmptyTitle") }}</p>
                <p class="mt-1 text-xs text-muted-foreground">
                    {{ t("workspace.mcpWorkspaceEmptyHint") }}
                    <button
                        type="button"
                        class="text-primary underline-offset-2 hover:underline"
                        @click="goToInstanceMcp"
                    >
                        {{ t("workspace.mcpWorkspaceEmptyAction") }}
                    </button>
                </p>
            </div>

            <ul v-else class="divide-y divide-border">
                <li
                    v-for="row in rows"
                    :key="row.name"
                    data-testid="workspace-mcp-row"
                    :data-name="row.name"
                    class="flex flex-wrap items-center gap-x-3 gap-y-1 py-2"
                >
                    <span class="min-w-0 truncate text-sm font-medium" :title="row.name">
                        {{ row.name }}
                    </span>
                    <span
                        v-if="row.transport"
                        class="rounded border px-1.5 py-px text-xs text-muted-foreground"
                    >
                        {{ transportLabel(row.transport) }}
                    </span>
                    <!--
                        CP MVP 的 `label` 目前回落到服务名；同名时不再重复渲染第二遍。
                    -->
                    <span
                        v-if="row.providerLabel && row.providerLabel !== row.name"
                        class="truncate text-xs text-muted-foreground"
                    >
                        {{ row.providerLabel }}
                    </span>
                    <span
                        class="text-xs"
                        :class="row.enabled ? 'text-foreground' : 'text-muted-foreground'"
                    >
                        {{
                            row.enabled
                                ? t("workspace.mcpWorkspaceEnabled")
                                : t("workspace.mcpWorkspaceDisabled")
                        }}
                    </span>
                    <Switch
                        v-if="canToggle"
                        class="ml-auto"
                        :model-value="row.enabled"
                        :disabled="row.pending"
                        :aria-label="
                            row.enabled
                                ? t('workspace.mcpWorkspaceDisable', { name: row.name })
                                : t('workspace.mcpWorkspaceEnable', { name: row.name })
                        "
                        @update:model-value="(next: boolean) => toggleRow(row, next)"
                    />
                    <p v-if="row.error" class="w-full text-xs text-destructive">
                        {{ row.error }}
                    </p>
                </li>
            </ul>

            <p
                v-if="!canToggle && rows.length > 0"
                data-testid="workspace-mcp-readonly-reason"
                class="mt-1 text-xs text-muted-foreground"
            >
                {{ readOnlyReason }}
            </p>
        </div>
    </div>
    <McpBudgetPanel
        v-if="workspaceId"
        layer="workspace"
        :workspace-id="workspaceId"
        :workspace-admin="writable"
        :server-names="rows.map((row) => row.name)"
    />
</template>
