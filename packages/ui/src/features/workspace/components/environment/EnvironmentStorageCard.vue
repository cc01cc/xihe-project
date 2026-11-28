<script setup lang="ts">
import { useI18n } from "vue-i18n";
import type { WorkspaceEnvironment } from "../../../../types";
import {
    Collapsible,
    CollapsibleContent,
    CollapsibleTrigger,
} from "../../../../components/ui/collapsible";
import { Copy } from "@lucide/vue";
import { Button } from "../../../../components/ui/button";
import { toast } from "vue-sonner";

/**
 * EnvironmentStorageCard — 存储卡片（后端 / 副本模式 / storageRef / 物理目录）。
 *
 * <p>task-1069 从 `pages/WorkspaceEnvironmentView.vue` 的 865–912 行逐字搬移。</p>
 *
 * <p>枚举文案仍由调用方算好传入（`storageBackendText` / `storageModeText`），本组件只管
 * 排版；`disclosedHostPath` 的权限判定留在父视图的 `lib/hostPathDisclosure` 链路上 ——
 * 同一规则不许有第二个求值点（task-51 / batch-02）。这也是它**不是**自己调 `useEnvironmentLabels`
 * 的原因：那会把「谁有权看物理路径」的判定距离拉长。</p>
 */
defineProps<{
    environment: WorkspaceEnvironment;
    disclosedHostPath: string | null;
    storageBackendText: string;
    storageModeText: string;
    storageModeFrozen: boolean;
}>();

const { t } = useI18n();

async function copyHostPath(path: string): Promise<void> {
    try {
        await navigator.clipboard.writeText(path);
        toast.success(t("common.shortIdCopiedShort"));
    } catch {
        toast.error(t("common.shortIdCopyFailed"));
    }
}
</script>

<template>
    <article class="rounded-lg border bg-card/50 p-5">
        <h2 class="font-medium">{{ t("workspace.environmentStorageTitle") }}</h2>
        <dl class="mt-4 grid gap-x-8 gap-y-4 text-sm sm:grid-cols-2">
            <div class="min-w-0">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("workspace.environmentFieldBackend") }}
                </dt>
                <dd class="mt-1 font-medium" data-testid="workspace-environment-storage-backend">
                    {{ storageBackendText }}
                </dd>
            </div>
            <div class="min-w-0">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("workspace.environmentFieldStorageMode") }}
                </dt>
                <dd class="mt-1 font-medium" data-testid="workspace-environment-storage-mode">
                    {{ storageModeText }}
                    <p
                        v-if="storageModeFrozen"
                        data-testid="workspace-environment-storage-mode-frozen"
                        class="mt-1 text-xs text-muted-foreground"
                    >
                        {{ t("workspace.managedImportFrozen") }}
                    </p>
                </dd>
            </div>
            <div
                v-if="disclosedHostPath"
                data-testid="workspace-host-path"
                class="min-w-0 sm:col-span-2"
            >
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("workspace.environmentFieldHostPath") }}
                </dt>
                <dd class="mt-1 flex min-w-0 items-center gap-2">
                    <code
                        class="min-w-0 flex-1 truncate font-mono text-xs"
                        :title="disclosedHostPath"
                        data-testid="workspace-host-path-value"
                    >
                        {{ disclosedHostPath }}
                    </code>
                    <Button
                        variant="ghost"
                        size="icon"
                        class="size-7 shrink-0"
                        :aria-label="t('workspace.environmentFieldHostPath')"
                        :title="t('workspace.environmentFieldHostPath')"
                        data-testid="workspace-host-path-copy"
                        @click="copyHostPath(disclosedHostPath)"
                    >
                        <Copy class="size-3.5" aria-hidden="true" />
                    </Button>
                </dd>
            </div>
        </dl>
        <!--
            task-1133 要求 1（A-06/F26）：`引用` 是裸 UUID，首屏不再直出；
            原值收进「技术详情」，折叠态不渲染节点。
        -->
        <Collapsible data-testid="workspace-environment-storage-technical">
            <CollapsibleTrigger as-child>
                <button
                    type="button"
                    class="text-xs text-muted-foreground underline underline-offset-2"
                    data-testid="workspace-environment-storage-technical-toggle"
                >
                    {{ t("errors.technicalDetail") }}
                </button>
            </CollapsibleTrigger>
            <CollapsibleContent>
                <dl class="mt-3 grid gap-2 text-sm sm:grid-cols-2">
                    <div class="min-w-0">
                        <dt class="shrink-0 text-muted-foreground">
                            {{ t("workspace.environmentFieldStorageRef") }}
                        </dt>
                        <dd
                            class="mt-1 truncate font-mono text-xs"
                            :title="environment.storageRef"
                            data-testid="workspace-environment-storage-ref"
                        >
                            {{ environment.storageRef }}
                        </dd>
                    </div>
                </dl>
            </CollapsibleContent>
        </Collapsible>
    </article>
</template>
