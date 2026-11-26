<script setup lang="ts">
import { useI18n } from "vue-i18n";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../components/ui/collapsible";

/**
 * task-1133 要求 1（A-06/F26）：工作区 ID / 原始执行后端的「技术详情」折叠块。
 *
 * <p>折叠态由 reka `Presence` 卸载内容 ⇒ 首屏 DOM 里既没有 36 位 UUID，也没有
 * `windows-mxc` 这类原始标识。抽成组件是因为设置页可编辑/只读两种形态都要同一块，
 * 复制两份会让「首屏不留 UUID」这条判据有两个维护点。</p>
 */
defineProps<{
    workspaceId: string;
    executionMode: string | null | undefined;
}>();

const { t } = useI18n();
</script>

<template>
    <Collapsible data-testid="ws-settings-technical">
        <CollapsibleTrigger as-child>
            <button
                type="button"
                class="text-xs text-muted-foreground underline underline-offset-2"
                data-testid="ws-settings-technical-toggle"
            >
                {{ t("errors.technicalDetail") }}
            </button>
        </CollapsibleTrigger>
        <CollapsibleContent>
            <div class="mt-2 grid gap-2 text-xs sm:grid-cols-2">
                <span class="text-muted-foreground">{{ t("workspace.settingsId") }}</span>
                <span class="break-all font-mono" data-testid="ws-settings-technical-id">{{
                    workspaceId
                }}</span>
                <span class="text-muted-foreground">{{
                    t("workspace.settingsExecutionMode")
                }}</span>
                <span
                    class="break-all font-mono"
                    data-testid="ws-settings-technical-execution-mode"
                    >{{ executionMode || "—" }}</span
                >
            </div>
        </CollapsibleContent>
    </Collapsible>
</template>
