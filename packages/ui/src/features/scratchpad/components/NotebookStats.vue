<script setup lang="ts">
import { useI18n } from "vue-i18n";

const props = defineProps<{
    stats: {
        lines: number;
        nonEmptyLines: number;
        paragraphs: number;
        codePoints: number;
        utf8Bytes: number;
    };
    expiresAt: string | null;
}>();

const { t } = useI18n();
const formatNumber = (value: number) => new Intl.NumberFormat().format(value);
const formatDate = (value: string | null) =>
    value
        ? new Intl.DateTimeFormat(undefined, { dateStyle: "medium", timeStyle: "short" }).format(
              new Date(value),
          )
        : t("workspaceNav.scratchpadPage.neverExpires");
</script>

<template>
    <dl
        class="grid grid-cols-2 gap-3 rounded-xl border bg-card p-4 text-sm sm:grid-cols-3 lg:grid-cols-6"
        data-testid="scratchpad-stats"
    >
        <div>
            <dt class="text-xs text-muted-foreground">
                {{ t("workspaceNav.scratchpadPage.statLines") }}
            </dt>
            <dd class="font-medium">{{ props.stats.lines }}</dd>
        </div>
        <div>
            <dt class="text-xs text-muted-foreground">
                {{ t("workspaceNav.scratchpadPage.statNonEmptyLines") }}
            </dt>
            <dd class="font-medium">{{ props.stats.nonEmptyLines }}</dd>
        </div>
        <div>
            <dt class="text-xs text-muted-foreground">
                {{ t("workspaceNav.scratchpadPage.statParagraphs") }}
            </dt>
            <dd class="font-medium">{{ props.stats.paragraphs }}</dd>
        </div>
        <div>
            <dt class="text-xs text-muted-foreground">
                {{ t("workspaceNav.scratchpadPage.statCodePoints") }}
            </dt>
            <dd class="font-medium">{{ formatNumber(props.stats.codePoints) }}</dd>
        </div>
        <div>
            <dt class="text-xs text-muted-foreground">
                {{ t("workspaceNav.scratchpadPage.statUtf8Bytes") }}
            </dt>
            <dd class="font-medium">{{ formatNumber(props.stats.utf8Bytes) }}</dd>
        </div>
        <div>
            <dt class="text-xs text-muted-foreground">
                {{ t("workspaceNav.scratchpadPage.statExpires") }}
            </dt>
            <dd class="font-medium">{{ formatDate(props.expiresAt) }}</dd>
        </div>
    </dl>
</template>
