<script setup lang="ts">
import { computed, onMounted, ref } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { useConfigStore } from "../../../../stores/config";
import { useAuthStore } from "../../../../stores/auth";
import { settingsDomainPath } from "../../../../lib/settingsIa";
import Dialog from "../../../../components/ui/dialog/Dialog.vue";
import DialogContent from "../../../../components/ui/dialog/DialogContent.vue";
import DialogDescription from "../../../../components/ui/dialog/DialogDescription.vue";
import DialogFooter from "../../../../components/ui/dialog/DialogFooter.vue";
import DialogHeader from "../../../../components/ui/dialog/DialogHeader.vue";
import DialogTitle from "../../../../components/ui/dialog/DialogTitle.vue";
import { Button } from "../../../../components/ui/button";

/**
 * task-1161 / F23：composer 的「主智能体模型」chip 与会话上下文说明弹窗。
 *
 * <p><b>为什么从 `InputArea.vue` 外移</b>：InputArea 已在 file-size 基线上（2268 行 / 113308 B，
 * 只许收缩），而 F23 需要给 chip 增加一个会话级落点。把 chip 连同弹窗抽成独立单元，
 * InputArea 只剩一条工具条动作，净行数是**下降**的（file-size 不产生新的基线内变大）。</p>
 *
 * <p><b>F23 的修法（选项 a：带会话上下文的落点）</b>：旧行为是点击后只 emit 一个不带目标的
 * `settings`，父层无条件下跳用户层 `/settings/user/model-config`。用户看到的是「个人层配置」，
 * 而 chip 说的是「本会话正在用哪个模型」——两者语义不同，尤其当来源是「会话覆盖」或
 * 「智能体默认」时，个人层配置甚至不是实际生效项。</p>
 *
 * <p>现在点击先打开**本会话的模型来源**弹窗：直接展示实际生效模型与来源（与 chip 同一份
 * `configStore.getChatModelSource` 解析，不另算一份），并说明该来源由谁决定；弹窗里的
 * 「打开个人层模型配置」仍走既有导航（父层 emit `settings` → `settingsIa.settingsDomainPath`），
 * 保留用户唯一的可编辑入口。这样「一眼找到当前生效项」发生在**跳转之前**，不依赖设置页
 * 新增锚点/查询参数（那需要改 `components/settings/**`，本卡写域之外）。</p>
 */
const props = defineProps<{
    sessionId: string;
    /**
     * task-1366：本次消息的 TO 收件人显示名。多选时 chip 报「本次将作答 N 个模型」，
     * 不再暗示存在「主智能体」——作答者是本次 TO 集合，不是某个固定主体。
     */
    responderNames?: string[];
    /** 宿主页的导航回调（`ChatPanel.openProviderSettings`）；本组件不自己拼路由。 */
    onOpenSettings?: () => void;
}>();

const { t } = useI18n();
const configStore = useConfigStore();
const authStore = useAuthStore();
const router = useRouter();

const source = computed(() =>
    configStore.getChatModelSource(props.sessionId, authStore.currentWorkspaceId),
);

onMounted(() => {
    void configStore.loadProviderConnections?.().catch(() => {
        // The chip has a truthful "unknown" state; a failed read must not become
        // "no connection configured".
    });
});

type ModelIssue = "checking" | "unknown" | "no-connection" | "connection-unready" | "agent-unbound";

const chatConnections = computed(() =>
    (configStore.providerConnections ?? []).filter((connection) => connection.operation === "chat"),
);

const modelIssue = computed<ModelIssue>(() => {
    if (configStore.providerConnectionsError) return "unknown";
    if (!configStore.providerConnectionsLoaded) return "checking";
    if (chatConnections.value.length === 0) return "no-connection";
    if (
        !chatConnections.value.some(
            (connection) => connection.enabled && connection.status === "READY",
        )
    ) {
        return "connection-unready";
    }
    return "agent-unbound";
});

const issueCopy = computed(() => {
    switch (modelIssue.value) {
        case "checking":
            return {
                label: t("chat.composerMeta.modelSourceResolving"),
                hint: t("chat.composerMeta.modelSourceResolving"),
            };
        case "unknown":
            return {
                label: t("chat.composerMeta.modelConnectionUnknown"),
                hint: t("chat.composerMeta.modelConnectionUnknownHint"),
            };
        case "no-connection":
            return {
                label: t("chat.composerMeta.modelNoConnection"),
                hint: t("chat.composerMeta.modelNoConnectionHint"),
            };
        case "connection-unready":
            return {
                label: t("chat.composerMeta.modelConnectionUnready"),
                hint: t("chat.composerMeta.modelConnectionUnreadyHint"),
            };
        case "agent-unbound":
            return {
                label: t("chat.composerMeta.modelAgentUnbound"),
                hint: t("chat.composerMeta.modelAgentUnboundHint"),
            };
    }
});

