<script setup lang="ts">
import { useRuntimeT, useT } from "@/i18n/useT";
import { formatApiType } from "../../lib/apiTypeLabels";
import type { ConfigLayer } from "../../stores/config";
import type { RequestTemplate } from "./contextTemplatesModel";
import SettingsNavRow from "./SettingsNavRow.vue";

const props = defineProps<{
    readonly?: boolean;
    saving: boolean;
    layer: ConfigLayer;
    hasAvailableType: boolean;
    latest: readonly RequestTemplate[];
    builtinRows: readonly RequestTemplate[];
    builtinIds: ReadonlySet<string>;
    selectedId?: string;
}>();
const emit = defineEmits<{
    create: [];
    select: [item: RequestTemplate];
    selectBuiltin: [item: RequestTemplate];
    copy: [item: RequestTemplate];
}>();
const t = useT();
const runtimeT = useRuntimeT();

const statusLabel = (status: string | null | undefined) =>
    status === "published"
        ? t("resources.modelTemplates.statusPublished")
        : t("resources.modelTemplates.statusDraft");

function isBuiltinRow(item: RequestTemplate): boolean {
    return props.layer === "instance" && props.builtinIds.has(item.id);
}

function builtinBaseName(item: RequestTemplate): string {
    return formatApiType(item.apiTypeId, null, runtimeT);
}

function builtinDisplayName(item: RequestTemplate): string {
    return builtinBaseName(item) + t("resources.modelTemplates.builtinSuffix");
}

function templateDisplayName(item: RequestTemplate): string {
    return isBuiltinRow(item) ? builtinDisplayName(item) : item.name;
}
</script>

<template>
    <nav
        class="border-b p-2 md:border-b-0 md:border-r"
        :aria-label="t('resources.modelTemplates.editorTemplates')"
    >
        <button
            v-if="!readonly"
            type="button"
            data-testid="api-request-new"
            class="mb-2 w-full rounded-md border px-3 py-2 text-left text-sm disabled:opacity-60"
            :disabled="saving || !hasAvailableType"
            @click="emit('create')"
        >
            + {{ t("resources.modelTemplates.newTemplate") }}
        </button>
        <!-- 用户层也列出实例内置（只读），行级复制成自己的可编辑模板。 -->
        <div v-if="builtinRows.length" class="mb-2 space-y-1">
            <p class="px-3 text-sm font-semibold text-muted-foreground">
                {{ t("resources.modelTemplates.editorBuiltinSection") }}
            </p>
            <SettingsNavRow
                v-for="item in builtinRows"
                :key="`builtin-${item.id}`"
                plain
                :active="selectedId === item.id"
                class="hover:bg-muted"
                :class="{ 'bg-muted': selectedId === item.id }"
                :data-testid="`api-request-builtin-row-${item.id}`"
            >
                <button
                    type="button"
                    class="block w-full min-w-0 truncate rounded-md px-3 pb-0 pt-2 text-left text-sm"
                    :title="builtinDisplayName(item)"
                    @click="emit('selectBuiltin', item)"
                >
                    {{ builtinDisplayName(item) }}
                </button>
                <div class="flex items-center gap-1 px-3 pb-2">
                    <span class="min-w-0 flex-1 truncate text-sm text-muted-foreground"
                        >v{{ item.version }} · {{ statusLabel(item.status) }}</span
                    >
                    <button
                        v-if="!readonly"
                        type="button"
                        :data-testid="`api-request-copy-${item.id}`"
                        :title="t('resources.modelTemplates.editorCopyToMine')"
                        class="shrink-0 rounded border px-2 py-1 text-sm"
                        @click="emit('copy', item)"
                    >
                        {{ t("resources.modelTemplates.editorCopyToMine") }}
                    </button>
                </div>
            </SettingsNavRow>
        </div>
        <div class="space-y-1">
            <SettingsNavRow
                v-for="item in latest"
                :key="item.id"
                plain
                :active="selectedId === item.id"
                class="hover:bg-muted"
                :class="{ 'bg-muted': selectedId === item.id }"
                :data-testid="`api-request-row-${item.id}`"
            >
                <button
                    type="button"
                    class="block w-full min-w-0 truncate rounded-md px-3 pb-0 pt-2 text-left text-sm"
                    :title="templateDisplayName(item)"
                    @click="emit('select', item)"
                >
                    {{ templateDisplayName(item) }}
                </button>
                <div class="flex items-center gap-1 px-3 pb-2">
                    <span class="min-w-0 flex-1 truncate text-sm text-muted-foreground"
                        >v{{ item.version }} · {{ statusLabel(item.status) }}</span
                    >
                    <!-- 内置行保留只读，复制出新 id 的草稿；用户改副本而不是改内置。 -->
                    <button
                        v-if="isBuiltinRow(item) && !readonly"
                        type="button"
                        :data-testid="`api-request-copy-${item.id}`"
                        :title="t('resources.modelTemplates.editorCopyToMine')"
                        class="shrink-0 rounded border px-2 py-1 text-sm"
                        @click="emit('copy', item)"
                    >
                        {{ t("resources.modelTemplates.editorCopyToMine") }}
                    </button>
                </div>
            </SettingsNavRow>
        </div>
        <!--
            空态只说明「还没有模板」；新建入口统一收到列表头部的
            `api-request-new`，不再在空态里重复一枚 CTA。
        -->
        <div v-if="latest.length === 0" class="p-3" data-testid="api-request-empty">
            <p class="text-sm text-muted-foreground">
                {{ t("resources.modelTemplates.emptyTitle") }}
            </p>
        </div>
    </nav>
</template>
