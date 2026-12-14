<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { useRoute } from "vue-router";
import { ArrowLeft, ChevronRight, SlidersHorizontal, Wrench } from "@lucide/vue";
import { toast } from "vue-sonner";

import { presentCauseError } from "../../lib/errorMessages";
import { useAuthStore } from "../../stores/auth";
import { Badge, StatusBadge } from "../../components/ui/badge";
import { Button } from "../../components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "../../components/ui/card";
import SettingsErrorSurface from "../../components/settings/SettingsErrorSurface.vue";
import MotionStateIcon from "../../components/MotionStateIcon.vue";
import ToolDescriptorHeader from "./ToolDescriptorHeader.vue";
import ToolDescriptorParameterRow from "./ToolDescriptorParameterRow.vue";
import { useToolDescriptorPresentation } from "./toolDescriptorPresentation";
import { groupToolsByNamespace } from "../../services/toolCatalog";
import {
    listSessionToolDescriptors,
    listToolDescriptors,
    listWorkspaceToolDescriptors,
    parameterProperties,
    putInstanceTool,
    putSessionTool,
    putWorkspaceTool,
    type ToolBound,
    type ToolDescriptorView,
    type ToolLayer,
    type ToolScope,
    type ToolWriteRequest,
} from "../../services/toolDescriptors";

/**
 * Schema-driven tool detail surface.
 *
 * <p>The list and detail use the same descriptor contract. The page is a shared component for
 * instance, workspace, and session scope; it never hard-codes parameter names. Instance may set
 * defaults and hard bounds; workspace may only narrow bounds; session writes actual values only.
 * `ToolFacesView` remains the separate classification/approval-shape surface.</p>
 */
const props = withDefaults(
    defineProps<{
        workspaceId?: string;
        sessionId?: string;
        /** Resource-host mode: the surrounding page already owns the H1. */
        embedded?: boolean;
    }>(),
    { workspaceId: "", sessionId: "", embedded: false },
);

const t = useT();
const runtimeT = useRuntimeT();
const route = useRoute();
const auth = useAuthStore();

const explicitWorkspaceId = computed(() => {
    const value = props.workspaceId;
    if (typeof value !== "string") return "";
    return value.trim();
});
/**
 * The global resources page has an `?layer=` tab. Only the workspace layer may use the
 * tab workspace; the instance layer must not silently inherit it. Workspace hosts pass an
 * explicit id and session hosts pass a session id, so both keep their existing semantics.
 */
const requestedLayer = computed<"instance" | null>(() => {
    const raw = route.query.layer;
    if (typeof raw !== "string") return null;
    const normalized = raw.trim().toLowerCase();
    return normalized === "instance" ? "instance" : null;
});
const workspaceId = computed(() => explicitWorkspaceId.value);
const sessionId = computed(() => (props.sessionId ?? "").trim());

const descriptors = ref<ToolDescriptorView[]>([]);
const selectedId = ref<string | null>(null);
const loading = ref(false);
const saving = ref(false);
const error = ref<unknown | null>(null);
const draftValues = ref<Record<string, string>>({});
const draftBounds = ref<Record<string, { min: string; max: string }>>({});

const canWriteInstance = computed(() => auth.hasInstanceAdminCapability);
const canWriteWorkspace = computed(
    () =>
        Boolean(workspaceId.value) && (auth.canManageWorkspace || auth.hasInstanceAdminCapability),
);
const canWriteSession = computed(() => Boolean(sessionId.value));

const scope = computed<ToolScope>(() => ({
    workspaceId: workspaceId.value || null,
    sessionId: sessionId.value || null,
}));

const writeLayer = computed<ToolLayer>(() => {
    if (sessionId.value) return "session";
    if (explicitWorkspaceId.value) return "workspace";
    return requestedLayer.value ?? "instance";
});
const writeAllowed = computed(() => {
    if (writeLayer.value === "session") return canWriteSession.value;
    if (writeLayer.value === "workspace") return canWriteWorkspace.value;
    return canWriteInstance.value;
});

const selected = computed(
    () => descriptors.value.find((descriptor) => descriptor.id === selectedId.value) ?? null,
);

const selectedParameters = computed(() =>
    selected.value ? parameterProperties(selected.value) : [],
);

