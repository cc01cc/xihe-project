<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { Plus, RefreshCw, Save, Trash2 } from "@lucide/vue";
import MotionStateIcon from "@/components/MotionStateIcon.vue";
import { request } from "../../composables/api";
import { Button } from "../../components/ui/button";
import { Input } from "../../components/ui/input";
import { Empty, EmptyDescription, EmptyHeader, EmptyTitle } from "../../components/ui/empty";
import SettingsSectionCard from "../../components/settings/SettingsSectionCard.vue";
import InstanceReadonlyNotice from "./InstanceReadonlyNotice.vue";
import { useAuthStore } from "../../stores/auth";
import { presentCauseError, type ErrorPresentation } from "../../lib/errorMessages";
import { validateField } from "../../lib/formValidation";

type AllowlistSource = "settings" | "environment" | "unset";

interface AllowlistView {
    origins: string[];
    source: AllowlistSource;
    restartRequired: boolean;
}

const WRITE_ATOM = "WRITE_INSTANCE_CONTENT";

const { t, locale } = useI18n();
const auth = useAuthStore();

const COPY = {
    "zh-Hans": {
        title: "浏览器工具",
        description:
            "实例级 origin allowlist。首装只允许本机 HTTP；保存后在下一次工具调用生效，无需重启。",
        source: "当前来源",
        sourceSettings: "设置页保存",
        sourceEnvironment: "环境变量",
        sourceUnset: "未配置（全部拒绝）",
        appliesNow: "立即生效",
        restartNeeded: "重启后生效",
        emptyTitle: "还没有允许的 origin",
        emptyDescription: "添加一个精确的 http/https origin；不允许通配符。",
        originLabel: "Origin",
        originPlaceholder: "http://127.0.0.1:5199",
        helper: "只填 scheme + host + port，禁止路径、查询、片段和通配符。loopback origin 省略端口时允许任意本机端口。",
        add: "添加",
        remove: "移除",
        save: "保存",
        refresh: "刷新",
        saved: "已保存，下一次浏览器调用生效。",
        loadFailed: "读取浏览器工具设置失败。",
        saveFailed: "保存浏览器工具设置失败。",
        duplicate: "该 origin 已在列表中。",
        details: "技术详情",
    },
    "en-US": {
        title: "Browser tools",
        description:
            "Instance-level origin allowlist. First install allows local HTTP only; a save is read on the next tool call, with no restart.",
        source: "Effective source",
        sourceSettings: "Saved in settings",
        sourceEnvironment: "Environment",
        sourceUnset: "Unset (all blocked)",
        appliesNow: "Applies immediately",
        restartNeeded: "Requires restart",
        emptyTitle: "No allowed origins yet",
        emptyDescription: "Add an exact http/https origin; wildcards are not allowed.",
        originLabel: "Origin",
        originPlaceholder: "http://127.0.0.1:5199",
        helper: "Use scheme + host + port only; paths, query strings, fragments and wildcards are rejected. A loopback origin without a port allows any local port.",
        add: "Add",
        remove: "Remove",
        save: "Save",
        refresh: "Refresh",
        saved: "Saved; effective on the next browser tool call.",
        loadFailed: "Could not load browser-tool settings.",
        saveFailed: "Could not save browser-tool settings.",
        duplicate: "That origin is already in the list.",
        details: "Technical details",
    },
} as const;

const copy = computed(() => (locale.value.startsWith("zh") ? COPY["zh-Hans"] : COPY["en-US"]));
const canWrite = computed(() => auth.hasInstanceAtom(WRITE_ATOM));
const loading = ref(false);
const saving = ref(false);
const error = ref<ErrorPresentation | null>(null);
const result = ref<string | null>(null);
const origins = ref<string[]>([]);
const initial = ref<string[]>([]);
const draft = ref("");
/**
 * origin 输入走通用族 `url.optional`：本地判据只保证「填的是合法的 http(s) URL」——
 * 合法 origin 一定过，所以不会误伤；CP 的 origin 规范（无路径/查询/片段、loopback 明细,
 * `BrowserAllowlistService.normalizeOrigin`）仍是唯一权威，不在前端复制。
 */
const tried = ref(false);
const draftValidation = computed(() =>
    validateField("url.optional", draft.value, { touched: tried.value }),
);
const source = ref<AllowlistSource>("unset");
const restartRequired = ref(false);
const permissionsChecked = ref(false);

const dirty = computed(() => JSON.stringify(origins.value) !== JSON.stringify(initial.value));
const sourceLabel = computed(() => {
    if (source.value === "settings") return copy.value.sourceSettings;
    if (source.value === "environment") return copy.value.sourceEnvironment;
    return copy.value.sourceUnset;
});

function errorPresentation(cause: unknown, fallback: string): ErrorPresentation {
    return presentCauseError(t, cause, fallback);
}

async function load() {
    loading.value = true;
    error.value = null;
    try {
        const view = await request<AllowlistView>("/browser-tools/allowlist");
        origins.value = [...view.origins];
        initial.value = [...view.origins];
        source.value = view.source;
        restartRequired.value = view.restartRequired;
    } catch (cause) {
        error.value = errorPresentation(cause, copy.value.loadFailed);
    } finally {
        loading.value = false;
    }
}

function addOrigin() {
    tried.value = true;
    const value = draft.value.trim();
    if (!value || draftValidation.value.submitDisabled) return;
    error.value = null;
    result.value = null;
    if (origins.value.includes(value)) {
        error.value = { copy: copy.value.duplicate, code: null, technicalDetail: null };
        return;
    }
    origins.value = [...origins.value, value];
    draft.value = "";
}

