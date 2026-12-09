<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { toast } from "vue-sonner";
import { BookOpen, Globe2, KeyRound, Plus, RefreshCw, ShieldAlert, Terminal } from "@lucide/vue";
import Loader2 from "@/components/MotionStateIcon.vue";
import { DisclosureChevron } from "@/components/ui/disclosure";

import { ApiError, request } from "../../composables/api";
import { formatFileSize } from "../../lib/fileSize";
import { logger } from "../../lib/logger";
import type { InstanceMcpServer } from "../../services/instanceResources";
import { Badge } from "../ui/badge";
import { Button } from "../ui/button";
import { Card, CardContent } from "../ui/card";
import { Skeleton } from "../ui/skeleton";
import { Switch } from "../ui/switch";
import {
    AlertDialog,
    AlertDialogCancel,
    AlertDialogContent,
    AlertDialogDescription,
    AlertDialogFooter,
    AlertDialogHeader,
    AlertDialogTitle,
} from "../ui/alert-dialog";
import SettingsErrorSurface from "./SettingsErrorSurface.vue";

/**
 * task-1677: curated MCP recommendations.
 *
 * <p>The backend catalog is metadata; one-click add creates an instance registry row. Runtime
 * requirements are owned by the parent panel's 1678 status/install controls; this section only
 * exposes the existing install action and does not load or install Node itself.</p>
 */

interface CatalogRuntime {
    kind: string;
    minVersion: string | null;
}

interface CatalogBrowser {
    kind: string;
    channel: string;
    download: boolean;
}

interface CatalogCredential {
    required: boolean;
    kind: string;
    fields: string[];
}

interface CatalogEntry {
    id: string;
    name: string;
    category: string;
    description: string;
    transport: string;
    url: string | null;
    command: string | null;
    args: string[] | null;
    runtime: CatalogRuntime | null;
    browser?: CatalogBrowser | null;
    installSizeBytes: number | null;
    credential: CatalogCredential | null;
    risk: "low" | "medium" | "high";
    sideEffect: "read" | "write" | "browser" | "database";
    defaultEnabled: boolean;
    toolAllowlist: string[] | null;
    homepage: string | null;
    license: string | null;
    versionLabel: string | null;
    availability: "ready" | "runtime_required" | "oauth_required" | "phase2";
    notes: string | null;
}

interface CatalogPayload {
    version: number;
    updatedAt: string;
    entries: CatalogEntry[];
    count: number;
}

interface CatalogAddResult {
    server?: {
        enabled?: boolean;
    };
}

const props = withDefaults(
    defineProps<{
        servers: InstanceMcpServer[];
        runtimeInstalled?: boolean;
        runtimeVersion?: string | null;
        runtimeInstalledBytes?: number;
        runtimeBusy?: boolean;
        runtimeInstallAction?: boolean;
        /** Onboarding: group, summarise and collapse instead of a flat text wall. */
        compact?: boolean;
    }>(),
    {
        runtimeInstalled: false,
        runtimeVersion: null,
        runtimeInstalledBytes: 0,
        runtimeBusy: false,
        runtimeInstallAction: false,
        compact: false,
    },
);
const emit = defineEmits<{
    added: [];
    installRuntime: [entryId: string, defaultEnabled: boolean];
}>();

const { t } = useI18n();

const entries = ref<CatalogEntry[]>([]);
const loading = ref(false);
const loadCause = ref<unknown>(null);
const confirming = ref<CatalogEntry | null>(null);
const enabledOnAdd = ref(false);
const submitting = ref(false);
const addError = ref<string | null>(null);
const locallyAddedIds = ref<Set<string>>(new Set());
/**
 * task-1741: the add endpoint only proves startup when it actually started a server
 * (`playwright` + enabled). The UI must not turn "added" into a claimed tools/list
 * verification; `verifiedIds` is populated only after the backend accepted that enabled add.
 */
const startupVerifiedIds = ref<Set<string>>(new Set());
const collapsedGroups = ref<Set<string>>(new Set());
const manuallyExpandedGroups = ref<Set<string>>(new Set());

interface CatalogGroup {
    id: string;
    label: string;
    entries: CatalogEntry[];
}

const groups = computed<CatalogGroup[]>(() => {
    const byCategory = new Map<string, CatalogEntry[]>();
    for (const entry of entries.value) {
        const key = entry.category?.trim() || "Other";
        const bucket = byCategory.get(key);
        if (bucket) bucket.push(entry);
        else byCategory.set(key, [entry]);
    }
    return [...byCategory.entries()]
        .sort(([left], [right]) => left.localeCompare(right))
        .map(([id, items]) => ({ id, label: id, entries: items }));
});

