<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { request } from "@/composables/api";
import { presentCauseError } from "@/lib/errorMessages";
import { isMaskedFieldKey } from "../../../components/settings/configDraft";
import type { components } from "@/types/generated/openapi";
import SessionTierSelect from "../chat/components/SessionTierSelect.vue";
import SessionContextTemplate from "../chat/components/SessionContextTemplate.vue";
import SessionModelBindingSection from "../chat/components/SessionModelBindingSection.vue";
import ContextSourcesU1 from "../chat/components/ContextSourcesU1.vue";
import { useSessionBranches } from "../chat/composables/useSessionBranches";
import {
    Select,
    SelectContent,
    SelectItem,
    SelectTrigger,
    SelectValue,
} from "@/components/ui/select";

/**
 * PLAN-0626 M2: the dock's `context` panel — the session-level settings that used to be
 * a chat-column expansion (BL-121). Living in the dock is what makes "边看会话边改配置"
 * possible; the chat column keeps a read-only summary row as the entry.
 *
 * The testids are the pre-existing ones on purpose: the five e2e specs that drive these
 * controls only need an "open the panel" step, not new selectors (D26-09 testid 稳定纪律).
 *
 * `data-testid="session-settings-expanded"` stays on this body: it *is* the expanded
 * settings surface, just relocated.
 *
 * **Duplication guard (task-90)**: this body is the ONE node that may carry
 * `session-settings-expanded`. The mobile sheet wrapper in `SessionSettingsPanel.vue`
 * used to carry the same testid *and* the same `id` (`session-settings-panel-<id>`),
 * so at 390px the two mounted nested (wrapper → this body) and every strict-mode
 * locator resolved to 2 elements. The wrapper is a scroll/disclosure shell, not a
 * second settings surface ⇒ it got its own names (`session-settings-mobile-sheet` /
 * `session-settings-panel-<id>`) and this body's id moved to
 * `session-settings-body-<id>`. Uniqueness is asserted by
 * `chat/__tests__/sessionSettingsExpandedUnique.spec.ts` (count === 1 through the
 * real composition) — a comment is not the judgment.
 *
 * task-1580: the model block is its own component (`SessionModelBindingSection.vue`);
 * this body only mounts it. The model implementation must not be duplicated here.
 */
const props = defineProps<{ sessionId: string | null }>();

const { t } = useI18n();
const { branchOptions, selectedBranchId, branchSelectionDisabled, selectBranch } =
    useSessionBranches(() => props.sessionId ?? "");

type SessionConfigSnapshot = components["schemas"]["SessionConfigSnapshot"];

/**
 * task-1590: the session's frozen config snapshot is read-only here. It is the only face
 * that can say *which layer supplied each value* (`src`), because the settings meta only
 * covers the four editable layers. CP exposes no per-run projection, so the Run face cannot
 * repeat these values; that stays a blocker rather than a second read source.
 */
const SOURCE_LABEL_KEYS: Record<string, string> = {
    instance: "sessionSettings.configSnapshotSourceInstance",
    user: "sessionSettings.configSnapshotSourceUser",
    "workspace-default": "sessionSettings.configSnapshotSourceWorkspaceDefault",
    workspace: "sessionSettings.configSnapshotSourceWorkspace",
    default: "sessionSettings.configSnapshotSourceDefault",
    env: "sessionSettings.configSnapshotSourceEnv",
    inherited: "sessionSettings.configSnapshotSourceInherited",
    session: "sessionSettings.configSnapshotSourceSession",
};

const snapshot = ref<SessionConfigSnapshot | null>(null);
const snapshotLoading = ref(false);
const snapshotError = ref("");
const snapshotEntries = computed(() =>
    Object.entries(snapshot.value?.values ?? {})
        .map(([key, value]) => ({ key, value }))
        .sort((left, right) => left.key.localeCompare(right.key)),
);

function sourceLabel(src: string): string {
    const key = SOURCE_LABEL_KEYS[src];
    return key ? t(key) : src;
}

/** Same masking rule as the settings panel: apiKey / secret / password never print whole. */
function displayValue(key: string, value: string): string {
    if (!value) return t("sessionSettings.configSnapshotEmptyValue");
    if (!isMaskedFieldKey(key)) return value;
    return value.length > 8 ? `${value.slice(0, 3)}****${value.slice(-4)}` : "****";
}

async function loadSnapshot(sessionId: string | null): Promise<void> {
    snapshot.value = null;
    snapshotError.value = "";
    if (!sessionId) return;
    snapshotLoading.value = true;
    try {
        snapshot.value = await request<SessionConfigSnapshot>(`/sessions/${sessionId}/config`);
    } catch (cause) {
        snapshotError.value = presentCauseError(
            t,
            cause,
            t("sessionSettings.configSnapshotReadFailed"),
        ).copy;
    } finally {
        snapshotLoading.value = false;
    }
}

watch(
    () => props.sessionId,
    (sessionId) => {
        void loadSnapshot(sessionId);
    },
    { immediate: true },
);
</script>

