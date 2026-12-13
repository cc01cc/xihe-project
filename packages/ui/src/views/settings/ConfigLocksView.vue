<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useRuntimeT, useT, widenTranslate } from "@/i18n/useT";
import { request } from "../../composables/api";
import { useAuthStore } from "../../stores/auth";
import SettingsErrorSurface from "../../components/settings/SettingsErrorSurface.vue";
import SettingsSectionCard from "../../components/settings/SettingsSectionCard.vue";
import { INSTANCE_DOMAINS, type ConfigDomain } from "../../stores/config";
import { SearchableCombobox, type SearchableComboboxOption } from "@/components/ui/combobox";
import { configDomainLabel, configKeyLabel } from "../../lib/settingsDisplayLabels";
import { validateField } from "../../lib/formValidation";

/**
 * The admin-only lock page. Ordinary config pages only render the
 * resulting badge; locking lives here exclusively.
 */
interface ConfigLockKey {
    key: string;
    lockable: boolean;
    notLockableReason: string | null;
    locked: boolean;
    reason: string | null;
    mode: string | null;
    updatedBy: string | null;
    updatedAt: string | null;
    revision: number;
    valuePresent: boolean;
}

interface ConfigLockCatalog {
    domain: string | null;
    revision: number;
    keys: ConfigLockKey[];
}

const t = useT();
const runtimeT = useRuntimeT();
const auth = useAuthStore();
const isAdmin = computed(() => auth.isAdmin);

const domains = INSTANCE_DOMAINS;
/**
 * 12 个配置域用 Select 触发器太窄：长域名（model-config）在弹层里被裁掉半个词；
 * 改用可搜索面板，宽度不再靠调用点 `min-w-*` 覆写。
 */
const domainOptions = computed<SearchableComboboxOption[]>(() =>
    domains.map((item) => ({ value: item, label: configDomainLabel(widenTranslate(t), item) })),
);
const domain = ref<ConfigDomain>("rag");
const catalog = ref<ConfigLockCatalog | null>(null);
const values = ref<Record<string, string>>({});
const loading = ref(false);
const errorCause = ref<unknown | null>(null);
const notice = ref("");

const selected = ref("");
const formValue = ref("");
const formReason = ref("");
const clearValue = ref(false);
const saving = ref(false);
/**
 * 「解锁时同时清空值」复选框。`validateField` 会把布尔 `false` 折成空串
 * （`lib/formValidation.ts:97`），所以判据必须用 `boolean.optional`（空 / "true" / "false" 均合法）;
 * 未勾选（false）是合法默认值，不能套 `boolean.required`。
 */
const tried = ref(false);
const clearValueValidation = computed(() =>
    validateField("boolean.optional", clearValue.value, { touched: tried.value }),
);

const selectedKey = computed(
    () => catalog.value?.keys.find((row) => row.key === selected.value) ?? null,
);
const selectedKeyLabel = computed(() =>
    selectedKey.value ? configKeyLabel(widenTranslate(t), selectedKey.value.key) : "",
);
const lockedCount = computed(() => catalog.value?.keys.filter((row) => row.locked).length ?? 0);

function keyLabel(row: ConfigLockKey): string {
    return configKeyLabel(widenTranslate(t), row.key);
}

async function load() {
    if (!isAdmin.value) return;
    loading.value = true;
    errorCause.value = null;
    try {
        const [nextCatalog, nextValues] = await Promise.all([
            request<ConfigLockCatalog>(`/config-locks?domain=${domain.value}`),
            request<Record<string, string>>(`/config/${domain.value}?layer=instance`),
        ]);
        catalog.value = nextCatalog;
        values.value = nextValues;
        if (selected.value && !nextCatalog.keys.some((row) => row.key === selected.value)) {
            selected.value = "";
        }
    } catch (cause) {
        errorCause.value = cause;
    } finally {
        loading.value = false;
    }
}

function pick(row: ConfigLockKey) {
    selected.value = row.key;
    formValue.value = values.value[row.key] ?? "";
    formReason.value = row.reason ?? "";
    clearValue.value = false;
    errorCause.value = null;
    notice.value = "";
}

function notLockableText(row: ConfigLockKey): string {
    if (!row.notLockableReason) return "";
    return runtimeT(`settings.configLockReason${row.notLockableReason}`);
}

async function saveLock() {
    const row = selectedKey.value;
    if (!row || saving.value) return;
    saving.value = true;
    errorCause.value = null;
    notice.value = "";
    try {
        await request(`/config-locks/${domain.value}/${row.key}`, {
            method: "PUT",
            body: JSON.stringify({
                mode: "enforce_value",
                reason: formReason.value,
                value: formValue.value,
                revision: row.revision,
            }),
        });
        notice.value = t("settings.configLockSaved");
        await load();
    } catch (cause) {
        errorCause.value = cause;
    } finally {
        saving.value = false;
    }
}

