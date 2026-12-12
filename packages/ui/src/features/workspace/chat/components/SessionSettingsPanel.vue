<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { ChevronDown, CircleAlert, Settings2 } from "@lucide/vue";
import { toast } from "vue-sonner";
import { logger } from "../../../../lib/logger";
import { usePolicyStore } from "../../../../stores/policy";
import { useAuthStore } from "../../../../stores/auth";
import type { SessionPolicyMode } from "../../../../types";
import { useSessionStore } from "../../../../stores/session";
import SessionContextPanel from "../../components/SessionContextPanel.vue";

export interface SettingsBranchOption {
    branchId: string;
    label: string;
}

const props = defineProps<{
    sessionId: string;
    branchOptions: SettingsBranchOption[];
    selectedBranchId: string;
    mainBranchId: string | null;
    /**
     * The desktop summary row is a shortcut to the session-config container tab; mobile has no
     * dock, so it keeps the in-place expansion. The two interaction paradigms are deliberately
     * different.
     */
    isMobile?: boolean;
}>();

const emit = defineEmits<{
    /** Desktop only: ask the page to open the dock's `context` panel. */
    "open-context-panel": [];
}>();

const { t } = useI18n();
const policyStore = usePolicyStore();
/**
 * 只读工作区（VIEWER）的「关闭自动放行」不能是可点按钮再吃 403 `WORKSPACE_READ_ONLY`。
 * 判定源沿用既有投影 `useAuthStore().canWriteWorkspace`（与 composer 发送守卫、文件树写操作、
 * 审批操作同一来源）—— CP 仍是权威，这里只决定 affordance。
 *
 * 按钮保留可见但禁用（不是藏掉）：自动放行开启是安全状态，横幅与「当前不可操作」必须同时可见，
 * 否则 VIEWER 会以为工作区没有自动放行；点击前给不可用状态与原因也是项目既有纪律。
 */
const authStore = useAuthStore();
const canWriteWorkspace = computed(() => authStore.canWriteWorkspace);
const sessionStore = useSessionStore();

const open = ref(false),
    closingAuto = ref(false);

const panelId = computed(() => `session-settings-panel-${props.sessionId}`);
const policyState = computed(() => policyStore.getState(props.sessionId)),
    mode = computed<SessionPolicyMode | null>(() => policyState.value?.mode ?? null);
/**
 * 审批模式只保留安全横幅，不派生任何会话级权限档位；成员权限入口归属名册与会话配置面板。
 */
const autoApproval = computed(() => mode.value === "auto");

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
 * 摘要行只显示偏离默认的项，全继承时只留一个「配置」图标。
 * 移动端或无 topbar 宿主时保持就地渲染（`SessionSettingsPanel.spec` 的独立挂载形态）。
 */
/**
 * 工作台页与会话页是两个路由组件，会话页进入时宿主随页面一起挂载。
 * 这里只需等本轮挂载完成，不观察整个 body。
 */
const SESSION_TOPBAR_HOST_ID = "session-topbar-actions";
const teleportHost = ref<HTMLElement | null>(null);
onMounted(async () => {
    await nextTick();
    teleportHost.value = document.getElementById(SESSION_TOPBAR_HOST_ID);
});
const teleported = computed(() => !props.isMobile && teleportHost.value !== null);
/**
 * 绑定**元素本身**而不是选择器字符串，且只在 teleport 生效时给目标：
 * `to` 字符串不变时 Vue 直接复用挂载期缓存的 `n1.target`（`runtime-core.cjs.js:1142`），
 * 而挂载期宿主不存在 ⇒ 缓存是 `null`，此时光翻 `disabled` 会把内容 move 进空容器；
 * `to` 从 `null` 变成元素才会走「重新 resolveTarget + moveTeleport」那条恢复分支（`:1191-1201`）。
 * 移动端/无宿主回传 `null`：`disabled` 分支下 `prepareAnchor` 不会往宿主里插锚点文本节点。
 */
const teleportTarget = computed(() => (teleported.value ? teleportHost.value : null));
const hasDeviation = computed(() => branchDetached.value);
/**
 * 模型覆盖是会话行事实，不是本地镜像。三列齐全即覆盖，与 CP 的 `isModelBindingComplete`
 * 同口径；模板 pin 不单独算偏离（它只能在覆盖态存在）。
 */
