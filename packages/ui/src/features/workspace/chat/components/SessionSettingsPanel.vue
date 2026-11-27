<script setup lang="ts">
import { computed, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { ChevronDown, CircleAlert, Settings2 } from "@lucide/vue";
import { toast } from "vue-sonner";
import { logger } from "../../../../lib/logger";
import { settingsDomainPath } from "../../../../lib/settingsIa";
import { usePolicyStore } from "../../../../stores/policy";
import { useSessionStore } from "../../../../stores/session";
import { useAuthStore } from "../../../../stores/auth";
import type { SessionPolicyMode } from "../../../../types";
import SessionContextTemplate from "./SessionContextTemplate.vue";
import SessionTierBadge from "./SessionTierBadge.vue";
import { useSessionTierStore } from "../../../../stores/sessionTier";
import SessionContextPanel from "../../components/SessionContextPanel.vue";

export interface SettingsBranchOption {
    branchId: string;
    label: string;
}

interface TemplateSummary {
    label: string | null;
    loading: boolean;
    failed: boolean;
}

const props = defineProps<{
    sessionId: string;
    branchOptions: SettingsBranchOption[];
    selectedBranchId: string;
    mainBranchId: string | null;
    /**
     * Task-129 / D-1907 rev10: the desktop summary row is a **shortcut to the session-config
     * container tab**; mobile has no dock, so it keeps the in-place expansion. The two
     * interaction paradigms are deliberately different.
     */
    isMobile?: boolean;
}>();

const emit = defineEmits<{
    /** Desktop only: ask the page to open the dock's `context` panel. */
    "open-context-panel": [];
}>();

const { t } = useI18n();
const policyStore = usePolicyStore();
const sessionStore = useSessionStore();
/**
 * BL-311：只读工作区（VIEWER）的「关闭自动放行」不能是可点按钮再吃 403 `WORKSPACE_READ_ONLY`。
 * 判定源沿用既有投影 `useAuthStore().canWriteWorkspace`（`stores/auth.ts:96-98`，与 composer
 * 发送守卫、文件树写操作、审批操作同一来源）—— CP 仍是权威，这里只决定 affordance。
 *
 * 按钮**保留可见但禁用**（不是藏掉）：自动放行开启是安全状态，横幅与"当前不可操作"必须同时可见，
 * 否则 VIEWER 会以为工作区没有自动放行；这也是项目既有纪律（点击前给不可用状态 + 原因）。
 */
const authStore = useAuthStore();
const canWriteWorkspace = computed(() => authStore.canWriteWorkspace);

const open = ref(false),
    closingAuto = ref(false);
const templateSummary = ref<TemplateSummary>({ label: null, loading: true, failed: false });

const panelId = computed(() => `session-settings-panel-${props.sessionId}`);
const policyState = computed(() => policyStore.getState(props.sessionId)),
    mode = computed<SessionPolicyMode | null>(() => policyState.value?.mode ?? null);
/**
 * task-134（DSD-1507 ③）：摘要行不再渲染「审批模式 …」文案 —— 档位徽标（SessionTierBadge）
 * 是摘要行上唯一的状态读数，模式退化为档位的派生值（D-1908 二）。因此这里不再需要把 mode
 * 翻成文案；`mode` 本身仍驱动下面的「自动放行」安全横幅（autoApproval），该横幅是安全状态，
 * 不随摘要行文案移除而消失。
 */
const autoApproval = computed(() => mode.value === "auto");

const session = computed(
    () => sessionStore.sessions.find((item) => item.id === props.sessionId) ?? null,
);
/**
 * task-1410 N3（用户 2026-11-28 更正）：该会话 `providerConnectionId` / `modelProvider` /
 * `modelName` 与模板三列全为 null —— 这是**真的没绑**，不是「走连接默认」的继承态。
 * 徽章必须说清缺的是「可用模型连接」，并可点开指路到 Provider 面（自动补绑端点
 * `POST /sessions/{id}/bind-defaults` 由 task-1412 单独修，本卡不改 CP）。
 */
const providerUnbound = computed(
    // 严格判 `null`：`undefined` 表示这一份投影没有携带该字段（读不到 ≠ 没绑）。
    () => Boolean(session.value) && session.value?.providerConnectionId === null,
);
const router = useRouter();
const providerSettingsPath = settingsDomainPath("user", "llm-provider");
function openProviderSettings(): void {
    void router?.push(providerSettingsPath);
}
const templateValue = computed(() => {
    if (templateSummary.value.label) return templateSummary.value.label;
    const bound = session.value;
    if (bound?.contextTemplateId && bound.contextTemplateVersion != null) {
        return `${bound.contextTemplateId} v${bound.contextTemplateVersion}`;
    }
    return null;
});
// A risk badge must never be derived from a still-loading projection (that would
// flash "not bound" on every session switch) — but a *failed* projection is a risk
// in itself, so it must NOT be suppressed (S4 audit P1-1: "failure looked safe").
const templateRisk = computed(() => {
    if (templateSummary.value.failed) return true;
    if (templateSummary.value.loading) return false;
    return templateValue.value === null;
});
const templateRiskText = computed(() =>
    templateSummary.value.failed
        ? t("sessionSettings.templateLoadFailed")
        : t("sessionSettings.templateUnbound"),
);
/**
 * Collapsed-summary value. `loading` shows a placeholder instead of the raw id (it
 * would flash on every session switch and read like a real binding) and `failed`
 * shows a localized failure line — the raw template id is unreadable either way.
 */
const templateDisplay = computed(() => {
    if (templateSummary.value.failed) return templateRiskText.value;
    if (templateSummary.value.loading) return "—";
    return templateValue.value ?? "—";
});
const branchLabel = computed(
    () =>
        props.branchOptions.find((branch) => branch.branchId === props.selectedBranchId)?.label ??
        t("chat.branchMainPath"),
);
const branchDetached = computed(
    () =>
        Boolean(props.selectedBranchId) &&
        Boolean(props.mainBranchId) &&
        props.selectedBranchId !== props.mainBranchId,
);

/**
 * task-1381：摘要行只显示**偏离默认**的项，全继承时只留一个「配置」图标。
 * 电话端/无 topbar 宿主时保持就地渲染（`SessionSettingsPanel.spec` 的独立挂载形态）。
 */
const tierStore = useSessionTierStore();
const tierInherited = computed(() => {
    const state = props.sessionId ? tierStore.getState(props.sessionId) : null;
    // task-1410 N2：`none`（工作区未设默认值）同样是默认态，不是偏离 —— 摘要行不再重复
    // 「继承中 · 未设默认值」，这一句只在会话配置面板的档位控件旁出现一次。
    return !state?.loaded || (state.source !== "session" && state.canConfigure);
});
const teleportTargetFound = ref(false);
onMounted(() => {
    teleportTargetFound.value = Boolean(document.getElementById("session-topbar-actions"));
});
const teleported = computed(() => !props.isMobile && teleportTargetFound.value);
const hasDeviation = computed(
    () =>
        !tierInherited.value || templateRisk.value || providerUnbound.value || branchDetached.value,
);

/**
 * 折叠态（移动端 sheet）的 title 读数：与摘要行可见内容同口径（模板 + 分支）。
 * task-134（DSD-1507 ③）：审批模式已从摘要行移除，title 不再拼它 —— 否则「看不见的文案」
 * 与「悬停才看的文案」会各说一套。
 */
const summaryText = computed(() =>
    [
        `${t("chat.contextTemplateLabel")} ${templateDisplay.value}`,
        `${t("chat.branchSelectorLabel")} ${branchLabel.value}`,
    ].join(" · "),
);

watch(
    () => props.sessionId,
    () => {
        templateSummary.value = { label: null, loading: true, failed: false };
    },
);

/**
 * PLAN-0626 M2-3 moved the mode *control* into the dock, which also moved the only
 * `policyStore.load()` caller (`SessionPolicyControls`) out of the chat column. The
 * summary row still owns the mode value and the auto-approval safety banner, so it must
 * load the projection itself — otherwise both read "未提供" / disappear until the dock is
 * opened (2026-11-03 mock-lane 实测：`GET /api/v1/policy/mode` 一次都没发出，因为 dock
 * 默认关闭、面板从未挂载)。`load()` 自身按 `loaded` / 在途 promise 去重，与面板实例并存无副作用。
 */
watch(
    () => props.sessionId,
    (sessionId) => {
        if (sessionId) void policyStore.load(sessionId);
    },
    { immediate: true },
);

function handleTemplateSummary(summary: TemplateSummary) {
    templateSummary.value = summary;
}

/**
 * D-1907 rev10（task-129）：这 32px 摘要条是**快捷开关** —— 桌面点它开/聚焦「会话配置」
 * 容器页签（`pane:right:session-config:<sid>`，已开则聚焦、不重复开）；移动端没有 dock，
 * 仍在 sheet 内就地展开。它**不再是面板本体**，也不再有「33px 折叠态」这层语义。
 */
function handleSummaryClick(): void {
    if (props.isMobile) {
        open.value = !open.value;
        return;
    }
    emit("open-context-panel");
}

async function closeAutoApproval() {
    const sessionId = props.sessionId;
    // BL-311：只读工作区不发写请求。按钮已 `disabled`（真实浏览器不会派发激活事件），
    // 这层是防守：将来有人只改模板、忘了语义时，写仍然不会被发出去。
    if (!sessionId || closingAuto.value || !canWriteWorkspace.value) return;
    closingAuto.value = true;
    try {
        await policyStore.change(sessionId, "manual");
        if (props.sessionId === sessionId) {
            toast.success(`${t("chat.approvalModeChanged")}: ${t("chat.approvalModeManual")}`);
        }
    } catch (cause) {
        logger.warn("Failed to close auto approval mode", cause);
        // S4 audit P1-2 (S5-10): turning auto approval off is a safety action. A
        // silent failure would leave the user believing it is off while it is still
        // on, so the failure must be visible even when the panel stays collapsed.
        if (props.sessionId === sessionId) {
            toast.error(t("chat.approvalAutoOffFailed"));
        }
    } finally {
        closingAuto.value = false;
    }
}
</script>

<template>
    <section
        data-testid="session-settings"
        class="shrink-0 border-b bg-background/80"
        :aria-label="t('sessionSettings.title')"
    >
        <Teleport to="#session-topbar-actions" :disabled="!teleported">
            <button
                type="button"
                data-testid="session-settings-summary"
                class="flex min-w-0 items-center gap-1.5 text-left text-xs text-muted-foreground transition-colors hover:bg-accent/50 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-inset focus-visible:ring-ring"
                :class="teleported ? 'h-7 rounded px-1.5' : 'h-8 w-full px-3'"
                :aria-expanded="isMobile ? open : undefined"
                :aria-controls="isMobile ? panelId : undefined"
                :aria-label="isMobile ? undefined : t('sessionSettings.openInPanel')"
                :title="summaryText"
                @click="handleSummaryClick"
            >
                <ChevronDown
                    v-if="!teleported"
                    class="size-3.5 shrink-0 transition-transform"
                    :class="open ? 'rotate-180' : ''"
                    aria-hidden="true"
                />
                <span class="sr-only">{{
                    isMobile
                        ? open
                            ? t("sessionSettings.collapse")
                            : t("sessionSettings.expand")
                        : t("sessionSettings.openInPanel")
                }}</span>
                <span
                    class="flex min-w-0 flex-1 items-center gap-1 overflow-hidden whitespace-nowrap"
                >
                    <!-- task-1381：只显示偏离默认的项；全继承时只剩一个「配置」图标。 -->
                    <Settings2
                        v-if="!hasDeviation"
                        class="size-3.5 shrink-0"
                        data-testid="session-settings-summary-icon"
                        aria-hidden="true"
                    />
                    <SessionTierBadge v-if="!tierInherited" :session-id="sessionId" />
                </span>
                <span
                    v-if="templateRisk && !providerUnbound"
                    data-testid="session-settings-risk-template"
                    class="inline-flex max-w-36 shrink-0 items-center gap-1 rounded border border-amber-500/40 bg-amber-500/10 px-1.5 py-0.5 text-xs text-amber-800 dark:text-amber-300"
                    :title="templateRiskText"
                >
                    <CircleAlert class="size-3 shrink-0" aria-hidden="true" />
                    <span class="truncate" data-testid="session-context-template-current">{{
                        templateRiskText
                    }}</span>
                </span>
                <span
                    v-if="branchDetached"
                    data-testid="session-settings-risk-branch"
                    class="inline-flex max-w-36 shrink-0 items-center gap-1 rounded border border-amber-500/40 bg-amber-500/10 px-1.5 py-0.5 text-xs text-amber-800 dark:text-amber-300"
                    :title="t('sessionSettings.branchDetached')"
                >
                    <CircleAlert class="size-3 shrink-0" aria-hidden="true" />
                    <span class="truncate" data-testid="session-settings-summary-branch">{{
                        t("sessionSettings.branchDetached")
                    }}</span>
                </span>
            </button>
            <!--
                task-1410 N3：缺的是「可用模型连接」，不是「模板未绑定」这种甩锅会话的说法。
                徽章可点开，直接指路到 Provider 面；必修的动作（补绑）由用户自己在那里完成。
            -->
            <button
                v-if="providerUnbound"
                type="button"
                data-testid="session-settings-risk-provider"
                class="inline-flex max-w-44 shrink-0 items-center gap-1 rounded border border-amber-500/40 bg-amber-500/10 px-1.5 py-0.5 text-xs text-amber-800 transition-colors hover:bg-amber-500/20 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring dark:text-amber-300"
                :title="t('chat.composerMeta.modelUnboundHint')"
                @click="openProviderSettings"
            >
                <CircleAlert class="size-3 shrink-0" aria-hidden="true" />
                <span class="truncate">{{ t("chat.composerMeta.modelUnbound") }}</span>
            </button>
        </Teleport>

        <!-- Safety warning: auto approval must stay visible while the panel is collapsed. -->
        <div
            v-if="autoApproval"
            data-testid="session-policy-auto-banner"
            role="alert"
            class="flex items-center justify-between gap-2 border-t border-amber-500/40 bg-amber-500/10 px-3 py-1.5 text-xs text-amber-800 dark:text-amber-300"
        >
            <span class="flex min-w-0 items-center gap-1.5">
                <CircleAlert class="size-3.5 shrink-0" aria-hidden="true" />
                <span class="line-clamp-2 min-w-0">{{ t("chat.approvalAutoWarning") }}</span>
            </span>
            <button
                type="button"
                data-testid="session-policy-auto-close"
                class="shrink-0 rounded-md border border-amber-500/40 px-2 py-0.5 text-xs font-medium transition hover:bg-amber-500/10 focus-visible:outline-none focus-visible:ring-2 focus-visible:ring-ring disabled:opacity-50"
                :disabled="closingAuto || Boolean(policyState?.changing) || !canWriteWorkspace"
                :title="canWriteWorkspace ? undefined : t('workspace.viewerReadOnly')"
                @click="closeAutoApproval"
            >
                {{ t("chat.approvalAutoClose") }}
            </button>
        </div>

        <!--
            The template projection must exist even when the controls live in the dock:
            this invisible adapter keeps the summary row's "模板 + 版本 + 风险" honest
            (M2 首版不做 composable 抽象 — Lead 纪律 1).
        -->
        <SessionContextTemplate
            :session-id="sessionId"
            summary-only
            class="sr-only"
            @update:summary="handleTemplateSummary"
        />

        <!--
            Mobile only: there is no dock on a 390px sheet, so the same panel component is
            rendered in place instead of a second copy of the four partitions.

            2026-11-03 (真机 e2e 实测): this must be `v-if="isMobile"`, not only `v-show="open"`.
            With `v-show` the desktop layout still mounted a hidden copy of the whole panel
            alongside the dock's copy, so every testid inside it resolved to 2 elements
            (`session-context-panel`, `session-policy-mode`, `u1-toggle`, `session-branch-select` …)
            and Playwright strict mode failed the specs. Mounting it only for the mobile sheet
            keeps one instance in the DOM at any viewport.

            2026-11-12 (task-90): that fix removed the *desktop* duplicate but left a
            *mobile* one — this wrapper also carried `data-testid="session-settings-expanded"`
            and `id="session-settings-panel-<id>"`, i.e. the exact pair the nested
            `SessionContextPanel` body carries (see its header comment). wrapper → body was
            then 2 nodes for both attributes. This wrapper is a scroll/disclosure shell
            (`max-h-[60vh] overflow-y-auto border-t` + `v-show`/`inert`), **not** a second
            settings surface ⇒ it is the one that gets scoped names; the body keeps the
            semantic testid because that is what the e2e specs and the two unit specs mean by
            "the expanded settings". Uniqueness is machine-asserted, not commented:
            `chat/__tests__/sessionSettingsExpandedUnique.spec.ts`.
        -->
        <template v-if="isMobile">
            <div
                v-show="open"
                :id="panelId"
                :inert="!open"
                data-testid="session-settings-mobile-sheet"
                class="max-h-[60vh] overflow-y-auto border-t"
            >
                <SessionContextPanel :session-id="sessionId" />
            </div>
        </template>
    </section>
</template>
