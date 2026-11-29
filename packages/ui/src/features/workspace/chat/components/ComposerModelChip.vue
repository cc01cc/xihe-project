<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRouter } from "vue-router";
import { useConfigStore } from "../../../../stores/config";
import { useAuthStore } from "../../../../stores/auth";
import { useSessionParticipantsStore } from "../../stores/sessionParticipants";
import { primaryAgentPrincipalId } from "../modelDisplay";
import type { SessionParticipantView } from "../../../../types/participant";
import { logger } from "../../../../lib/logger";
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
    /**
     * task-1476：本次显式选中的 TO 参与者 id（父层 `activeToTargetIds`）。连接状态按**会话参与者**
     * 逐个求值，需要 id 才能从名册拿到各自智能体的模型绑定；不传则回落到默认 PRIMARY 智能体。
     */
    responderIds?: string[];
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

/**
 * task-1476（用户 2026-11-28 更正）：连接状态**按会话参与者逐个求值**，不读工作区 provider
 * 连接列表。每个参与者对应一个智能体，其「连接」落到该智能体的模型绑定
 * （参与者 view 的 `defaultModelProvider` / `defaultModelName`，CP `SessionParticipantView` 投影）。
 *
 * <p>作答者集合 = 显式 TO 里的 AGENT（`responderIds`，父层已按候选过滤）或默认的 PRIMARY
 * AGENT（与 CP `admissionPrincipalId` 同口径，见 `primaryAgentPrincipalId`）。会话没有参与者、
 * 或没有任何作答智能体时，整枚 chip 不渲染（空态由输入区那行「本会话还没有智能体」承载）。</p>
 */
const participantsStore = useSessionParticipantsStore();

function hasModelBinding(participant: SessionParticipantView): boolean {
    return Boolean(
        (participant.defaultModelProvider ?? "").trim() &&
        (participant.defaultModelName ?? "").trim(),
    );
}

const responderAgents = computed<SessionParticipantView[]>(() => {
    const parts = participantsStore.participants ?? [];
    const explicit = new Set(props.responderIds);
    const primaryId = primaryAgentPrincipalId(parts);
    const chosen =
        explicit.size > 0
            ? parts.filter((item) => explicit.has(item.participantId))
            : parts.filter((item) => primaryId !== null && item.principalId === primaryId);
    return chosen.filter((item) => item.principalKind === "AGENT" && !item.disabledAt);
});

/** 没有参与者、或没有任何作答智能体 ⇒ 不求值、不显示连接状态。 */
const hasRecipient = computed(() => responderAgents.value.length > 0);

/** 聚合：哪些作答智能体**没有模型绑定**（这就是「连接未就绪」在这套口径下的实际含义）。 */
const unboundResponders = computed(() =>
    responderAgents.value.filter((item) => !hasModelBinding(item)),
);

const chatConnections = computed(() =>
    configStore.providerConnections.filter((item) => item.operation === "chat"),
);

const modelAvailability = computed<"loading" | "unknown" | "none" | "unready" | "ready">(() => {
    if (!configStore.providerConnectionsLoaded) {
        return configStore.providerConnectionsError ? "unknown" : "loading";
    }
    if (chatConnections.value.length === 0) return "none";
    return chatConnections.value.some((item) => item.enabled && item.status === "READY")
        ? "ready"
        : "unready";
});

watch(
    () => unboundResponders.value.length > 0,
    (needsAvailability) => {
        if (
            !needsAvailability ||
            configStore.providerConnectionsLoaded ||
            configStore.providerConnectionsError
        )
            return;
        void configStore.loadProviderConnections().catch((cause: unknown) => {
            logger.warn("Failed to load provider connections for composer status", cause);
        });
    },
    { immediate: true },
);

const chipState = computed<
    "loading" | "unknown" | "no-connection" | "connection-unready" | "agent-unbound"
>(() => {
    if (unboundResponders.value.length === 0) return "loading";
    if (modelAvailability.value === "unknown") return "unknown";
    if (modelAvailability.value === "none") return "no-connection";
    if (modelAvailability.value === "unready") return "connection-unready";
    if (modelAvailability.value === "loading") return "loading";
    return "agent-unbound";
});

const STATUS_COPY = {
    unknown: {
        label: "chat.composerMeta.modelConnectionUnknown",
        hint: "chat.composerMeta.modelConnectionUnknownHint",
    },
    "no-connection": {
        label: "chat.composerMeta.modelNoConnection",
        hint: "chat.composerMeta.modelNoConnectionHint",
    },
    "connection-unready": {
        label: "chat.composerMeta.modelConnectionUnready",
        hint: "chat.composerMeta.modelConnectionUnreadyHint",
    },
    "agent-unbound": {
        label: "chat.composerMeta.modelAgentUnbound",
        hint: "chat.composerMeta.modelAgentUnboundHint",
    },
} as const;