const {
    parameterName,
    toolDisplayName,
    toolDescription,
    capabilityLabel,
    namespaceLabel,
    loadPolicy,
    riskLevel,
} = useToolDescriptorPresentation();

const namespaceGroups = computed(() => groupToolsByNamespace(descriptors.value));

const LOAD_POLICY_LABEL_KEYS = {
    eager: "resources.toolDescriptors.loadEager",
    deferred: "resources.toolDescriptors.loadDeferred",
    alwaysLoad: "resources.toolDescriptors.loadAlwaysLoad",
} as const;

const RISK_LABEL_KEYS = {
    low: "resources.toolDescriptors.riskLow",
    medium: "resources.toolDescriptors.riskMedium",
    high: "resources.toolDescriptors.riskHigh",
    critical: "resources.toolDescriptors.riskCritical",
    unknown: "resources.toolDescriptors.riskUnknown",
} as const;

const LOAD_POLICY_TONES = {
    eager: "neutral",
    deferred: "info",
    alwaysLoad: "accent",
} as const;

const RISK_TONES = {
    low: "neutral",
    medium: "warning",
    high: "danger",
    critical: "danger",
    unknown: "neutral",
} as const;

function resetDrafts(descriptor: ToolDescriptorView | null): void {
    if (!descriptor) {
        draftValues.value = {};
        draftBounds.value = {};
        return;
    }
    const values: Record<string, string> = {};
    const bounds: Record<string, { min: string; max: string }> = {};
    for (const property of selectedParameters.value) {
        const name = parameterName(property);
        if (!name) continue;
        const current = descriptor.layers.find((layer) => layer.layer === writeLayer.value)?.values[
            name
        ];
        values[name] = current == null ? "" : String(current);
        const currentBound = descriptor.layers.find((layer) => layer.layer === writeLayer.value)
            ?.bounds[name];
        bounds[name] = {
            min: currentBound?.min == null ? "" : String(currentBound.min),
            max: currentBound?.max == null ? "" : String(currentBound.max),
        };
    }
    draftValues.value = values;
    draftBounds.value = bounds;
}

function selectDescriptor(descriptor: ToolDescriptorView): void {
    selectedId.value = descriptor.id;
    resetDrafts(descriptor);
}

async function load(): Promise<void> {
    loading.value = true;
    error.value = null;
    try {
        const loaded = sessionId.value
            ? await listSessionToolDescriptors(sessionId.value, workspaceId.value || null)
            : workspaceId.value
              ? await listWorkspaceToolDescriptors(workspaceId.value)
              : await listToolDescriptors(scope.value);
        descriptors.value = loaded;
        if (selectedId.value && !loaded.some((item) => item.id === selectedId.value)) {
            selectedId.value = null;
        }
        resetDrafts(selected.value);
    } catch (cause) {
        error.value = cause;
    } finally {
        loading.value = false;
    }
}

function parseNumber(raw: string): number | undefined {
    if (!raw.trim()) return undefined;
    const value = Number(raw);
    if (Number.isFinite(value)) return value;
    return undefined;
}

function buildWriteRequest(descriptor: ToolDescriptorView): ToolWriteRequest {
    const values: Record<string, unknown> = {};
    for (const [name, raw] of Object.entries(draftValues.value)) {
        if (!raw.trim()) continue;
        const property = descriptor.parameterSchema.properties?.[name];
        values[name] = property?.type === "integer" ? Number(raw) : raw;
    }
    if (writeLayer.value === "session") return { values };
    const bounds: Record<string, ToolBound> = {};
    for (const [name, raw] of Object.entries(draftBounds.value)) {
        const min = parseNumber(raw.min);
        const max = parseNumber(raw.max);
        if (min === undefined && max === undefined) continue;
        bounds[name] = {
            min,
            max,
            allowed: [],
            workspaceConfigurable: true,
            sessionConfigurable: true,
        };
    }
    return { values, bounds };
}