async function unlock() {
    const row = selectedKey.value;
    if (!row || saving.value) return;
    tried.value = true;
    if (clearValueValidation.value.submitDisabled) return;
    saving.value = true;
    errorCause.value = null;
    notice.value = "";
    try {
        await request(
            `/config-locks/${domain.value}/${row.key}?revision=${row.revision}&clearValue=${clearValue.value}`,
            { method: "DELETE" },
        );
        notice.value = t("settings.configLockRemoved");
        selected.value = "";
        await load();
    } catch (cause) {
        errorCause.value = cause;
    } finally {
        saving.value = false;
    }
}

onMounted(load);
watch(domain, () => {
    selected.value = "";
    notice.value = "";
    void load();
});
</script>

<template>
    <div data-testid="config-locks-view" class="max-w-5xl">
        <template v-if="!isAdmin">
            <SettingsSectionCard
                data-testid="config-locks-forbidden"
                class="mx-auto mt-16 max-w-md"
                :title="t('settings.configLockForbiddenTitle')"
                :heading-level="2"
                :padded="false"
            >
                <p class="px-6 pt-4 pb-6 text-sm text-muted-foreground">
                    {{ t("settings.configLockForbiddenBody") }}
                </p>
            </SettingsSectionCard>
        </template>

        <template v-else>
            <header class="mb-4">
                <!-- 页面标题必须是 h2（层标题才是唯一 h1），并统一 testid。 -->
                <h2 data-testid="settings-page-title" class="text-lg font-semibold">
                    {{ t("settings.configLockTitle") }}
                </h2>
                <p class="mt-1 text-sm text-muted-foreground">
                    {{ t("settings.configLockSubtitle") }}
                </p>
            </header>

            <div class="mb-3 flex flex-wrap items-center gap-2">
                <label class="text-xs text-muted-foreground" for="config-lock-domain">
                    {{ t("settings.configLockDomain") }}
                </label>
                <SearchableCombobox
                    id="config-lock-domain"
                    :model-value="domain"
                    :options="domainOptions"
                    testid="config-lock-domain"
                    trigger-class="h-auto w-auto rounded border bg-background px-2 py-1"
                    @update:model-value="(value) => (domain = value as ConfigDomain)"
                />
                <span v-if="catalog" class="text-xs text-muted-foreground">
                    {{ t("settings.configLockCount", { count: lockedCount }) }}
                </span>
                <button
                    type="button"
                    class="ml-auto rounded border px-2 py-1 text-xs"
                    :disabled="loading"
                    data-testid="config-lock-refresh"
                    @click="load"
                >
                    {{ t("settings.configLockRefresh") }}
                </button>
            </div>

            <SettingsErrorSurface
                :cause="errorCause"
                :retry="load"
                retry-key="settings.errorSurface.refresh"
            />
            <p
                v-if="notice"
                data-testid="config-lock-notice"
                class="mb-3 rounded border border-emerald-500/40 bg-emerald-500/10 px-3 py-2 text-xs text-emerald-700"
            >
                {{ notice }}
            </p>

            <!-- 拿不到目录（gap/error）时不渲染空表与「已锁定 0 个键」——
                 「取不到」不能被推成「该域没有键」，计数只由真实目录推出。 -->
            <div v-if="catalog" class="overflow-x-auto border rounded-lg">
                <table class="w-full text-sm" data-testid="config-lock-table">
                    <thead class="bg-muted/60 text-xs text-muted-foreground">
                        <tr>
                            <th class="px-3 py-2 text-left font-medium">
                                {{ t("settings.configLockKey") }}
                            </th>
                            <th class="px-3 py-2 text-left font-medium">
                                {{ t("settings.configLockValue") }}
                            </th>
                            <th class="px-3 py-2 text-left font-medium">
                                {{ t("settings.configLockState") }}
                            </th>
                            <th class="px-3 py-2 text-left font-medium">
                                {{ t("settings.configLockAction") }}
                            </th>
                        </tr>
                    </thead>
                    <tbody>
                        <tr
                            v-for="row in catalog?.keys ?? []"
                            :key="row.key"
                            :data-testid="`config-lock-row-${row.key}`"
                            class="border-t align-top"
                        >
                            <td class="px-3 py-2">
                                <span
                                    class="block text-sm break-words"
                                    :class="keyLabel(row) === row.key ? 'font-mono text-xs' : ''"
                                    :data-testid="`config-lock-key-label-${row.key}`"
                                    :title="row.key"
                                >
                                    {{ keyLabel(row) }}
                                </span>
                            </td>
                            <td class="px-3 py-2">
                                <span v-if="values[row.key]" class="font-mono text-xs break-all">{{
                                    values[row.key]
                                }}</span>
                                <span v-else class="text-xs text-muted-foreground">{{
                                    t("settings.configLockNoValue")
                                }}</span>
                            </td>
                            <td class="px-3 py-2">
                                <div class="flex flex-col items-start gap-1">
                                    <span
                                        v-if="row.locked"
                                        :data-testid="`config-lock-badge-${row.key}`"
                                        class="rounded border border-rose-500/50 bg-rose-500/10 px-1.5 py-0.5 text-xs text-rose-700"
                                    >
                                        {{ t("settings.adminLockedBadge") }}
                                    </span>
                                    <span
                                        v-else-if="row.lockable"
                                        class="rounded border px-1.5 py-0.5 text-xs text-muted-foreground"
                                    >
                                        {{ t("settings.configLockUnlocked") }}
                                    </span>
                                    <span
                                        v-else
                                        :data-testid="`config-lock-not-lockable-${row.key}`"
                                        class="rounded border px-1.5 py-0.5 text-xs text-muted-foreground"
                                    >
                                        {{ notLockableText(row) }}
                                    </span>
                                    <span v-if="row.locked && row.reason" class="text-xs break-all">
                                        {{ row.reason }}
                                    </span>
                                    <span
                                        v-if="row.locked && row.updatedBy"
                                        class="text-xs text-muted-foreground"
                                    >
                                        {{ row.updatedBy }} · {{ row.updatedAt }}
                                    </span>
                                </div>
                            </td>
                            <td class="px-3 py-2">
                                <button
                                    v-if="row.lockable"
                                    type="button"
                                    class="rounded border px-2 py-1 text-xs"
                                    :data-testid="`config-lock-select-${row.key}`"
                                    @click="pick(row)"
                                >
                                    {{
                                        row.locked
                                            ? t("settings.configLockEdit")
                                            : t("settings.configLockLock")
                                    }}
                                </button>
                                <span v-else class="text-xs text-muted-foreground">—</span>
                            </td>
                        </tr>
                    </tbody>
                </table>
            </div>

            <SettingsSectionCard
                v-if="selectedKey"
                data-testid="config-lock-form"
                variant="nested"
                class="mt-4"
                :title="t('settings.configLockFormTitle', { key: selectedKeyLabel })"
                :heading-level="2"
                body-class="space-y-3"
            >
                <div class="flex flex-col gap-1">
                    <label class="text-xs text-muted-foreground" for="config-lock-value">
                        {{ t("settings.configLockValue") }}
                    </label>
                    <input
                        id="config-lock-value"
                        v-model="formValue"
                        data-testid="config-lock-value-input"
                        class="rounded border bg-background px-2 py-1 font-mono text-sm"
                    />
                    <span class="text-xs text-muted-foreground">
                        {{ t("settings.configLockValueHint") }}
                    </span>
                </div>
                <div class="flex flex-col gap-1">
                    <label class="text-xs text-muted-foreground" for="config-lock-reason">
                        {{ t("settings.configLockReason") }}
                    </label>
                    <textarea
                        id="config-lock-reason"
                        v-model="formReason"
                        rows="2"
                        maxlength="200"
                        data-testid="config-lock-reason-input"
                        class="rounded border bg-background px-2 py-1 text-sm"
                    />
                    <span class="text-xs text-amber-600">
                        {{ t("settings.configLockReasonHint") }}
                    </span>
                </div>
                <label v-if="selectedKey.locked" class="flex items-start gap-2 text-xs">
                    <input
                        v-model="clearValue"
                        type="checkbox"
                        data-form-field="boolean.optional"
                        data-testid="config-lock-clear-value"
                    />
                    <span>{{ t("settings.configLockClearValue") }}</span>
                </label>
                <p v-if="clearValueValidation.showError" class="text-xs text-destructive">
                    {{ t(clearValueValidation.primaryIssue!.messageKey) }}
                </p>
                <div class="flex flex-wrap gap-2">
                    <button
                        type="button"
                        class="rounded border px-3 py-1 text-xs"
                        :disabled="saving"
                        data-testid="config-lock-save"
                        @click="saveLock"
                    >
                        {{ t("settings.configLockSave") }}
                    </button>
                    <button
                        v-if="selectedKey.locked"
                        type="button"
                        class="rounded border border-rose-500/60 px-3 py-1 text-xs text-rose-700"
                        :disabled="saving"
                        data-testid="config-lock-unlock"
                        @click="unlock"
                    >
                        {{ t("settings.configLockUnlock") }}
                    </button>
                    <button
                        type="button"
                        class="rounded px-3 py-1 text-xs text-muted-foreground"
                        data-testid="config-lock-cancel"
                        @click="selected = ''"
                    >
                        {{ t("settings.configLockCancel") }}
                    </button>
                </div>
            </SettingsSectionCard>
        </template>
    </div>
</template>