<template>
    <section
        data-testid="session-context-panel"
        :aria-label="t('sessionSettings.title')"
        class="flex min-h-0 flex-1 flex-col overflow-y-auto text-xs"
    >
        <p
            v-if="!sessionId"
            data-testid="session-context-panel-empty"
            class="p-4 text-muted-foreground"
        >
            {{ t("workspace.noSession") }}
        </p>

        <div
            v-else
            :id="`session-settings-body-${sessionId}`"
            data-testid="session-settings-expanded"
            class="divide-y divide-border"
        >
            <!--
                D-1908（DSD id=1448）二：这一段现在是**权限档位**段，不再是「审批模式」下拉。
                独立审批下拉已由三档选择器取代（approval_mode 降级为派生值）。
                testid 保留历史名 `session-settings-section-approval`：既有 spec 与 e2e 用它定位
                「档位所在的那一行」，改名只会扩大破坏面（D26-09 testid 稳定纪律）。
            -->
            <div class="min-w-0 px-3 py-2" data-testid="session-settings-section-approval">
                <!-- task-1410 N2：标签在控件**之上**（其它表单字段同形），不再读成「值下面跟说明」。 -->
                <span class="mb-1 block truncate text-muted-foreground">{{
                    t("sessionSettings.tierLabel")
                }}</span>
                <div class="min-w-0">
                    <SessionTierSelect :session-id="sessionId" />
                </div>
            </div>

            <SessionModelBindingSection :session-id="sessionId" />

            <div
                class="flex min-w-0 items-center gap-2 px-3 py-2"
                data-testid="session-settings-section-template"
            >
                <span class="w-16 shrink-0 truncate text-muted-foreground">{{
                    t("chat.contextTemplateLabel")
                }}</span>
                <div class="min-w-0 flex-1">
                    <SessionContextTemplate :session-id="sessionId" />
                </div>
            </div>

            <div class="min-w-0 px-3 py-2" data-testid="session-settings-section-context">
                <ContextSourcesU1 :session-id="sessionId" />
            </div>

            <div class="min-w-0 px-3 py-2" data-testid="session-settings-section-config-snapshot">
                <span class="mb-1 block truncate text-muted-foreground">{{
                    t("sessionSettings.configSnapshotTitle")
                }}</span>
                <p
                    v-if="snapshotLoading"
                    class="text-muted-foreground"
                    data-testid="session-config-snapshot-loading"
                >
                    {{ t("sessionSettings.configSnapshotLoading") }}
                </p>
                <p
                    v-else-if="snapshotError"
                    class="text-destructive"
                    data-testid="session-config-snapshot-error"
                >
                    {{ snapshotError }}
                </p>
                <p
                    v-else-if="snapshotEntries.length === 0"
                    class="text-muted-foreground"
                    data-testid="session-config-snapshot-empty"
                >
                    {{ t("sessionSettings.configSnapshotEmpty") }}
                </p>
                <ul v-else class="space-y-1">
                    <li
                        v-for="entry in snapshotEntries"
                        :key="entry.key"
                        class="flex min-w-0 items-start gap-2"
                        :data-testid="`session-config-snapshot-${entry.key}`"
                    >
                        <span class="min-w-0 flex-1 truncate font-mono" :title="entry.key">{{
                            entry.key
                        }}</span>
                        <span
                            class="shrink-0 rounded border px-1"
                            :data-testid="`session-config-snapshot-src-${entry.key}`"
                            >{{ sourceLabel(entry.value.src) }}</span
                        >
                        <span
                            class="max-w-[45%] min-w-0 truncate"
                            :title="displayValue(entry.key, entry.value.v)"
                            :data-testid="`session-config-snapshot-value-${entry.key}`"
                            >{{ displayValue(entry.key, entry.value.v) }}</span
                        >
                        <span
                            v-if="entry.value.clamped"
                            class="shrink-0 text-muted-foreground"
                            :data-testid="`session-config-snapshot-clamped-${entry.key}`"
                            >{{
                                t("sessionSettings.configSnapshotClampedFrom", {
                                    value: entry.value.clampedFrom ?? "",
                                })
                            }}</span
                        >
                    </li>
                </ul>
            </div>

            <div
                class="flex min-w-0 items-center gap-2 px-3 py-2"
                data-testid="session-settings-section-branch"
            >
                <span class="w-16 shrink-0 truncate text-muted-foreground">{{
                    t("chat.branchSelectorLabel")
                }}</span>
                <Select
                    :model-value="selectedBranchId"
                    :disabled="branchSelectionDisabled"
                    @update:model-value="(value) => selectBranch(String(value ?? ''))"
                >
                    <SelectTrigger
                        :id="`session-branch-${sessionId}`"
                        data-testid="session-branch-select"
                        class="w-full min-w-0 truncate rounded-md border bg-background px-2 py-1 text-xs outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:cursor-not-allowed disabled:opacity-60"
                        :aria-label="t('chat.branchSelectorLabel')"
                        :title="
                            branchOptions.find((branch) => branch.branchId === selectedBranchId)
                                ?.label
                        "
                    >
                        <SelectValue />
                    </SelectTrigger>
                    <SelectContent>
                        <SelectItem
                            v-for="branch in branchOptions"
                            :key="branch.branchId"
                            :value="branch.branchId"
                        >
                            {{ branch.label }}
                        </SelectItem>
                    </SelectContent>
                </Select>
            </div>
        </div>
    </section>
</template>
