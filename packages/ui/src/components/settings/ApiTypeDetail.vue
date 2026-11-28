<script setup lang="ts">
/**
 * task-1363（D-1962 甲层）：连接详情的「接口类型」三行——技术标识、目录声明的 requestShape 原文、
 * 以及类型目录的边界说明（编译期资产，自定义走「复制为我的模板」，实例层不新建）。
 *
 * 单独成组件而不是写在 ProviderHub 里：ProviderHub 2835 行已在 file-size 的 error 阈值之上，
 * `--write-baseline` 对它直接 `E_ABSORB_OVER_ERROR`（超 error 只能拆小），故走「搬出行」而不是「涨行」。
 */
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { formatApiTypeTechnical } from "../../lib/apiTypeLabels";
import type { ApiInputType, ProviderConnection } from "../../types/providerConnection";

const props = withDefaults(
    defineProps<{
        connection: ProviderConnection;
        inputTypes: ApiInputType[];
        operationLabel: string;
        /** 外层已展示类型摘要时只渲染展开说明。 */
        showType?: boolean;
    }>(),
    { showType: true },
);

const { t } = useI18n();
const inputType = computed(() =>
    props.inputTypes.find(
        (item) =>
            item.apiTypeId === props.connection.apiTypeId &&
            item.version === props.connection.apiTypeVersion,
    ),
);
</script>

<template>
    <dd v-if="props.showType" data-testid="provider-connection-readonly-type" class="break-all">
        {{ formatApiTypeTechnical(connection.apiTypeId, connection.apiTypeVersion) }}
        · {{ operationLabel }}
    </dd>
    <dd
        v-if="inputType?.requestShape"
        data-testid="provider-connection-request-shape"
        class="mt-1 break-all text-xs text-muted-foreground"
    >
        {{ t("settings.providerHub.requestShapeLabel") }}: {{ inputType.requestShape }} ·
        {{ t("settings.providerHub.requestShapeNote") }}
    </dd>
    <dd
        data-testid="provider-connection-api-type-catalog-note"
        class="mt-1 break-all text-xs text-muted-foreground"
    >
        {{ t("settings.providerHub.apiTypeCatalogNote") }}
    </dd>
</template>
