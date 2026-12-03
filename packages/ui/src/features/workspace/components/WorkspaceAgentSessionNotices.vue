<script setup lang="ts">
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
withDefaults(
    defineProps<{
        notice: ErrorPresentation | null;
        unavailableCopy?: string;
        unavailableActionLabel?: string;
        actionLabel: string;
        providerSetupRequired?: boolean;
        providerSettingsLabel?: string;
        technicalDetailLabel: string;
        errorCodeLabel: string;
    }>(),
    {
        unavailableCopy: "",
        unavailableActionLabel: "",
        providerSetupRequired: false,
        providerSettingsLabel: "",
    },
);

const emit = defineEmits<{
    manageAgents: [];
    recover: [];
    openProviderSettings: [];
}>();
</script>

<template>
    <div
        v-if="unavailableCopy"
        class="mx-4 mt-3 flex flex-wrap items-center gap-2 rounded-md border border-amber-500/40 bg-amber-500/5 px-3 py-2 text-xs text-amber-700"
        data-testid="workspace-agent-unavailable-hint"
    >
        <span>{{ unavailableCopy }}</span>
        <button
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
    >
        <p>{{ notice.copy }}</p>
        <button
            type="button"
            class="mt-2 rounded border border-amber-500/50 px-2 py-0.5"
            data-testid="workspace-agent-session-action"
            @click="emit('recover')"
        >
            {{ actionLabel }}
        </button>
        <button
            v-if="providerSetupRequired"
            type="button"
            class="mt-2 ml-2 rounded border border-amber-500/50 px-2 py-0.5"
            data-testid="workspace-agent-provider-settings"
            @click="emit('openProviderSettings')"
        >
            {{ providerSettingsLabel }}
        </button>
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
