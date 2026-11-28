<script setup lang="ts">
/**
 * task-1411：`model-config` 合并域的「模型提供方」分区。
 *
 * <p>从 `ConfigLayerPanels.vue` 抽出（该文件已超 file-size error 阈值，合并域又必须加两段面板）：
 * 本组件只承载 ProviderHub + 来源摘要，保存与 dirty 汇总仍由父组件统一收口 —— 抽的是版式，
 * 不是数据流（ProviderHub 自己走既有 PUT 面，父组件只接 dirty）。</p>
 */
import { useI18n } from "vue-i18n";
import ProviderHub from "./ProviderHub.vue";
import SettingsSectionCard from "./SettingsSectionCard.vue";

defineProps<{
    /** ProviderHub 只允许 instance / user 两层。 */
    layer: "instance" | "user";
    readonly: boolean;
    ownCredentialNote: boolean;
}>();

const emit = defineEmits<{ dirty: [boolean] }>();
const { t } = useI18n();
</script>

<template>
    <SettingsSectionCard
        :title="t('settings.ia.modelSectionConnections')"
        :description="t('settings.ia.modelSectionConnectionsHint')"
        :kicker="t('settings.providerPartitionKicker')"
        collapsible
        title-test-id="provider-hub-section-title"
        data-testid="provider-partition"
        body-class="space-y-3"
    >
        <ProviderHub
            :layer="layer"
            :scope="layer === 'instance' ? 'INSTANCE' : 'USER'"
            :readonly="readonly"
            @dirty="emit('dirty', $event)"
        />
        <!-- task-1453：域级远程汇总已删，只保留凭据归属这条行内提示。 -->
        <p
            v-if="layer !== 'instance' && ownCredentialNote"
            :data-testid="`config-source-own-credential-model-config`"
            class="text-xs text-muted-foreground"
        >
            {{ t("settings.configOwnCredentialNote") }}
        </p>
    </SettingsSectionCard>
</template>
