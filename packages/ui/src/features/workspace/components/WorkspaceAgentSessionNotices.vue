<script setup lang="ts">
import { computed, onBeforeUnmount, ref } from "vue";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../components/ui/collapsible";
import type { ErrorPresentation } from "../../../lib/errorMessages";

/**
 * task-1751 P0-01：「工作区没有可用智能体」与「建会话失败」两块可解释通知。
 *
 * <p>缺陷形态：这两块原先只写在**会话分支**（`workspace-conversation` 列）里，而「新建会话」的
 * 两个入口（工作区根页的会话索引、索引空态按钮）都在**索引分支**渲染 ⇒ CP 的
 * `400 PROVIDER_REQUIRED` 只进 console/toast，屏幕上没有任何可见解释，用户读到的是「点了没反应」。</p>
 *
 * <p>修法是把呈现抽成组件，由索引分支与会话分支共同渲染：文案、错误码、技术详情与恢复动作
 * 只有一份实现，两个入口不可能各自漂移。本组件不自行取文案 —— 标签全部由调用方传入，
 * 与既有 i18n 口径一致。</p>
 */
const props = withDefaults(
    defineProps<{
        notice: ErrorPresentation | null;
        unavailableCopy?: string;
        unavailableActionLabel?: string;
        actionLabel: string;
        providerSettingsLabel?: string;
        providerSettingsHint?: string;
        canManageProviderConnections?: boolean;
        providerMemberHint?: string;
        providerMySettingsLabel?: string;
        providerRequestAdminLabel?: string;
        providerRequestAdminCopiedLabel?: string;
        providerViewAccessLabel?: string;
        providerMissingConnectionCopy?: string;
        providerAmbiguousConnectionCopy?: string;
        providerProfileConflictCopy?: string;
        unavailableActionVisible?: boolean;
        recoverActionVisible?: boolean;
        technicalDetailLabel: string;
        errorCodeLabel: string;
    }>(),
    {
        unavailableCopy: "",
        unavailableActionLabel: "",
        providerSettingsLabel: "",
        providerSettingsHint: "",
        canManageProviderConnections: false,
        providerMemberHint: "",
        providerMySettingsLabel: "",
        providerRequestAdminLabel: "",
        providerRequestAdminCopiedLabel: "",
        providerViewAccessLabel: "",
        providerMissingConnectionCopy: "",
        providerAmbiguousConnectionCopy: "",
        providerProfileConflictCopy: "",
        unavailableActionVisible: true,
        recoverActionVisible: true,
    },
);

const emit = defineEmits<{
    manageAgents: [];
    recover: [];
    openProviderSettings: [];
    openMySettings: [];
    viewMyAccess: [];
}>();

const providerSetupReason = computed<
    "missing-connection" | "ambiguous-connection" | "profile-conflict" | null
>(() => {
    const code = props.notice?.code;
    if (code === "PROVIDER_REQUIRED") return "missing-connection";
    if (code === "PROVIDER_CONNECTION_AMBIGUOUS") return "ambiguous-connection";
    if (code === "LLM_PROFILE_CONFLICT") return "profile-conflict";
    return null;
});

const displayCopy = computed(() => {
    if (!props.notice) return "";
    if (providerSetupReason.value === "missing-connection") {
        return props.providerMissingConnectionCopy || props.notice?.copy || "";
    }
    if (providerSetupReason.value === "ambiguous-connection") {
        return props.providerAmbiguousConnectionCopy || props.notice?.copy || "";
    }
    if (providerSetupReason.value === "profile-conflict") {
        return props.providerProfileConflictCopy || props.notice?.copy || "";
    }
    return props.notice?.copy || "";
});

const copied = ref(false);
let copiedResetTimer: ReturnType<typeof setTimeout> | null = null;

async function copyProviderRequest(): Promise<void> {
    if (!props.notice || typeof navigator === "undefined" || !navigator.clipboard?.writeText) {
        return;
    }
    const request = [
        props.providerMemberHint,
        props.providerSettingsHint,
        props.notice.code ? `${props.errorCodeLabel}: ${props.notice.code}` : "",
        displayCopy.value,
    ]
        .filter((line) => line.length > 0)
        .join("\n");
    try {
        await navigator.clipboard.writeText(request);
        copied.value = true;
        if (copiedResetTimer) clearTimeout(copiedResetTimer);
        copiedResetTimer = setTimeout(() => {
            copied.value = false;
        }, 2000);
    } catch {
        copied.value = false;
    }
}

function resetCopied(): void {
    copied.value = false;
}