async function save(): Promise<void> {
    const descriptor = selected.value;
    if (!descriptor || !writeAllowed.value) return;
    saving.value = true;
    error.value = null;
    try {
        const body = buildWriteRequest(descriptor);
        const updated =
            writeLayer.value === "session"
                ? await putSessionTool(sessionId.value, descriptor.id, {
                      body,
                      workspaceId: workspaceId.value,
                  })
                : writeLayer.value === "workspace"
                  ? await putWorkspaceTool(workspaceId.value, descriptor.id, body)
                  : await putInstanceTool(descriptor.id, body);
        descriptors.value = descriptors.value.map((item) =>
            item.id === updated.id ? updated : item,
        );
        resetDrafts(updated);
        toast.success(t("resources.toolDescriptors.saved"));
    } catch (cause) {
        error.value = cause;
        toast.error(
            presentCauseError(runtimeT, cause, "resources.toolDescriptors.saveFailed").copy,
        );
    } finally {
        saving.value = false;
    }
}

watch(
    () => [requestedLayer.value, workspaceId.value, sessionId.value],
    () => void load(),
);

onMounted(() => {
    void load();
});
</script>

<template>
    <div data-testid="tool-descriptors-view" class="space-y-4">
        <ToolDescriptorHeader
            :embedded="embedded"
            :write-layer="writeLayer"
            :loading="loading"
            @refresh="load"
        />

        <SettingsErrorSurface
            v-if="error"
            data-testid="tool-descriptors-error"
            :cause="error"
            @retry="load"
        />

        <div class="grid gap-4 lg:grid-cols-[minmax(0,1fr)_minmax(0,1.45fr)]">
            <Card>
                <CardHeader class="pb-2">
                    <CardTitle class="flex items-center gap-2 text-sm">
                        <Wrench class="size-4" aria-hidden="true" />
                        {{ t("resources.toolDescriptors.listTitle") }}
                    </CardTitle>
                </CardHeader>
                <CardContent class="space-y-1 p-2">
                    <div
                        v-if="loading"
                        class="flex items-center gap-2 px-2 py-3 text-xs text-muted-foreground"
                    >
                        <MotionStateIcon state="running" />
                        {{ t("resources.toolDescriptors.loading") }}
                    </div>
                    <div
                        v-else-if="descriptors.length === 0"
                        class="px-2 py-3 text-xs text-muted-foreground"
                    >
                        {{ t("resources.toolDescriptors.empty") }}
                    </div>
                    <div v-else class="space-y-3">
                        <section
                            v-for="group in namespaceGroups"
                            :key="group.namespace"
                            :data-testid="`tool-descriptor-group-${group.namespace}`"
                            class="space-y-1"
                        >
                            <header
                                class="flex items-center justify-between gap-2 px-2 text-[11px] text-muted-foreground"
                            >
                                <span class="truncate font-medium">{{ group.namespace }}</span>
                                <span class="shrink-0">{{
                                    t("resources.toolDescriptors.groupCount", {
                                        count: group.tools.length,
                                    })
                                }}</span>
                            </header>
                            <button
                                v-for="descriptor in group.tools"
                                :key="descriptor.id"
                                type="button"
                                :data-testid="`tool-descriptor-row-${descriptor.id}`"
                                :title="toolDescription(descriptor)"
                                :aria-current="selectedId === descriptor.id ? 'true' : undefined"
                                aria-controls="tool-descriptor-detail"
                                class="flex w-full items-start justify-between gap-2 rounded-md px-2 py-2 text-left text-xs transition-colors hover:bg-muted"
                                :class="selectedId === descriptor.id ? 'bg-muted' : ''"
                                @click="selectDescriptor(descriptor)"
                            >
                                <span class="min-w-0">
                                    <span class="block truncate font-medium">{{
                                        toolDisplayName(descriptor)
                                    }}</span>
                                    <code class="block truncate text-[10px] text-muted-foreground">
                                        {{ descriptor.id }}
                                    </code>
                                    <span class="line-clamp-2 text-muted-foreground">
                                        {{ toolDescription(descriptor) }}
                                    </span>
                                    <span class="mt-1 flex flex-wrap items-center gap-1">
                                        <StatusBadge
                                            :tone="LOAD_POLICY_TONES[loadPolicy(descriptor)]"
                                            :label="
                                                t(LOAD_POLICY_LABEL_KEYS[loadPolicy(descriptor)])
                                            "
                                            :data-testid="`tool-descriptor-load-${descriptor.id}`"
                                        />
                                        <StatusBadge
                                            :tone="RISK_TONES[riskLevel(descriptor)]"
                                            :label="t(RISK_LABEL_KEYS[riskLevel(descriptor)])"
                                            :data-testid="`tool-descriptor-risk-${descriptor.id}`"
                                        />
                                    </span>
                                </span>
                                <span class="flex shrink-0 items-center gap-1">
                                    <Badge variant="secondary">{{ descriptor.source }}</Badge>
                                    <ChevronRight class="size-3.5" aria-hidden="true" />
                                </span>
                            </button>
                        </section>
                    </div>
                </CardContent>
            </Card>

            <Card v-if="selected" id="tool-descriptor-detail" data-testid="tool-descriptor-detail">
                <CardHeader class="pb-2">
                    <div class="flex items-start justify-between gap-3">
                        <div>
                            <CardTitle class="text-sm">{{ toolDisplayName(selected) }}</CardTitle>
                            <p class="mt-1 text-xs text-muted-foreground">
                                {{ toolDescription(selected) }}
                            </p>
                        </div>
                        <Badge variant="secondary">{{
                            capabilityLabel(selected.capabilityAtom)
                        }}</Badge>
                    </div>
                </CardHeader>
                <CardContent class="space-y-4">
                    <div class="flex flex-wrap gap-2 text-xs text-muted-foreground">
                        <span>{{
                            t("resources.toolDescriptors.revision", { n: selected.revision })
                        }}</span>
                        <span>{{
                            t("resources.toolDescriptors.levels", {
                                levels: selected.configurableLevels.join(", "),
                            })
                        }}</span>
                    </div>

                    <div class="flex flex-wrap items-center gap-1">
                        <StatusBadge
                            tone="neutral"
                            :label="namespaceLabel(selected)"
                            :data-testid="'tool-descriptor-detail-namespace'"
                        />
                        <StatusBadge
                            :tone="LOAD_POLICY_TONES[loadPolicy(selected)]"
                            :label="t(LOAD_POLICY_LABEL_KEYS[loadPolicy(selected)])"
                            :data-testid="'tool-descriptor-detail-load'"
                        />
                        <StatusBadge
                            :tone="RISK_TONES[riskLevel(selected)]"
                            :label="t(RISK_LABEL_KEYS[riskLevel(selected)])"
                            :data-testid="'tool-descriptor-detail-risk'"
                        />
                    </div>

                    <div
                        v-if="!writeAllowed"
                        data-testid="tool-descriptor-readonly"
                        class="rounded-md border bg-muted/40 px-3 py-2 text-xs text-muted-foreground"
                    >
                        {{ t("resources.toolDescriptors.readOnly") }}
                    </div>

                    <div
                        v-if="selectedParameters.length === 0"
                        class="rounded-md border px-3 py-2 text-xs text-muted-foreground"
                    >
                        {{ t("resources.toolDescriptors.noParameters") }}
                    </div>
                    <div v-else class="space-y-3">
                        <ToolDescriptorParameterRow
                            v-for="property in selectedParameters"
                            :key="parameterName(property)"
                            :descriptor="selected"
                            :property="property"
                            :layer="writeLayer"
                            :write-allowed="writeAllowed"
                            :saving="saving"
                            :value="draftValues[parameterName(property)] ?? ''"
                            :bound="draftBounds[parameterName(property)] ?? { min: '', max: '' }"
                            @update:value="
                                (value: string) => (draftValues[parameterName(property)] = value)
                            "
                            @update:bound="
                                (bound: { min: string; max: string }) =>
                                    (draftBounds[parameterName(property)] = bound)
                            "
                        />
                    </div>

                    <div class="flex justify-end">
                        <Button
                            data-testid="tool-descriptor-save"
                            :disabled="!writeAllowed || saving || selectedParameters.length === 0"
                            @click="save"
                        >
                            <SlidersHorizontal class="size-3.5" aria-hidden="true" />
                            {{
                                saving
                                    ? t("resources.toolDescriptors.saving")
                                    : t("resources.toolDescriptors.save")
                            }}
                        </Button>
                    </div>
                </CardContent>
            </Card>
            <div
                v-else
                data-testid="tool-descriptor-placeholder"
                class="flex min-h-40 items-center justify-center rounded-lg border text-xs text-muted-foreground"
            >
                <ArrowLeft class="mr-2 size-4" aria-hidden="true" />
                {{ t("resources.toolDescriptors.selectHint") }}
            </div>
        </div>
    </div>
</template>