/**
 * task-1582：连接类告警只改 CTA 目标，不动文案判定。
 *
 * <p>连接未就绪 / 无连接时优先落到**那条连接**：连接 id 只在能唯一确定时带上，
 * 依次取会话级绑定（`getChatModelSource` 的 provider/model 对 `providerConnections`
 * 的唯一命中）或作答智能体自己的模型绑定。匹配先用 `providerId`，同 provider 多条时
 * 再用 `manualModels` 收窄；远端发现下 `manualModels` 为空自然不唯一。不按 label 猜，
 * 多条候选 ⇒ 退回页面级，不发明 id。</p>
 */
function uniqueConnectionId(provider: string, model: string): string | null {
    const trimmedProvider = provider.trim();
    if (!trimmedProvider) return null;
    const candidates = chatConnections.value.filter((item) => item.providerId === trimmedProvider);
    if (candidates.length === 0) return null;
    if (candidates.length === 1) return candidates[0]!.id;

    const trimmedModel = model.trim();
    if (!trimmedModel) return null;
    const matches = candidates.filter((item) => (item.manualModels ?? []).includes(trimmedModel));
    return matches.length === 1 ? matches[0]!.id : null;
}

const boundConnectionId = computed(() =>
    uniqueConnectionId(source.value.provider ?? "", source.value.model ?? ""),
);

const responderConnectionId = computed(() => {
    const agents = unboundResponders.value;
    if (agents.length === 0) return null;
    let resolved: string | null = null;
    for (const agent of agents) {
        const id = uniqueConnectionId(
            agent.defaultModelProvider ?? "",
            agent.defaultModelName ?? "",
        );
        if (!id || (resolved && resolved !== id)) return null;
        resolved = id;
    }
    return resolved;
});

const connectionTargetId = computed(() => boundConnectionId.value ?? responderConnectionId.value);

const settingsTarget = computed(() => {
    if (chipState.value === "agent-unbound") return { path: "/members" };
    const targetId =
        chipState.value === "no-connection" || chipState.value === "connection-unready"
            ? connectionTargetId.value
            : null;
    return {
        path: "/settings/instance/model-config",
        ...(targetId ? { query: { connection: targetId } } : {}),
    };
});

const MODEL_SOURCE_LABEL_KEYS = {
    session: "chat.composerMeta.modelSourceSession",
    "agent-principal": "chat.composerMeta.modelSourcePrincipal",
    "llm-profile": "chat.composerMeta.modelSourceProfile",
    none: "chat.composerMeta.modelSourceNone",
} as const;

interface ChipState {
    label: string;
    bound: boolean;
    source: string;
    inCatalog: boolean | null;
    title: string;
    ariaLabel: string;
    className: string;
}

const HIDDEN_CHIP: ChipState = {
    label: "",
    bound: true,
    source: "none",
    inCatalog: null,
    title: "",
    ariaLabel: "",
    className: "hidden",
};

const WARN_CHIP_CLASS =
    "hidden min-w-0 max-w-96 items-center truncate rounded-md border border-dashed border-amber-500/60 bg-amber-500/10 px-2 py-1 text-[11px] text-amber-700 sm:inline-flex hover:bg-amber-500/20 dark:text-amber-300";

const chip = computed<ChipState>(() => {
    // 没有参与者 / 没有任何作答智能体 ⇒ 不显示任何连接状态（空态由输入区那行承载）。
    if (!hasRecipient.value) return HIDDEN_CHIP;

    const state = chipState.value;
    if (state === "loading") return HIDDEN_CHIP;

    // 按参与者逐个求值后聚合：列出没有模型绑定的作答智能体，**点名对象**。
    const unbound = unboundResponders.value;
    const copy = STATUS_COPY[state];
    const baseLabel = t(copy.label);
    const names =
        state === "agent-unbound"
            ? unbound
                  .map((item) => item.displayName ?? item.principalId)
                  .filter(Boolean)
                  .join("、")
            : "";
    const label = names ? `${names} · ${baseLabel}` : baseLabel;
    const hint = t(copy.hint);

    return {
        label,
        bound: false,
        source: state,
        inCatalog: null,
        title: `${label} ${hint}`,
        ariaLabel: `${label}. ${hint}`,
        className: WARN_CHIP_CLASS,
    };
});

const open = ref(false);

/** 弹窗里的「生效模型」行：优先会话级来源解析，退回作答智能体的模型绑定。 */
const dialogModel = computed(() => {
    const resolved = source.value;
    if (resolved.status === "loading") return t("chat.composerMeta.modelSourceResolving");
    if (resolved.status === "unavailable") return t("chat.composerMeta.modelSourceUnknown");
    if (resolved.source !== "none" && resolved.provider && resolved.model) {
        return [resolved.provider, resolved.model].filter(Boolean).join(" · ");
    }
    const bound = responderAgents.value
        .filter((item) => hasModelBinding(item))
        .map((item) =>
            [item.defaultModelProvider, item.defaultModelName].filter(Boolean).join(" · "),
        );
    return bound.join("、") || t("chat.composerMeta.modelSourceNone");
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
    if (chipState.value !== "loading") {
        return t(STATUS_COPY[chipState.value].hint);
    }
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
