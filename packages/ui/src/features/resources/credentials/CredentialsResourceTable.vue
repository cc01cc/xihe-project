<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { Plus, RefreshCw, Search } from "@lucide/vue";
import { toast } from "vue-sonner";
import { api } from "../../../composables/api";
import { formatDateTime } from "../../../lib/dateFormat";
import { logger } from "../../../lib/logger";
import { readTabWorkspaceId } from "../../../lib/workspaceContext";
import { listInstanceCredentials } from "../../../services/instanceResources";
import { listProviderConnections } from "../../../services/providerConnectionService";
import { useAuthStore } from "../../../stores/auth";
import type { CredentialOwnerType, CredentialStatus } from "../../../types";
import { Badge } from "../../../components/ui/badge";
import { Button } from "../../../components/ui/button";
import { Input } from "../../../components/ui/input";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "../../../components/ui/select";
import { DataTable } from "../../../components/ui/table";
import ResourceDetailLink from "../../../components/resources/ResourceDetailLink.vue";
import CredentialCreateDialog from "../../../components/settings/credentials/CredentialCreateDialog.vue";
import CredentialLinkDialog from "../../../components/settings/credentials/CredentialLinkDialog.vue";
import SettingsErrorSurface from "../../../components/settings/SettingsErrorSurface.vue";
import SettingsPermissionGate from "../../../components/settings/SettingsPermissionGate.vue";
import { useTableState, type TableColumn } from "../../../composables/useTableState";
import {
    fromInstanceCredential,
    fromUserCredential,
    latestCredentialUse,
    markCredentialPurposes,
    type CredentialOwnership,
    type UnifiedCredentialRow,
} from "./credentialRows";

interface CredentialTableFilters extends Record<string, unknown> {
    ownership: CredentialOwnerType | "ALL";
    status: CredentialStatus | "ALL";
    search: string;
}

const props = defineProps<{ workspaceId?: string }>();

const { t } = useI18n();
const auth = useAuthStore();
const workspaceId = computed(() => props.workspaceId?.trim() || readTabWorkspaceId() || "");
const canManage = computed(() => auth.hasInstanceAtom("credential_manage"));
const canReadInstance = computed(() => auth.hasInstanceAdminCapability);

const rows = ref<UnifiedCredentialRow[]>([]);
const loading = ref(false);
const reloading = ref(false);
const permissionsReady = ref(false);
const loadCause = ref<unknown>(null);
const createOpen = ref(false);
const linkTarget = ref<UnifiedCredentialRow | null>(null);

const ownerOrder: readonly CredentialOwnership[] = ["USER", "WORKSPACE", "INSTANCE"];
const initialFilters: CredentialTableFilters = {
    ownership: "ALL",
    status: "ALL",
    search: "",
};

const orderedRows = computed(() => sortRows(rows.value));

const credentialColumns = computed<TableColumn<UnifiedCredentialRow>[]>(() => [
    { key: "label", label: t("credentials.label"), cellClass: "min-w-48" },
    { key: "owner", label: t("credentials.owner") },
    { key: "purpose", label: t("credentials.purpose"), cellClass: "text-muted-foreground" },
    { key: "status", label: t("credentials.status") },
    {
        key: "lastUsed",
        label: t("credentials.lastUsed"),
        cellClass: "text-xs text-muted-foreground",
    },
    { key: "actions", label: t("credentials.actions"), align: "end" },
]);

const table = useTableState({
    rows: orderedRows,
    columns: credentialColumns,
    rowKey: (row) => row.id,
    initialFilters,
    filter: (row, filters) => {
        if (filters.ownership !== "ALL" && row.ownership !== filters.ownership) return false;
        if (filters.status !== "ALL" && row.status !== filters.status) return false;
        const needle = filters.search.trim().toLocaleLowerCase();
        if (!needle) return true;
        return (
            row.label.toLocaleLowerCase().includes(needle) ||
            row.fingerprint.toLocaleLowerCase().includes(needle)
        );
    },
});