const settingsTarget = computed(() =>
    modelIssue.value === "agent-unbound"
        ? { path: "/settings/instance/agent-principals" }
        : { path: settingsDomainPath("instance", "model-config") },
);

const MODEL_SOURCE_LABEL_KEYS = {
    session: "chat.composerMeta.modelSourceSession",
    "agent-principal": "chat.composerMeta.modelSourcePrincipal",
    "llm-profile": "chat.composerMeta.modelSourceProfile",
    none: "chat.composerMeta.modelSourceNone",
} as const;

const chip = computed(() => {
    const resolved = source.value;
    if (resolved.status === "loading") {
        // 加载中 ≠ 未绑定：把"还没读到"画成"没有来源"正是本卡要修的假否定。
        return {
            label: t("chat.composerMeta.modelSourceResolving"),
            bound: true,
            source: "loading",
            inCatalog: null as boolean | null,
            title: t("chat.composerMeta.modelSourceResolving"),
            ariaLabel: t("chat.composerMeta.modelSourceResolving"),
            className:
                "hidden min-w-0 max-w-96 items-center truncate rounded-md bg-muted/60 px-2 py-1 text-[11px] text-muted-foreground sm:inline-flex hover:bg-muted",
        };
    }

    if (resolved.status === "unavailable") {
        // 读不到来源 ≠ 没有来源：名册/主体默认读取失败时，CP 仍可能照常解析并发送。
        // 这里绝不画成「未绑定」（那是假否定），也不冒充某个具体来源（那是猜）。
        const hint = t("chat.composerMeta.modelSourceUnknownHint");
        const unknownLabel = t("chat.composerMeta.modelSourceUnknown");
        return {
            label: unknownLabel,
            bound: false,
            source: "unknown",
            inCatalog: null as boolean | null,
            title: `${unknownLabel} · ${hint} ${t("chat.composerMeta.modelChangeHint")}`,
            ariaLabel: `${unknownLabel}. ${hint} ${t("chat.composerMeta.modelChangeHint")}`,
            className:
                "hidden min-w-0 max-w-96 items-center truncate rounded-md border border-dashed border-muted-foreground/40 px-2 py-1 text-[11px] text-muted-foreground sm:inline-flex hover:bg-muted",
        };
    }

    const sourceLabel = t(MODEL_SOURCE_LABEL_KEYS[resolved.source]);
    if (resolved.source !== "none" && resolved.provider && resolved.model) {
        const label = [resolved.provider, resolved.model].filter(Boolean).join(" · ");
        const outOfCatalog = resolved.inDiscoveredList === false;
        const parts = [label, sourceLabel];
        if (outOfCatalog) parts.push(t("chat.composerMeta.modelOutOfCatalogBadge"));
        const responders = (props.responderNames ?? []).filter(Boolean);
        const multi = responders.length > 1;
        const chipLabel = multi
            ? `${t("chat.composerMeta.model")}：${t("chat.composerMeta.modelMultiResponder", {
                  count: responders.length,
              })}`
            : `${t("chat.composerMeta.model")}：${parts.join(" · ")}`;
        const title = [
            t("chat.composerMeta.modelSourceHint", { source: sourceLabel, model: label }),
            t("chat.composerMeta.modelPrimaryHint"),
            multi
                ? t("chat.composerMeta.modelMultiResponderHint", {
                      count: responders.length,
                      names: responders.join("、"),
                  })
                : "",
            outOfCatalog ? t("chat.composerMeta.modelOutOfCatalogHint") : "",
            t("chat.composerMeta.modelChangeHint"),
        ]
            .filter(Boolean)
            .join(" ");
        return {
            label: chipLabel,
            bound: true,
            source: resolved.source,
            inCatalog: resolved.inDiscoveredList,
            title,
            ariaLabel: `${chipLabel}。${t("chat.composerMeta.modelPrimaryHint")} ${t("chat.composerMeta.modelChangeHint")}`,
            // task-1366：正常态不再占一行 —— 日常入口由会话配置页签承载，这里只留警示态。
            className: "hidden",
        };
    }

    const copy = issueCopy.value;
    const checking = modelIssue.value === "checking";
    const unknown = modelIssue.value === "unknown";
    return {
        label: copy.label,
        bound: checking,
        source: modelIssue.value,
        inCatalog: null as boolean | null,
        title: `${copy.label} ${copy.hint}`,
        ariaLabel: `${copy.label}. ${copy.hint}`,
        className: checking
            ? "hidden min-w-0 max-w-96 items-center truncate rounded-md bg-muted/60 px-2 py-1 text-[11px] text-muted-foreground sm:inline-flex hover:bg-muted"
            : unknown
              ? "hidden min-w-0 max-w-96 items-center truncate rounded-md border border-dashed border-muted-foreground/40 px-2 py-1 text-[11px] text-muted-foreground sm:inline-flex hover:bg-muted"
              : "hidden min-w-0 max-w-96 items-center truncate rounded-md border border-dashed border-amber-500/60 bg-amber-500/10 px-2 py-1 text-[11px] text-amber-700 sm:inline-flex hover:bg-amber-500/20 dark:text-amber-300",
    };
});