const modelOverridden = computed(() => {
    const row = sessionStore.sessions.find((item) => item.id === props.sessionId);
    return Boolean(
        row &&
        (row.modelProvider ?? "").trim() &&
        (row.modelName ?? "").trim() &&
        (row.providerConnectionId ?? "").trim() &&
        typeof row.connectionRevision === "number",
    );
});

/**
 * 折叠态（移动端 sheet）的 title 读数：只保留摘要行仍表达的偏离项。
 * 请求模板的 pin 状态只在「会话配置」抽屉里显示，会话头不再常显。
 */
const summaryText = computed(() => `${t("chat.branchSelectorLabel")} ${branchLabel.value}`);

/**
 * 模式控件在 dock 里，唯一的 `policyStore.load()` 调用方（`SessionPolicyControls`）也随之离开
 * 了 chat 列。摘要行仍持有 mode 值与自动放行安全横幅，所以必须自己加载投影 ——
 * 否则两者都会读成「未提供」或直到打开 dock 才出现（dock 默认关闭时 `GET /api/v1/policy/mode`
 * 一次都不会发出）。`load()` 自身按 `loaded` 与在途 promise 去重，与面板实例并存无副作用。
 */
watch(
    () => props.sessionId,
    (sessionId) => {
        if (sessionId) void policyStore.load(sessionId);
    },
    { immediate: true },
);

/**
 * 登录态 hydration 会 `usePolicyStore().reset()`（`stores/auth.ts`），把已加载的 mode 清成 null；
 * 本面板是已挂载的消费者，不会因 sessionId 变化重新拉取，于是「自动放行」横幅永久消失而 CP
 * 侧仍是 auto —— 安全提示缺失。
 *
 * 判据是 mode 从有值变成空值（reset 的副作用），加载中不重入；失败重试留给 `load()` 自身去重，
 * 失败后 mode 仍为 null 但不会再次触发本 watch，因此不会成环。
 */
watch(
    () => policyStore.generation,
    () => {
        if (!props.sessionId) return;
        void policyStore.load(props.sessionId);
    },
);

/**
 * 摘要条是快捷开关：桌面点它开或聚焦「会话配置」容器页签（`pane:right:session-config:<sid>`，
 * 已开则聚焦、不重复开）；移动端没有 dock，仍在 sheet 内就地展开。它不是面板本体。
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
    // 只读工作区不发写请求。按钮已 `disabled`（真实浏览器不会派发激活事件），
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
        // Turning auto approval off is a safety action. A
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
        v-show="!teleported || autoApproval"
        data-testid="session-settings"
        class="shrink-0 border-b bg-background/80"
        :aria-label="t('sessionSettings.title')"
    >
        <Teleport :to="teleportTarget" :disabled="!teleported">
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
                    <!-- 只显示偏离默认的项；全继承时只剩一个「配置」图标。 -->
                    <Settings2
                        v-if="!hasDeviation"
                        class="size-3.5 shrink-0"
                        data-testid="session-settings-summary-icon"
                        aria-hidden="true"
                    />
                    <span
                        v-if="modelOverridden"
                        data-testid="session-settings-summary-model"
                        class="inline-flex max-w-36 shrink-0 items-center gap-1 rounded border border-amber-500/40 bg-amber-500/10 px-1.5 py-0.5 text-xs text-amber-800 dark:text-amber-300"
                        :title="t('sessionSettings.modelOverrideBadge')"
                    >
                        <span class="truncate">{{ t("sessionSettings.modelOverrideBadge") }}</span>
                    </span>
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
            Mobile only: there is no dock on a 390px sheet, so the same panel component is
            rendered in place instead of a second copy of the four partitions.

            This must be `v-if="isMobile"`, not only `v-show="open"`: with `v-show` the desktop
            layout also mounts a hidden copy of the whole panel alongside the dock's copy, so every
            testid inside it resolves to 2 elements (`session-context-panel`, `session-policy-mode`,
            `u1-toggle`, `session-branch-select` …) and Playwright strict mode fails.

            This wrapper is a scroll/disclosure shell (`max-h-[60vh] overflow-y-auto border-t` plus
            `v-show`/`inert`), not a second settings surface ⇒ it carries the scoped testid and
            element id; the nested `SessionContextPanel` body keeps the semantic
            `session-settings-expanded` id because that is what the e2e and unit specs mean by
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
