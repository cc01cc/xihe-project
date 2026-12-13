<script setup lang="ts">
import { computed } from "vue";
import { useT, widenTranslate } from "@/i18n/useT";
import type { ProviderConnection } from "../../types/providerConnection";
import { connectionDiscriminator, sameProviderConnectionCount } from "./providerHubUx";

/**
 * 同 Provider 多连接时的第二判别字段。
 *
 * <p>拆成独立子组件是为了不再把新 UI 塞进已经 5.7 倍超阈值的 `ProviderHub.vue`
 * （用户铁律：超长文件会放大并行冲突）。同 Provider 只有一条连接时不渲染，避免无谓加噪。</p>
 */
const props = defineProps<{
    connection: ProviderConnection;
    connections: ProviderConnection[];
}>();

const t = useT();
const visible = computed(
    () => sameProviderConnectionCount(props.connections, props.connection.providerId) > 1,
);
</script>

<template>
    <span v-if="visible" class="break-all" data-testid="provider-connection-discriminator">
        {{ connectionDiscriminator(widenTranslate(t), props.connection) }}
    </span>
</template>