/** P1-10: runtime install is one blocking concern, not a per-card primary action. */
const runtimeBlocked = computed(
    () => !props.runtimeInstalled && entries.value.some((entry) => needsRuntime(entry)),
);

/** The single entry the runtime banner points at; adding after install still stays per-entry. */
const runtimeBlockedEntry = computed(
    () => entries.value.find((entry) => entry.runtime && needsRuntime(entry)) ?? null,
);

function requestRuntimeBlockedInstall(): void {
    const entry = runtimeBlockedEntry.value;
    if (!entry || props.runtimeBusy) return;
    emit("installRuntime", entry.id, entry.defaultEnabled ?? false);
}

function requestEntryRuntimeInstall(entry: CatalogEntry): void {
    if (!props.runtimeInstallAction || props.runtimeBusy) return;
    emit("installRuntime", entry.id, entry.defaultEnabled ?? false);
}

/** Compact mode keeps runtime/default groups open and collapses the rest into summaries. */
function groupExpanded(group: CatalogGroup): boolean {
    if (!props.compact) return true;
    if (collapsedGroups.value.has(group.id)) return false;
    return (
        manuallyExpandedGroups.value.has(group.id) ||
        group.entries.some((entry) => entry.runtime || entry.defaultEnabled)
    );
}

function toggleGroup(group: CatalogGroup): void {
    const next = new Set(collapsedGroups.value);
    const expandedNext = new Set(manuallyExpandedGroups.value);
    if (groupExpanded(group)) {
        next.add(group.id);
        expandedNext.delete(group.id);
    } else {
        next.delete(group.id);
        expandedNext.add(group.id);
    }
    collapsedGroups.value = next;
    manuallyExpandedGroups.value = expandedNext;
}

const addedIds = computed(() => {
    const ids = new Set<string>();
    for (const id of locallyAddedIds.value) ids.add(id);
    for (const server of props.servers) {
        if (server.catalogId) ids.add(server.catalogId);
    }
    return ids;
});

function isAdded(entry: CatalogEntry): boolean {
    return addedIds.value.has(entry.id);
}

function needsRuntime(entry: CatalogEntry): boolean {
    return Boolean(entry.runtime) && !props.runtimeInstalled;
}

function browserLabel(browser: CatalogBrowser): string {
    const channel =
        browser.channel === "msedge"
            ? "Edge"
            : browser.channel === "chrome"
              ? "Chrome"
              : browser.channel;
    return `${sideEffectLabel("browser")} · ${channel} (${browser.kind})`;
}

function canAdd(entry: CatalogEntry): boolean {
    return (
        (entry.availability === "ready" ||
            entry.availability === "oauth_required" ||
            (entry.availability === "runtime_required" && props.runtimeInstalled)) &&
        !needsRuntime(entry) &&
        !isAdded(entry)
    );
}

function availabilityLabel(entry: CatalogEntry): string {
    if (entry.availability === "runtime_required") {
        return t("settings.mcpCatalog.unavailableRuntime");
    }
    if (entry.availability === "oauth_required") {
        return t("settings.mcpCatalog.unavailableOAuth");
    }
    if (entry.availability === "phase2") {
        return t("settings.mcpCatalog.unavailablePhase2");
    }
    return "";
}

function riskLabel(risk: CatalogEntry["risk"]): string {
    if (risk === "high") return t("settings.mcpCatalog.riskHigh");
    if (risk === "medium") return t("settings.mcpCatalog.riskMedium");
    return t("settings.mcpCatalog.riskLow");
}

function riskVariant(
    risk: CatalogEntry["risk"],
): "default" | "secondary" | "destructive" | "outline" {
    if (risk === "high") return "destructive";
    if (risk === "medium") return "outline";
    return "secondary";
}

function sideEffectLabel(effect: CatalogEntry["sideEffect"]): string {
    if (effect === "write") return t("settings.mcpCatalog.sideEffectWrite");
    if (effect === "browser") return t("settings.mcpCatalog.sideEffectBrowser");
    if (effect === "database") return t("settings.mcpCatalog.sideEffectDatabase");
    return t("settings.mcpCatalog.sideEffectRead");
}

function transportLabel(transport: string): string {
    if (transport === "sse") return "SSE";
    if (transport === "stdio") return "stdio";
    return "HTTP";
}

