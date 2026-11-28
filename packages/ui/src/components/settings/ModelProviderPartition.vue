<script setup lang="ts">
/**
 * task-1411：`model-config` 合并域的「模型提供方」分区。
 *
 * <p>从 `ConfigLayerPanels.vue` 抽出（该文件已超 file-size error 阈值，合并域又必须加两段面板）：
 * 本组件只承载 ProviderHub + 来源摘要，保存与 dirty 汇总仍由父组件统一收口 —— 抽的是版式，
 * 不是数据流（ProviderHub 自己走既有 PUT 面，父组件只接 dirty）。</p>
 */
import { useI18n } from "vue-i18n";
import { Card, CardContent, CardHeader, CardTitle } from "../ui/card";
import ProviderHub from "./ProviderHub.vue";
import ConfigSourceSummary from "./ConfigSourceSummary.vue";
import type { ConfigKeyMeta } from "../../stores/config";

defineProps<{
    /** ProviderHub 只允许 instance / user 两层。 */
    layer: "instance" | "user";
    readonly: boolean;
    meta: Record<string, ConfigKeyMeta>;
    ownCredentialNote: boolean;
}>();

const emit = defineEmits<{ dirty: [boolean] }>();
const { t } = useI18n();
</script>

<template>
    <Card class="mb-2 gap-0 py-0" data-testid="provider-partition">
        <CardHeader class="gap-1 bg-muted/30 px-4 py-3">
            <div class="text-xs font-medium tracking-wide text-muted-foreground">
                {{ t("settings.providerPartitionKicker") }}
            </div>
            <CardTitle>
                <h3 class="text-sm font-semibold" data-testid="provider-hub-section-title">
                    {{ t("settings.providerPartitionTitle") }}
                </h3>
            </CardTitle>
            <p class="text-xs text-muted-foreground">
                {{
                    layer === "instance"
                        ? t("settings.providerPartitionDescInstance")
                        : t("settings.providerPartitionDesc")
                }}
            </p>
        </CardHeader>
        <CardContent class="space-y-3 px-4 py-3">
            <ProviderHub
                :layer="layer"
                :scope="layer === 'instance' ? 'INSTANCE' : 'USER'"
                :readonly="readonly"
                @dirty="emit('dirty', $event)"
            />
            <ConfigSourceSummary
                v-if="layer !== 'instance'"
                domain="model-config"
                :layer="layer"
                :meta="meta"
                :own-credential-note="ownCredentialNote"
            />
        </CardContent>
    </Card>
</template>
