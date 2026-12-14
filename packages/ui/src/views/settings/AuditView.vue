<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRuntimeT, useT } from "@/i18n/useT";
import { formatDateTime } from "../../lib/dateFormat";
import SettingsErrorSurface from "../../components/settings/SettingsErrorSurface.vue";
import SettingsPermissionGate from "../../components/settings/SettingsPermissionGate.vue";
import SettingsSectionCard from "../../components/settings/SettingsSectionCard.vue";
import { useAuthStore } from "../../stores/auth";
import { useAuditInstanceStore } from "../../stores/auditInstance";
import type { AuditInstanceEntry } from "../../types/auditInstance";
import { validateField } from "../../lib/formValidation";
import {
    auditEntryReference,
    auditEntryTitle,
    auditEntryTypeLabel,
} from "../../lib/settingsDisplayLabels";

/**
 * The instance audit page.
 *
 * <p>This page used to be the session/MCP four-domain view. It is now the instance ledger:
 * `audit_logs` rows without a workspace plus `config_audit` at layer=instance. The four-domain
 * view and `GET /api/v1/audit/entries` stay untouched for the session/MCP surfaces, but this page
 * never consumes them and never renders chat_run/workspace_job/mcp_invocation/approval types.</p>
 *
 * <p>Visibility is `cap:instance:admin`, mirrored from the auth capability projection. The CP
 * route enforces the same atom; hiding the page here is only an affordance, never the decision.</p>
 */
const t = useT(),
    auth = useAuthStore(),
    store = useAuditInstanceStore(),
    actionFilter = ref(""),
    resourceTypeFilter = ref(""),
    selectedId = ref<string | null>(null),
    // Both filters are free-text exact matches, so the shared validator only contributes
    // the same trim/control-char/length guard every other settings input uses. There is no
    // `FormFieldRuleId` for an audit action yet, so these stay optional with an inline bound check.
    actionIssue = ref<string>(""),
    resourceTypeIssue = ref<string>("");
const runtimeT = useRuntimeT();

const canRead = computed(() => auth.hasInstanceAdminCapability);
const selectedEntry = computed<AuditInstanceEntry | null>(
    () => store.entries.find((entry: AuditInstanceEntry) => entry.id === selectedId.value) ?? null,
);

async function load(page = 0) {
    actionIssue.value = filterIssue(actionFilter.value);
    resourceTypeIssue.value = filterIssue(resourceTypeFilter.value);
    // 本地校验不过就不发请求：这两个字段是精确匹配的自由文本，把超长/含控制字符的串送上去
    // 既换不来数据，又会在服务端留下一条无意义的查询；保留当前列表 + 就地报错即可。
    if (actionIssue.value || resourceTypeIssue.value) return;
    await store.load({
        action: actionFilter.value || undefined,
        resourceType: resourceTypeFilter.value || undefined,
        page,
        size: 20,
    });
}

/**
 * Both filters go through the shared rule table (`instance.auditFilter`), so the
 * control-character set and the 64-char column bound live in exactly one place.
 */
function filterIssue(value: string): string {
    const first = validateField("instance.auditFilter", value).issues[0];
    return first ? t(first.messageKey) : "";
}

function retryLoad() {
    void load(store.page);
}

function applyFilter() {
    selectedId.value = null;
    // Filtering is a new query, so it must restart at page 1. Reusing the current
    // cursor is how a page-2 view could re-request page 2 against a now-empty filter and render
    // `2 / 1` under an empty table.
    void load(0);
}

function changePage(delta: number) {
    const next = store.page + delta;
    if (next < 0 || next >= store.totalPages) return;
    void load(next);
}

function detailOf(entry: AuditInstanceEntry): string {
    return entry.detail || t("settings.auditInstanceNoDetail");
}

function formatTime(value?: string | null): string {
    return formatDateTime(value, t("settings.auditNotAvailable"));
}

onMounted(() => {
    if (canRead.value) {
        void load();
    }
});

