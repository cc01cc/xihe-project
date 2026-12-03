<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { CircleAlert, Info, LockKeyhole } from "@lucide/vue";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import {
    Tooltip,
    TooltipContent,
    TooltipProvider,
    TooltipTrigger,
} from "../../../components/ui/tooltip";

type ReasonIcon = "lock" | "info" | "alert" | "loading";

const { t } = useI18n();

const props = withDefaults(
    defineProps<{
        reason: string;
        testid: string;
        icon?: ReasonIcon;
        tone?: "default" | "danger";
    }>(),
    {
        icon: "lock",
        tone: "default",
    },
);

const colorClass = computed(() =>
    props.tone === "danger"
        ? "text-destructive hover:text-destructive/80 focus-visible:text-destructive"
        : "text-muted-foreground hover:text-foreground focus-visible:text-foreground",
);
</script>

<template>
    <TooltipProvider :delay-duration="0">
        <Tooltip>
            <TooltipTrigger as-child>
                <span
                    role="img"
                    tabindex="0"
                    :aria-label="t('orgMembers.reasonHintAria')"
                    :data-testid="testid"
                    class="inline-flex size-4 shrink-0 cursor-help items-center justify-center rounded-sm outline-none focus-visible:ring-2 focus-visible:ring-ring/50"
                    :class="colorClass"
                >
                    <CircleAlert v-if="icon === 'alert'" class="size-3.5" aria-hidden="true" />
                    <LoaderCircle
                        v-else-if="icon === 'loading'"
                        class="size-3.5"
                        aria-hidden="true"
                    />
                    <Info v-else-if="icon === 'info'" class="size-3.5" aria-hidden="true" />
                    <LockKeyhole v-else class="size-3.5" aria-hidden="true" />
                </span>
            </TooltipTrigger>
            <TooltipContent side="top" class="max-w-64 text-xs">{{ reason }}</TooltipContent>
        </Tooltip>
    </TooltipProvider>
</template>