function credentialLabel(entry: CatalogEntry): string {
    if (!entry.credential?.required) {
        return t("settings.mcpCatalog.credentialNone");
    }
    return t("settings.mcpCatalog.credentialRequired", {
        kind: entry.credential.kind,
    });
}

function toolsLabel(entry: CatalogEntry): string {
    if (!entry.toolAllowlist || entry.toolAllowlist.length === 0) {
        return t("settings.mcpCatalog.toolsAll");
    }
    return entry.toolAllowlist.join(", ");
}

async function load(): Promise<void> {
    loading.value = true;
    loadCause.value = null;
    try {
        const payload = await request<CatalogPayload>("/instance/mcp/catalog");
        entries.value = Array.isArray(payload.entries) ? payload.entries : [];
    } catch (cause) {
        loadCause.value = cause;
        entries.value = [];
        logger.warn("Failed to load the MCP catalog", cause);
    } finally {
        loading.value = false;
    }
}

function openConfirm(entry: CatalogEntry): void {
    if (!canAdd(entry)) return;
    confirming.value = entry;
    enabledOnAdd.value = entry.defaultEnabled && !entry.credential?.required;
    addError.value = null;
}

function closeConfirm(open: boolean): void {
    if (!open && !submitting.value) {
        confirming.value = null;
        addError.value = null;
    }
}

async function performAdd(entry: CatalogEntry, enabled: boolean): Promise<boolean> {
    if (submitting.value) return false;
    submitting.value = true;
    addError.value = null;
    try {
        const result = await request<CatalogAddResult>(
            `/instance/mcp/catalog/${encodeURIComponent(entry.id)}/add`,
            {
                method: "POST",
                body: JSON.stringify({ enabled }),
            },
        );
        toast.success(t("settings.mcpCatalog.addedToast", { name: entry.name }));
        locallyAddedIds.value = new Set([...locallyAddedIds.value, entry.id]);
        if (entry.id === "playwright" && result.server?.enabled === true) {
            startupVerifiedIds.value = new Set([...startupVerifiedIds.value, entry.id]);
        }
        emit("added");
        return true;
    } catch (cause) {
        addError.value =
            cause instanceof ApiError
                ? cause.problem.detail || cause.message
                : t("settings.instanceResources.actionFailed");
        logger.warn("Failed to add an MCP catalog entry", cause);
        return false;
    } finally {
        submitting.value = false;
    }
}

async function confirmAdd(): Promise<void> {
    const entry = confirming.value;
    if (!entry) return;
    if (await performAdd(entry, enabledOnAdd.value)) confirming.value = null;
}

async function addAfterRuntime(entryId: string, enabled?: boolean): Promise<boolean> {
    const entry = entries.value.find((item) => item.id === entryId);
    if (!entry || !canAdd(entry)) {
        return false;
    }
    return performAdd(entry, enabled ?? (entry.defaultEnabled && !entry.credential?.required));
}

defineExpose({
    addAfterRuntime,
});

onMounted(() => {
    void load();
});
</script>