onBeforeUnmount(() => {
    if (copiedResetTimer) clearTimeout(copiedResetTimer);
});
</script>

<template>
    <div
        v-if="unavailableCopy"
        class="mx-4 mt-3 flex flex-wrap items-center gap-2 rounded-md border border-amber-500/40 bg-amber-500/5 px-3 py-2 text-xs text-amber-700"
        data-testid="workspace-agent-unavailable-hint"
    >
        <span>{{ unavailableCopy }}</span>
        <button
            v-if="unavailableActionVisible"
            type="button"
            class="rounded border border-amber-500/50 px-2 py-0.5"
            data-testid="workspace-agent-unavailable-manage"
            @click="emit('manageAgents')"
        >
            {{ unavailableActionLabel }}
        </button>
    </div>

    <div
        v-if="notice"
        class="mx-4 mt-3 rounded-md border border-amber-500/40 bg-amber-500/5 px-3 py-2 text-xs text-amber-700"
        data-testid="workspace-agent-session-notice"
        role="alert"
        @keydown.esc="resetCopied"
    >
        <p>{{ displayCopy }}</p>
        <button
            v-if="recoverActionVisible"
            type="button"
            class="mt-2 rounded border border-amber-500/50 px-2 py-0.5"
            data-testid="workspace-agent-session-action"
            @click="emit('recover')"
        >
            {{ actionLabel }}
        </button>
        <button
            v-if="providerSetupReason && canManageProviderConnections"
            type="button"
            class="mt-2 ml-2 rounded border border-amber-500/50 px-2 py-0.5"
            data-testid="workspace-agent-provider-settings"
            @click="emit('openProviderSettings')"
        >
            {{ providerSettingsLabel }}
        </button>
        <div
            v-if="providerSetupReason && !canManageProviderConnections"
            class="mt-2 space-y-1"
            data-testid="workspace-agent-provider-member-guidance"
        >
            <p data-testid="workspace-agent-provider-member-hint">{{ providerMemberHint }}</p>
            <div class="flex flex-wrap items-center gap-2">
                <span
                    v-if="providerSettingsHint"
                    class="rounded border border-amber-500/40 bg-background/60 px-1.5 py-0.5 font-mono text-[11px] select-all"
                    data-testid="workspace-agent-provider-settings-path"
                >
                    {{ providerSettingsHint }}
                </span>
                <button
                    v-if="providerMySettingsLabel"
                    type="button"
                    class="rounded border border-amber-500/50 px-2 py-0.5"
                    data-testid="workspace-agent-provider-open-my-settings"
                    @click="emit('openMySettings')"
                >
                    {{ providerMySettingsLabel }}
                </button>
                <button
                    v-if="providerRequestAdminLabel"
                    type="button"
                    class="rounded border border-amber-500/50 px-2 py-0.5"
                    data-testid="workspace-agent-provider-request-admin"
                    @click="copyProviderRequest"
                >
                    {{ copied ? providerRequestAdminCopiedLabel : providerRequestAdminLabel }}
                </button>
                <button
                    v-if="providerViewAccessLabel"
                    type="button"
                    class="rounded border border-amber-500/50 px-2 py-0.5"
                    data-testid="workspace-agent-provider-view-access"
                    @click="emit('viewMyAccess')"
                >
                    {{ providerViewAccessLabel }}
                </button>
            </div>
        </div>
        <Collapsible v-if="notice.code || notice.technicalDetail">
            <CollapsibleTrigger as-child>
                <button
                    type="button"
                    class="mt-2 block rounded text-xs text-muted-foreground underline underline-offset-2"
                    data-testid="workspace-agent-session-detail-toggle"
                >
                    {{ technicalDetailLabel }}
                </button>
            </CollapsibleTrigger>
            <CollapsibleContent>
                <p v-if="notice.code" class="mt-1 text-xs text-muted-foreground">
                    {{ errorCodeLabel }}
                    <code
                        class="select-all rounded border bg-muted/40 px-1 py-0.5 font-mono text-[11px] text-foreground"
                    >
                        {{ notice.code }}
                    </code>
                </p>
                <pre
                    v-if="notice.technicalDetail"
                    class="mt-1 max-h-40 overflow-auto rounded border bg-muted/40 p-2 font-mono text-[11px] whitespace-pre-wrap break-all text-muted-foreground"
                    data-testid="workspace-agent-session-detail-body"
                    >{{ notice.technicalDetail }}</pre>
            </CollapsibleContent>
        </Collapsible>
    </div>
</template>