// 能力投影是异步到达的（`/me/permissions`）：挂载时还没有 atom 就只会渲染闸门，
// 一旦投影到齐、`canRead` 变 true，内容列会渲染出来 —— 此时必须补一次取数，
// 否则页面停在「有壳、空表、且从没发过请求」的静默态。
watch(canRead, (readable) => {
    if (readable) void load();
});
</script>

<template>
    <div data-testid="audit-view">
        <SettingsPermissionGate v-if="!canRead" variant="atom-denied" atom="cap:instance:admin" />
        <template v-else>
            <header class="mb-6 flex flex-wrap items-end justify-between gap-4">
                <div>
                    <p class="mb-1 text-xs tracking-widest text-muted-foreground">
                        {{ t("settings.eyebrow.audit") }}
                    </p>
                    <h2
                        data-testid="settings-audit-heading"
                        class="text-xl font-semibold tracking-tight"
                    >
                        {{ t("settings.auditTitle") }}
                    </h2>
                    <p class="mt-1 text-sm text-muted-foreground">{{ t("settings.auditDesc") }}</p>
                </div>
                <div class="flex flex-wrap items-center gap-3 text-sm">
                    <label class="flex items-center gap-2">
                        <span class="text-muted-foreground">{{ t("settings.auditItems") }}</span>
                        <input
                            v-model="actionFilter"
                            data-form-field="settings.auditAction"
                            data-testid="settings-audit-action"
                            class="h-8 w-44 rounded-md border border-border bg-background px-2 text-sm"
                            :placeholder="t('settings.auditAllStatuses')"
                            @change="applyFilter"
                        />
                        <span
                            v-if="actionIssue"
                            class="text-xs text-destructive"
                            data-testid="settings-audit-action-error"
                        >
                            {{ actionIssue }}
                        </span>
                    </label>
                    <label class="flex items-center gap-2">
                        <span class="text-muted-foreground">{{ t("settings.auditKind") }}</span>
                        <input
                            v-model="resourceTypeFilter"
                            data-form-field="settings.auditResourceType"
                            data-testid="settings-audit-resource-type"
                            class="h-8 w-44 rounded-md border border-border bg-background px-2 text-sm"
                            :placeholder="t('settings.auditAllStatuses')"
                            @change="applyFilter"
                        />
                        <span
                            v-if="resourceTypeIssue"
                            class="text-xs text-destructive"
                            data-testid="settings-audit-resource-type-error"
                        >
                            {{ resourceTypeIssue }}
                        </span>
                    </label>
                </div>
            </header>

            <SettingsErrorSurface
                :cause="store.error"
                :retry="retryLoad"
                retry-key="settings.errorSurface.refresh"
            />

            <SettingsSectionCard
                class="min-w-0"
                :title="t('settings.auditOperations')"
                :heading-level="2"
                :padded="false"
            >
                <template #actions>
                    <span class="text-xs text-muted-foreground">{{ store.totalElements }}</span>
                </template>
                <div v-if="store.loading" class="p-4 text-sm text-muted-foreground">
                    {{ t("common.loading") }}
                </div>
                <div
                    v-else-if="store.entries.length === 0"
                    data-testid="settings-audit-empty"
                    class="p-8 text-center text-sm text-muted-foreground"
                >
                    {{ t("settings.auditEmpty") }}
                </div>
                <ul v-else class="divide-y divide-border">
                    <li v-for="entry in store.entries" :key="entry.id">
                        <button
                            type="button"
                            class="w-full px-4 py-3 text-left transition-colors hover:bg-muted/50"
                            :class="
                                selectedId === entry.id ? 'bg-selected-bg text-selected-fg' : ''
                            "
                            :data-active="selectedId === entry.id ? 'true' : undefined"
                            :data-testid="`settings-audit-entry-${entry.id}`"
                            @click="selectedId = entry.id"
                        >
                            <div class="flex items-start justify-between gap-3">
                                <span class="min-w-0 truncate text-sm font-medium">
                                    {{ auditEntryTitle(runtimeT, entry) }}
                                </span>
                                <span
                                    v-if="auditEntryReference(runtimeT, entry)"
                                    class="shrink-0 font-mono text-xs text-muted-foreground"
                                >
                                    {{ auditEntryReference(runtimeT, entry) }}
                                </span>
                            </div>
                            <div
                                class="mt-1 flex flex-wrap gap-x-3 gap-y-1 text-xs text-muted-foreground"
                            >
                                <span>{{ auditEntryTypeLabel(runtimeT, entry) }}</span>
                                <span>{{ formatTime(entry.createdAt) }}</span>
                            </div>
                        </button>
                    </li>
                </ul>
                <footer
                    class="flex items-center justify-between border-t border-border px-4 py-2 text-xs text-muted-foreground"
                >
                    <button
                        type="button"
                        :disabled="store.page === 0"
                        class="rounded px-2 py-1 hover:bg-muted disabled:opacity-100 disabled:text-muted-foreground/85 disabled:hover:bg-transparent"
                        @click="changePage(-1)"
                    >
                        {{ t("settings.auditPrevious") }}
                    </button>
                    <span>{{ store.page + 1 }} / {{ Math.max(store.totalPages, 1) }}</span>
                    <button
                        type="button"
                        :disabled="store.page + 1 >= store.totalPages"
                        class="rounded px-2 py-1 hover:bg-muted disabled:opacity-100 disabled:text-muted-foreground/85 disabled:hover:bg-transparent"
                        @click="changePage(1)"
                    >
                        {{ t("settings.auditNext") }}
                    </button>
                </footer>
            </SettingsSectionCard>

            <SettingsSectionCard
                class="mt-5 min-w-0"
                :title="t('settings.auditTrace')"
                :heading-level="2"
                :padded="false"
            >
                <div
                    v-if="!selectedEntry"
                    data-testid="settings-audit-no-selection"
                    class="p-8 text-center text-sm text-muted-foreground"
                >
                    {{ t("settings.auditSelectOperation") }}
                </div>
                <dl v-else class="grid gap-3 p-4 text-sm sm:grid-cols-2">
                    <div>
                        <dt class="text-xs text-muted-foreground">
                            {{ t("settings.auditCreated") }}
                        </dt>
                        <dd class="mt-1">{{ formatTime(selectedEntry.createdAt) }}</dd>
                    </div>
                    <div>
                        <dt class="text-xs text-muted-foreground">{{ t("settings.auditKind") }}</dt>
                        <dd class="mt-1">
                            {{ auditEntryTypeLabel(runtimeT, selectedEntry) }}
                        </dd>
                    </div>
                    <div>
                        <dt class="text-xs text-muted-foreground">
                            {{ t("settings.auditSource") }}
                        </dt>
                        <dd class="mt-1 break-all font-mono text-xs">
                            {{ selectedEntry.source }}
                        </dd>
                    </div>
                    <div>
                        <dt class="text-xs text-muted-foreground">
                            {{ t("settings.auditRequestId") }}
                        </dt>
                        <dd class="mt-1 break-all font-mono text-xs">
                            {{ selectedEntry.requestId || t("settings.auditRequestIdUnavailable") }}
                        </dd>
                    </div>
                    <div class="sm:col-span-2">
                        <dt class="text-xs text-muted-foreground">
                            {{ t("settings.auditItems") }}
                        </dt>
                        <dd class="mt-1 break-all font-mono text-xs">
                            {{ detailOf(selectedEntry) }}
                        </dd>
                    </div>
                    <div v-if="selectedEntry.entryType === 'config_audit'" class="sm:col-span-2">
                        <dt class="text-xs text-muted-foreground">
                            {{ t("settings.auditInstanceSourceConfig") }}
                        </dt>
                        <dd class="mt-1 break-all text-xs">
                            {{ selectedEntry.environment }} / {{ selectedEntry.domain }} /
                            {{ selectedEntry.configKey }}
                        </dd>
                    </div>
                </dl>
            </SettingsSectionCard>
        </template>
    </div>
</template>
