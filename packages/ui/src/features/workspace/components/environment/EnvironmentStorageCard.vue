<script setup lang="ts">
import { useI18n } from "vue-i18n";
import type { WorkspaceEnvironment } from "../../../../types";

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
</script>

<template>
    <article class="rounded-lg border p-5">
        <h2 class="font-medium">{{ t("workspace.environmentStorageTitle") }}</h2>
        <dl class="mt-4 space-y-3 text-sm">
            <div class="flex items-start justify-between gap-4">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("workspace.environmentFieldBackend") }}
                </dt>
                <dd data-testid="workspace-environment-storage-backend">
                    {{ storageBackendText }}
                </dd>
            </div>
            <div class="flex items-start justify-between gap-4">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("workspace.environmentFieldStorageMode") }}
                </dt>
                <dd data-testid="workspace-environment-storage-mode">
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
            <div class="flex items-start justify-between gap-4">
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("workspace.environmentFieldStorageRef") }}
                </dt>
                <dd class="break-all font-mono text-right">
                    {{ environment.storageRef }}
                </dd>
            </div>
            <div
                v-if="disclosedHostPath"
                data-testid="workspace-host-path"
                class="flex items-start justify-between gap-4"
            >
                <dt class="shrink-0 text-muted-foreground">
                    {{ t("workspace.environmentFieldHostPath") }}
                </dt>
                <dd class="break-all font-mono text-right">
                    {{ disclosedHostPath }}
                </dd>
            </div>
        </dl>
    </article>
</template>