<template>
    <section
        data-testid="instance-mcp-catalog"
        :class="compact ? 'min-h-0 flex-1 overflow-y-auto overscroll-contain' : 'space-y-3'"
    >
        <div
            data-testid="instance-mcp-catalog-heading"
            class="flex shrink-0 flex-wrap items-center justify-between gap-2"
            :class="compact ? 'sticky top-0 z-10 bg-background' : ''"
        >
            <div class="min-w-0">
                <h3 class="text-sm font-medium">
                    {{ t("settings.mcpCatalog.title") }}
                </h3>
                <p class="mt-1 text-xs leading-5 text-muted-foreground">
                    {{ t("settings.mcpCatalog.subtitle") }}
                </p>
            </div>
            <Button
                variant="ghost"
                size="sm"
                data-testid="instance-mcp-catalog-refresh"
                @click="load"
            >
                <RefreshCw class="size-3.5" aria-hidden="true" />
                {{ t("settings.mcpCatalog.refresh") }}
            </Button>
        </div>

        <SettingsErrorSurface :cause="loadCause" :retry="load" />
        <p v-if="addError && !confirming" role="alert" class="text-xs text-destructive">
            {{ addError }}
        </p>
        <div
            v-if="startupVerifiedIds.size > 0"
            role="status"
            class="rounded-md border border-border bg-muted/30 px-3 py-2 text-xs text-muted-foreground"
            data-testid="instance-mcp-catalog-startup-summary"
        >
            <p class="font-medium text-foreground">
                {{ t("settings.mcpCatalog.startupRegistered") }}
            </p>
            <ul>
                <li>{{ t("settings.mcpCatalog.startupRuntime") }}</li>
                <li>{{ t("settings.mcpCatalog.startupVerified") }}</li>
                <li>{{ t("settings.mcpCatalog.startupEnabled") }}</li>
            </ul>
        </div>

        <div
            v-if="loading"
            data-testid="instance-mcp-catalog-loading"
            class="grid gap-3 md:grid-cols-2"
        >
            <Skeleton v-for="row in 4" :key="row" class="h-36 w-full rounded-md" />
        </div>

        <p
            v-else-if="!entries.length && !loadCause"
            data-testid="instance-mcp-catalog-empty"
            class="rounded-md border border-dashed border-border px-3 py-6 text-center text-xs text-muted-foreground"
        >
            {{ t("settings.mcpCatalog.emptyTitle") }} ·
            {{ t("settings.mcpCatalog.emptyBody") }}
        </p>

        <div v-else class="space-y-3">
            <div
                v-if="runtimeBlocked"
                data-testid="instance-mcp-catalog-runtime-blocker"
                role="status"
                class="flex flex-wrap items-center justify-between gap-3 rounded-md border border-amber-500/40 bg-amber-500/10 px-3 py-2 text-xs"
            >
                <div class="min-w-0">
                    <p class="font-medium text-foreground">
                        {{ t("settings.mcpCatalog.runtime") }}: Node.js
                    </p>
                    <p class="mt-0.5 text-muted-foreground">
                        {{ t("settings.mcpCatalog.runtimeBlockerHint") }}
                    </p>
                </div>
                <Button
                    v-if="runtimeInstallAction"
                    size="sm"
                    :disabled="runtimeBusy"
                    data-testid="instance-mcp-catalog-runtime-blocker-install"
                    :data-install-runtime-entry="runtimeBlockedEntry?.id"
                    :aria-label="`${t('settings.mcpCatalog.add')} Node.js`"
                    @click="requestRuntimeBlockedInstall"
                >
                    <Loader2 v-if="runtimeBusy" class="size-3.5" aria-hidden="true" />
                    <Plus v-else class="size-3.5" aria-hidden="true" />
                    {{ t("settings.mcpCatalog.add") }} Node.js
                </Button>
                <span
                    v-else
                    class="text-xs text-muted-foreground"
                    data-testid="instance-mcp-catalog-runtime-blocker-status"
                >
                    Node.js · {{ t("settings.mcpCatalog.unavailableRuntime") }}
                </span>
            </div>
            <section
                v-for="group in groups"
                :key="group.id"
                :data-testid="`instance-mcp-catalog-group-${group.id}`"
                class="rounded-md border border-border"
            >
                <button
                    v-if="compact"
                    type="button"
                    class="flex w-full items-center gap-2 px-3 py-2 text-left"
                    :aria-expanded="groupExpanded(group)"
                    :data-testid="`instance-mcp-catalog-group-toggle-${group.id}`"
                    @click="toggleGroup(group)"
                >
                    <DisclosureChevron :expanded="groupExpanded(group)" />
                    <span class="text-sm font-medium">{{ group.label }}</span>
                    <span class="ml-auto text-xs text-muted-foreground">
                        {{ group.entries.length }}
                    </span>
                </button>
                <div v-else class="flex items-center gap-2 border-b px-3 py-2">
                    <span class="text-sm font-medium">{{ group.label }}</span>
                    <span class="ml-auto text-xs text-muted-foreground">
                        {{ group.entries.length }}
                    </span>
                </div>
                <!-- Compact onboarding must keep the default-enabled runtime entry discoverable,
                     even when the Browser group is collapsed. -->
                <div v-if="groupExpanded(group)" class="grid gap-3 p-3 md:grid-cols-2">
                    <Card
                        v-for="entry in group.entries"
                        :key="entry.id"
                        :data-testid="`instance-mcp-catalog-entry-${entry.id}`"
                        class="min-w-0"
                    >
                        <CardContent class="flex h-full flex-col gap-2 pt-4">
                            <div class="flex items-start justify-between gap-2">
                                <div class="min-w-0">
                                    <div class="flex flex-wrap items-center gap-1.5">
                                        <span class="truncate text-sm font-medium">{{
                                            entry.name
                                        }}</span>
                                        <Badge variant="outline" class="font-normal">
                                            {{ entry.category }}
                                        </Badge>
                                        <Badge
                                            :variant="riskVariant(entry.risk)"
                                            class="font-normal"
                                        >
                                            {{ riskLabel(entry.risk) }}
                                        </Badge>
                                    </div>
                                    <p
                                        class="mt-1 line-clamp-2 text-xs leading-5 text-muted-foreground"
                                    >
                                        {{ entry.description }}
                                    </p>
                                </div>
                                <BookOpen
                                    class="size-4 shrink-0 text-muted-foreground"
                                    aria-hidden="true"
                                />
                            </div>

                            <div
                                class="flex flex-wrap items-center gap-2 text-xs text-muted-foreground"
                            >
                                <span class="inline-flex items-center gap-1">
                                    <Globe2 class="size-3.5" aria-hidden="true" />
                                    {{ transportLabel(entry.transport) }}
                                </span>
                                <span class="inline-flex items-center gap-1">
                                    <ShieldAlert class="size-3.5" aria-hidden="true" />
                                    {{ sideEffectLabel(entry.sideEffect) }}
                                </span>
                                <span v-if="entry.runtime" class="inline-flex items-center gap-1">
                                    <Terminal class="size-3.5" aria-hidden="true" />
                                    {{
                                        runtimeVersion
                                            ? `Node ${runtimeVersion}`
                                            : t("settings.mcpCatalog.runtimeNode", {
                                                  version: entry.runtime.minVersion || "?",
                                              })
                                    }}
                                    <span v-if="entry.installSizeBytes">
                                        · {{ formatFileSize(entry.installSizeBytes) }}
                                    </span>
                                    <span v-if="runtimeInstalled && runtimeInstalledBytes">
                                        · {{ formatFileSize(runtimeInstalledBytes) }}
                                    </span>
                                </span>
                                <span v-if="entry.browser" class="inline-flex items-center gap-1">
                                    <Globe2 class="size-3.5" aria-hidden="true" />
                                    {{ browserLabel(entry.browser) }}
                                </span>
                                <span class="inline-flex items-center gap-1">
                                    <KeyRound class="size-3.5" aria-hidden="true" />
                                    {{ credentialLabel(entry) }}
                                </span>
                            </div>

                            <p v-if="entry.browser" class="text-xs text-muted-foreground">
                                {{ t("settings.mcpCatalog.browserPrerequisite") }}
                            </p>
                            <ul
                                v-if="startupVerifiedIds.has(entry.id)"
                                role="status"
                                class="text-xs text-muted-foreground"
                            >
                                <li>{{ t("settings.mcpCatalog.startupRegistered") }}</li>
                                <li>{{ t("settings.mcpCatalog.startupRuntime") }}</li>
                                <li>{{ t("settings.mcpCatalog.startupVerified") }}</li>
                                <li>{{ t("settings.mcpCatalog.startupEnabled") }}</li>
                            </ul>

                            <div
                                class="mt-auto flex flex-wrap items-center justify-between gap-2 pt-1"
                            >
                                <span class="text-xs text-muted-foreground">
                                    {{ t("settings.mcpCatalog.toolAllowlist") }}:
                                    {{ toolsLabel(entry) }}
                                </span>
                                <div class="flex items-center gap-2">
                                    <template v-if="needsRuntime(entry)">
                                        <Badge variant="outline" class="font-normal">
                                            {{ availabilityLabel(entry) }}
                                        </Badge>
                                        <Button
                                            v-if="runtimeInstallAction"
                                            size="sm"
                                            :disabled="runtimeBusy"
                                            :data-testid="`instance-mcp-catalog-install-runtime-${entry.id}`"
                                            @click="requestEntryRuntimeInstall(entry)"
                                        >
                                            <Plus class="size-3.5" aria-hidden="true" />
                                            {{ t("settings.mcpCatalog.add") }} Node.js
                                        </Button>
                                    </template>
                                    <template v-else>
                                        <Badge
                                            v-if="
                                                entry.availability !== 'ready' &&
                                                entry.availability !== 'runtime_required'
                                            "
                                            variant="outline"
                                            class="font-normal"
                                        >
                                            {{ availabilityLabel(entry) }}
                                        </Badge>
                                        <Badge
                                            v-else-if="isAdded(entry)"
                                            variant="secondary"
                                            class="font-normal"
                                        >
                                            {{ t("settings.mcpCatalog.added") }}
                                        </Badge>
                                        <Button
                                            size="sm"
                                            :disabled="!canAdd(entry)"
                                            :data-testid="`instance-mcp-catalog-add-${entry.id}`"
                                            @click="openConfirm(entry)"
                                        >
                                            <Plus class="size-3.5" aria-hidden="true" />
                                            {{ t("settings.mcpCatalog.add") }}
                                        </Button>
                                    </template>
                                </div>
                            </div>
                        </CardContent>
                    </Card>
                </div>
            </section>
        </div>

        <AlertDialog :open="Boolean(confirming)" @update:open="closeConfirm">
            <AlertDialogContent v-if="confirming" data-testid="instance-mcp-catalog-confirm">
                <AlertDialogHeader>
                    <AlertDialogTitle>
                        {{
                            t("settings.mcpCatalog.confirmTitle", {
                                name: confirming.name,
                            })
                        }}
                    </AlertDialogTitle>
                    <AlertDialogDescription>
                        {{ t("settings.mcpCatalog.confirmBody") }}
                    </AlertDialogDescription>
                </AlertDialogHeader>
                <dl class="grid grid-cols-[8rem_1fr] gap-x-3 gap-y-1.5 text-xs">
                    <dt class="text-muted-foreground">
                        {{ t("settings.mcpCatalog.risk") }}
                    </dt>
                    <dd>
                        {{ riskLabel(confirming.risk) }} ·
                        {{ sideEffectLabel(confirming.sideEffect) }}
                    </dd>
                    <dt class="text-muted-foreground">
                        {{ t("settings.mcpCatalog.transport") }}
                    </dt>
                    <dd class="break-all font-mono">
                        {{ transportLabel(confirming.transport) }}
                        <span v-if="confirming.url"> · {{ confirming.url }}</span>
                        <span v-else-if="confirming.command">
                            · {{ confirming.command }}
                            {{ (confirming.args ?? []).join(" ") }}
                        </span>
                    </dd>
                    <dt class="text-muted-foreground">
                        {{ t("settings.mcpCatalog.runtime") }}
                    </dt>
                    <dd>
                        {{
                            confirming.runtime
                                ? `${confirming.runtime.kind} ${
                                      confirming.runtime.minVersion ?? ""
                                  }`.trim()
                                : "—"
                        }}
                    </dd>
                    <dt class="text-muted-foreground">
                        {{ t("settings.mcpCatalog.credential") }}
                    </dt>
                    <dd>{{ credentialLabel(confirming) }}</dd>
                    <dt class="text-muted-foreground">
                        {{ t("settings.mcpCatalog.toolAllowlist") }}
                    </dt>
                    <dd class="break-words">{{ toolsLabel(confirming) }}</dd>
                    <dt class="text-muted-foreground">
                        {{ t("settings.mcpCatalog.version") }}
                    </dt>
                    <dd>{{ confirming.versionLabel ?? "—" }}</dd>
                    <dt v-if="confirming.notes" class="text-muted-foreground">
                        {{ t("settings.mcpCatalog.notes") }}
                    </dt>
                    <dd v-if="confirming.notes" class="text-muted-foreground">
                        {{ confirming.notes }}
                    </dd>
                </dl>
                <div class="flex items-center gap-2">
                    <Switch
                        id="instance-mcp-catalog-enable"
                        v-model="enabledOnAdd"
                        :disabled="Boolean(confirming.credential?.required)"
                        data-testid="instance-mcp-catalog-enable"
                    />
                    <label for="instance-mcp-catalog-enable" class="text-xs">
                        {{ t("settings.mcpCatalog.enableOnAdd") }}
                    </label>
                </div>
                <p class="text-xs text-muted-foreground">
                    {{ t("settings.mcpCatalog.enableHint") }}
                </p>
                <p
                    v-if="addError"
                    data-testid="instance-mcp-catalog-error"
                    class="rounded-md border border-destructive/30 bg-background px-3 py-2 text-xs text-destructive"
                >
                    {{ addError }}
                </p>
                <AlertDialogFooter>
                    <AlertDialogCancel :disabled="submitting">
                        {{ t("settings.mcpCatalog.cancel") }}
                    </AlertDialogCancel>
                    <Button
                        :disabled="submitting"
                        data-testid="instance-mcp-catalog-confirm-add"
                        @click="confirmAdd"
                    >
                        {{ t("settings.mcpCatalog.confirmAdd") }}
                    </Button>
                </AlertDialogFooter>
            </AlertDialogContent>
        </AlertDialog>
    </section>
</template>