const ownerFilter = computed({
    get: () => table.filters.value.ownership,
    set: (value: CredentialOwnerType | "ALL") => table.setFilter("ownership", value),
});
const statusFilter = computed({
    get: () => table.filters.value.status,
    set: (value: CredentialStatus | "ALL") => table.setFilter("status", value),
});
const search = computed({
    get: () => table.filters.value.search,
    set: (value: string) => table.setFilter("search", value),
});

const filteredRows = table.rows;
const hasActiveFilters = table.hasActiveFilters;
const clearFilters = table.clearFilters;

function credentialRowAttrs(row: UnifiedCredentialRow): Record<string, string> {
    return { "data-testid": `credentials-row-${row.id}` };
}

const visibleOwnerships = computed(() =>
    ownerOrder.filter((ownership) => rows.value.some((row) => row.ownership === ownership)),
);

function ownerLabel(ownership: CredentialOwnership): string {
    return t(`credentials.ownership.${ownership}`);
}

function purposeLabel(row: UnifiedCredentialRow): string {
    return row.purpose === "PROVIDER"
        ? t("credentials.purposeProvider")
        : t("credentials.purposeOther");
}

function statusLabel(status: CredentialStatus): string {
    return status === "active" ? t("credentials.statusActive") : t("credentials.statusDisabled");
}

function sortRows(next: UnifiedCredentialRow[]): UnifiedCredentialRow[] {
    return [...next].sort((left, right) => {
        const order = ownerOrder.indexOf(left.ownership) - ownerOrder.indexOf(right.ownership);
        return order || left.label.localeCompare(right.label);
    });
}

async function hydrateLastUsed(token: number): Promise<void> {
    const targets = rows.value.filter((row) => row.ownership !== "INSTANCE");
    const usage = await Promise.all(
        targets.map(async (row) => {
            try {
                const payload = await api.getCredentialEvents(row.id, 50);
                return [row.id, latestCredentialUse(payload.events)] as const;
            } catch (cause) {
                logger.warn("Failed to load credential usage events", cause);
                return [row.id, null] as const;
            }
        }),
    );
    if (token !== loadToken) return;
    const byId = new Map(usage);
    rows.value = rows.value.map((row) =>
        row.ownership === "INSTANCE" ? row : { ...row, lastUsedAt: byId.get(row.id) ?? null },
    );
}

let loadToken = 0;

async function loadAll(): Promise<void> {
    if (!canManage.value) return;
    const token = ++loadToken;
    reloading.value = rows.value.length > 0;
    loading.value = rows.value.length === 0;
    loadCause.value = null;

    const workspace = workspaceId.value;
    const [userResult, workspaceResult, instanceResult, connectionsResult] =
        await Promise.allSettled([
            api.listCredentials({ ownerType: "USER" }),
            workspace
                ? api.listCredentials({ ownerType: "WORKSPACE", ownerId: workspace })
                : Promise.resolve({ credentials: [], count: 0 }),
            canReadInstance.value
                ? listInstanceCredentials()
                : Promise.resolve({ credentials: [], count: 0 }),
            listProviderConnections(),
        ]);

    if (token !== loadToken) return;

    const failures: unknown[] = [];
    let nextRows: UnifiedCredentialRow[] = [];

    if (userResult.status === "fulfilled") {
        nextRows.push(...userResult.value.credentials.map(fromUserCredential));
    } else {
        failures.push(userResult.reason);
    }

    if (workspaceResult.status === "fulfilled") {
        nextRows.push(...workspaceResult.value.credentials.map(fromUserCredential));
    } else if (workspace) {
        failures.push(workspaceResult.reason);
    }

    if (instanceResult.status === "fulfilled") {
        nextRows.push(...instanceResult.value.credentials.map(fromInstanceCredential));
    } else if (canReadInstance.value) {
        failures.push(instanceResult.reason);
    }

    if (connectionsResult.status === "fulfilled") {
        nextRows = markCredentialPurposes(nextRows, connectionsResult.value.connections ?? []);
    } else {
        logger.warn(
            "Failed to load provider connections for credential purposes",
            connectionsResult.reason,
        );
    }

    rows.value = sortRows(nextRows);
    loadCause.value = failures[0] ?? null;
    loading.value = false;
    reloading.value = false;

    void hydrateLastUsed(token);
}