const open = ref(false);

/** 弹窗里的「生效模型」行；与 chip 用同一份解析结果，不重新计算。 */
const dialogModel = computed(() => {
    const resolved = source.value;
    if (resolved.status === "loading") return t("chat.composerMeta.modelSourceResolving");
    if (resolved.status === "unavailable") return t("chat.composerMeta.modelSourceUnknown");
    if (resolved.source === "none") return issueCopy.value.label;
    return [resolved.provider, resolved.model].filter(Boolean).join(" · ");
});

const dialogSource = computed(() => {
    const resolved = source.value;
    if (resolved.status !== "ready") return t("chat.composerMeta.modelSourceNone");
    return t(MODEL_SOURCE_LABEL_KEYS[resolved.source]);
});

/** 来源说明只用既有 `chat.composerMeta.*` 文案键（新增键会撑大已在基线内的 `chat.ts`）。 */
const dialogHint = computed(() => {
    const resolved = source.value;
    if (resolved.status === "loading") return t("chat.composerMeta.modelSourceResolving");
    if (resolved.status === "unavailable") return t("chat.composerMeta.modelSourceUnknownHint");
    if (resolved.source === "none") return issueCopy.value.hint;
    if (resolved.inDiscoveredList === false) return t("chat.composerMeta.modelOutOfCatalogHint");
    return t("chat.composerMeta.modelPrimaryHint");
});

function openDialog(): void {
    open.value = true;
}

function openSettings(): void {
    open.value = false;
    const fallback = () => props.onOpenSettings?.();
    if (router?.push) {
        void router.push(settingsTarget.value).catch(fallback);
    } else {
        fallback();
    }
}
</script>

<template>
    <button
        type="button"
        :class="chip.className"
        data-testid="composer-model-chip"
        :data-bound="chip.bound ? 'true' : 'false'"
        :data-source="chip.source"
        :data-in-catalog="chip.inCatalog === null ? 'unknown' : chip.inCatalog ? 'true' : 'false'"
        :aria-label="chip.ariaLabel"
        :title="chip.title"
        @click="openDialog"
    >
        {{ chip.label }}
    </button>

    <Dialog v-model:open="open">
        <DialogContent data-testid="composer-model-source-dialog" width="form">
            <DialogHeader>
                <DialogTitle>{{ t("chat.composerMeta.model") }}</DialogTitle>
                <DialogDescription>{{ dialogHint }}</DialogDescription>
            </DialogHeader>
            <p
                class="break-all text-sm font-medium"
                data-testid="composer-model-source-dialog-model"
            >
                {{ dialogModel }}
            </p>
            <p class="break-all text-sm text-muted-foreground">
                <span data-testid="composer-model-source-dialog-source">{{
                    t("chat.composerMeta.modelSourceHint", {
                        source: dialogSource,
                        model: dialogModel,
                    })
                }}</span>
            </p>
            <DialogFooter>
                <Button variant="outline" @click="open = false">
                    {{ t("common.close") }}
                </Button>
                <Button
                    data-testid="composer-model-source-dialog-open-settings"
                    @click="openSettings"
                >
                    {{ t("chat.composerMeta.modelChangeHint") }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