function removeOrigin(index: number) {
    error.value = null;
    result.value = null;
    origins.value = origins.value.filter((_, current) => current !== index);
}

async function save() {
    if (!canWrite.value || saving.value) return;
    saving.value = true;
    error.value = null;
    result.value = null;
    try {
        const view = await request<AllowlistView>("/browser-tools/allowlist", {
            method: "PUT",
            body: JSON.stringify({ origins: origins.value }),
        });
        origins.value = [...view.origins];
        initial.value = [...view.origins];
        source.value = view.source;
        restartRequired.value = view.restartRequired;
        result.value = copy.value.saved;
    } catch (cause) {
        error.value = errorPresentation(cause, copy.value.saveFailed);
    } finally {
        saving.value = false;
    }
}

onMounted(async () => {
    await auth.ensureSelfPermissions();
    permissionsChecked.value = true;
    await load();
});
</script>

<template>
    <div data-testid="settings-browser-tools" class="space-y-4">
        <SettingsSectionCard :title="copy.title" :description="copy.description">
            <template #actions>
                <Button
                    type="button"
                    variant="ghost"
                    size="sm"
                    :disabled="loading"
                    :aria-label="copy.refresh"
                    data-testid="settings-browser-tools-refresh"
                    @click="load"
                >
                    <MotionStateIcon v-if="loading" :icon="RefreshCw" size="size-4" />
                    <RefreshCw v-else class="size-4" />
                    {{ copy.refresh }}
                </Button>
            </template>

            <div
                class="mb-3 flex flex-wrap items-center gap-x-4 gap-y-1 text-xs text-muted-foreground"
            >
                <span>
                    {{ copy.source }}:
                    <code data-testid="settings-browser-tools-source">{{ sourceLabel }}</code>
                </span>
                <span data-testid="settings-browser-tools-restart">
                    {{ restartRequired ? copy.restartNeeded : copy.appliesNow }}
                </span>
            </div>

            <p
                v-if="error"
                data-testid="settings-browser-tools-error"
                class="mb-3 rounded-md border border-destructive/30 bg-destructive/5 px-3 py-2 text-xs text-destructive"
            >
                {{ error.copy }}
            </p>
            <details
                v-if="error && (error.code || error.technicalDetail)"
                data-testid="settings-browser-tools-error-details"
                class="mb-3 text-xs text-muted-foreground"
            >
                <summary class="cursor-pointer">{{ copy.details }}</summary>
                <code v-if="error.code" class="mt-1 block">{{ error.code }}</code>
                <pre
                    v-if="error.technicalDetail"
                    class="mt-1 whitespace-pre-wrap break-words rounded bg-muted/40 p-2"
                    >{{ error.technicalDetail }}</pre>
            </details>
            <p
                v-else-if="result"
                data-testid="settings-browser-tools-result"
                class="mb-3 text-xs text-muted-foreground"
            >
                {{ result }}
            </p>

            <p v-if="loading" class="text-sm text-muted-foreground">{{ copy.refresh }}…</p>
            <Empty
                v-else-if="origins.length === 0"
                data-testid="settings-browser-tools-empty"
                class="border-border"
            >
                <EmptyHeader>
                    <EmptyTitle>{{ copy.emptyTitle }}</EmptyTitle>
                    <EmptyDescription>{{ copy.emptyDescription }}</EmptyDescription>
                </EmptyHeader>
            </Empty>
            <ul v-else data-testid="settings-browser-tools-list" class="divide-y divide-border">
                <li
                    v-for="(origin, index) in origins"
                    :key="origin"
                    class="flex items-center gap-3 py-2"
                >
                    <code class="min-w-0 flex-1 truncate text-xs">{{ origin }}</code>
                    <Button
                        v-if="canWrite"
                        type="button"
                        variant="ghost"
                        size="sm"
                        :aria-label="`${copy.remove} ${origin}`"
                        @click="removeOrigin(index)"
                    >
                        <Trash2 />
                    </Button>
                </li>
            </ul>

            <form
                v-if="permissionsChecked && canWrite"
                class="mt-4 flex flex-wrap items-end gap-2 border-t pt-3"
                @submit.prevent="addOrigin"
            >
                <label class="min-w-56 flex-1 text-xs font-medium">
                    {{ copy.originLabel }}
                    <Input
                        v-model="draft"
                        type="url"
                        class="mt-1"
                        data-form-field="url.optional"
                        :placeholder="copy.originPlaceholder"
                        data-testid="settings-browser-tools-origin-input"
                    />
                    <span
                        v-if="draftValidation.showError"
                        class="mt-1 block text-xs text-destructive"
                    >
                        {{ t(draftValidation.primaryIssue!.messageKey) }}
                    </span>
                </label>
                <Button
                    type="submit"
                    variant="outline"
                    :disabled="draft.trim().length === 0 || draftValidation.submitDisabled"
                    data-testid="settings-browser-tools-add"
                >
                    <Plus />
                    {{ copy.add }}
                </Button>
                <Button
                    type="button"
                    :disabled="!dirty || saving"
                    data-testid="settings-browser-tools-save"
                    @click="save"
                >
                    <Save />
                    {{ copy.save }}
                </Button>
            </form>
            <p v-if="permissionsChecked && canWrite" class="mt-2 text-xs text-muted-foreground">
                {{ copy.helper }}
            </p>
            <InstanceReadonlyNotice
                v-else-if="permissionsChecked"
                :atom="WRITE_ATOM"
                :label="t('settings.permissionAtom.writeInstanceContent')"
            />
        </SettingsSectionCard>
    </div>
</template>