async function refresh(): Promise<void> {
    if (!canManage.value) return;
    await loadAll();
    if (loadCause.value) {
        toast.error(t("credentials.refreshFailed"));
    } else {
        toast.success(t("credentials.refreshDone"));
    }
}

async function afterMutation(): Promise<void> {
    await loadAll();
}

onMounted(async () => {
    await auth.ensureSelfPermissions();
    permissionsReady.value = true;
    if (canManage.value) await loadAll();
});
</script>

<template>
    <div data-testid="credentials-resource">
        <header class="mb-6 flex flex-wrap items-end justify-between gap-4">
            <div>
                <p class="mb-1 text-xs tracking-widest text-muted-foreground">
                    {{ t("settings.eyebrow.credentials") }}
                </p>
                <h2 data-testid="settings-page-title" class="text-xl font-semibold tracking-tight">
                    {{ t("credentials.heading") }}
                </h2>
                <p class="mt-1 text-sm text-muted-foreground">{{ t("credentials.desc") }}</p>
            </div>
            <div class="flex items-center gap-2">
                <Button
                    type="button"
                    variant="outline"
                    size="sm"
                    data-testid="credentials-refresh"
                    :disabled="!canManage || reloading"
                    @click="refresh"
                >
                    <RefreshCw aria-hidden="true" />
                    {{ t("credentials.refresh") }}
                </Button>
                <Button
                    v-if="canManage"
                    type="button"
                    size="sm"
                    data-testid="credentials-create-button"
                    @click="createOpen = true"
                >
                    <Plus aria-hidden="true" />
                    {{ t("credentials.create") }}
                </Button>
            </div>
        </header>

        <div v-if="!permissionsReady" role="status" class="p-4 text-sm text-muted-foreground">
            {{ t("common.loading") }}
        </div>

        <div v-else-if="!canManage" data-testid="credentials-manage-denied">
            <SettingsPermissionGate variant="atom-denied" atom="credential_manage" />
        </div>

        <template v-else>
            <SettingsErrorSurface
                v-if="loadCause"
                :cause="loadCause"
                :message="t('credentials.loadFailed')"
                :retry="refresh"
                retry-key="settings.errorSurface.retry"
            />

            <DataTable
                :rows="filteredRows"
                :columns="credentialColumns"
                :row-key="(row) => row.id"
                :row-attrs="credentialRowAttrs"
                :loading="loading || reloading"
                :loading-text="t('common.loading')"
                :empty-text="rows.length ? t('credentials.filterNoMatch') : t('credentials.empty')"
                empty-test-id="credentials-empty"
                table-test-id="credentials-table"
                table-wrapper-class="overflow-x-auto rounded-lg border border-border bg-card"
                table-class="w-full text-left text-sm"
                :table-label="t('credentials.heading')"
                head-class="border-b border-border text-xs text-muted-foreground"
                header-cell-class="px-4 py-3"
                body-cell-class="px-4 py-3"
                row-class="border-b border-border last:border-0 hover:bg-muted/50"
                :filters-active="hasActiveFilters"
                :clear-filters-label="t('orgMembers.filterClear')"
                clear-filters-test-id="credentials-filter-clear"
                @clear-filters="clearFilters"
            >
                <template #empty>
                    <div class="space-y-2" data-testid="credentials-empty-state">
                        <p class="font-medium text-foreground">{{ t("credentials.empty") }}</p>
                        <p v-if="canManage" data-testid="credentials-empty-next-step">
                            {{ t("credentials.createDesc") }}
                        </p>
                        <p v-if="workspaceId" data-testid="credentials-empty-scope">
                            {{ t("credentials.scopeWorkspaceNote") }}
                        </p>
                    </div>
                </template>
                <template #filters>
                    <div
                        data-testid="credentials-filters"
                        class="flex flex-wrap items-end justify-between gap-3"
                    >
                        <div class="flex flex-1 flex-wrap items-end gap-2">
                            <div class="relative min-w-56 flex-1 sm:max-w-72">
                                <Search
                                    class="pointer-events-none absolute top-1/2 left-2.5 size-4 -translate-y-1/2 text-muted-foreground"
                                    aria-hidden="true"
                                />
                                <Input
                                    v-model="search"
                                    data-testid="credentials-search"
                                    class="pl-8"
                                    :placeholder="t('credentials.searchPlaceholder')"
                                    :aria-label="t('credentials.searchPlaceholder')"
                                />
                            </div>
                            <Select v-model="ownerFilter">
                                <SelectTrigger
                                    data-testid="credentials-filter-owner"
                                    class="w-36"
                                    :aria-label="t('credentials.owner')"
                                >
                                    <SelectValue />
                                </SelectTrigger>
                                <SelectContent>
                                    <SelectItem value="ALL">{{
                                        t("credentials.filterOwnerAll")
                                    }}</SelectItem>
                                    <SelectItem
                                        v-for="ownership in visibleOwnerships"
                                        :key="ownership"
                                        :value="ownership"
                                    >
                                        {{ ownerLabel(ownership) }}
                                    </SelectItem>
                                </SelectContent>
                            </Select>
                            <Select v-model="statusFilter">
                                <SelectTrigger
                                    data-testid="credentials-filter-status"
                                    class="w-36"
                                    :aria-label="t('credentials.status')"
                                >
                                    <SelectValue />
                                </SelectTrigger>
                                <SelectContent>
                                    <SelectItem value="ALL">{{
                                        t("credentials.filterStatusAll")
                                    }}</SelectItem>
                                    <SelectItem value="active">{{
                                        t("credentials.statusActive")
                                    }}</SelectItem>
                                    <SelectItem value="disabled">{{
                                        t("credentials.statusDisabled")
                                    }}</SelectItem>
                                </SelectContent>
                            </Select>
                        </div>
                        <span class="text-xs text-muted-foreground">
                            {{ filteredRows.length }} / {{ rows.length }}
                        </span>
                    </div>
                </template>
                <template #cell-label="{ row }">
                    <span class="font-medium">{{ row.label }}</span>
                    <span
                        class="mt-0.5 block truncate font-mono text-xs text-muted-foreground"
                        :title="row.fingerprint"
                    >
                        {{ row.fingerprint }}
                    </span>
                </template>
                <template #cell-owner="{ row }">
                    <Badge variant="outline">{{ ownerLabel(row.ownership) }}</Badge>
                </template>
                <template #cell-purpose="{ row }">
                    {{ purposeLabel(row) }}
                </template>
                <template #cell-status="{ row }">
                    <Badge :variant="row.status === 'active' ? 'secondary' : 'outline'">
                        {{ statusLabel(row.status) }}
                    </Badge>
                </template>
                <template #cell-lastUsed="{ row }">
                    <span
                        :title="row.lastUsedAt ? undefined : t('credentials.lastUsedUnavailable')"
                    >
                        {{ formatDateTime(row.lastUsedAt, t("credentials.notAvailable")) }}
                    </span>
                </template>
                <template #cell-actions="{ row }">
                    <div class="flex items-center justify-end gap-2">
                        <Button
                            v-if="canManage && row.ownership !== 'INSTANCE'"
                            type="button"
                            variant="outline"
                            size="sm"
                            :data-testid="`credentials-link-action-${row.id}`"
                            @click="linkTarget = row"
                        >
                            {{ t("credentials.linkAction") }}
                        </Button>
                        <ResourceDetailLink
                            resource-id="credentials"
                            :layer="row.ownership"
                            :pk="row.id"
                            :name="row.label"
                        />
                    </div>
                </template>
            </DataTable>
        </template>

        <CredentialCreateDialog
            :open="createOpen"
            @close="createOpen = false"
            @created="afterMutation"
        />
        <CredentialLinkDialog
            :open="linkTarget !== null"
            :credential-id="linkTarget?.id ?? ''"
            :credential-label="linkTarget?.label"
            @close="linkTarget = null"
            @linked="afterMutation"
        />
    </div>
</template>
