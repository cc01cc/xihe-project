<script setup lang="ts">
import { computed } from "vue";
import { useI18n } from "vue-i18n";
import { ShieldAlert } from "@lucide/vue";
import { storeToRefs } from "pinia";
import { formatDateTime } from "../../../lib/dateFormat";
import { useAuthStore } from "../../../stores/auth";
import { shortId } from "../../../lib/shortId";
import { Badge } from "../../../components/ui/badge";
import type { SecurityAccessNotice } from "../useSecurityNotices";

const props = defineProps<{ row: SecurityAccessNotice }>();
const emit = defineEmits<{ read: [] }>();

const { t } = useI18n();
const { user } = storeToRefs(useAuthStore());

/**
 * 访问者只显示治理标识：
 * - 当前用户访问自己的资源时，名称来自本地登录态；
 * - 其他用户走短 ID，不额外请求成员/账号目录（那会把通知页变成账号枚举面）。
 */
const actorLabel = computed(() =>
    props.row.actorUserId === user.value?.id
        ? user.value.name ||
          user.value.username ||
          user.value.email ||
          shortId(props.row.actorUserId)
        : shortId(props.row.actorUserId),
);

/**
 * 服务端枚举按字符串映射，未知值落中性兜底（task-2070/1999）：
 * `task-2010` 会把 resourceType 从 `scratchpad_note` 切到 `scratchpad_notebook`，
 * 写死封闭 union 会让上游切换时整行消失。
 */
const notificationTypeLabel = computed(() => {
    switch (props.row.notificationType) {
        case "agent_owner_access":
            return t("userQuestions.securityAccess.notificationAgentOwner");
        case "instance_admin_access":
            return t("userQuestions.securityAccess.notificationInstanceAdmin");
        default:
            return t("userQuestions.securityAccess.notificationUnknown");
    }
});

const resourceTypeLabel = computed(() => {
    switch (props.row.resourceType) {
        case "memory":
            return t("userQuestions.securityAccess.resourceMemory");
        case "calendar_event":
            return t("userQuestions.securityAccess.resourceCalendarEvent");
        // 旧多便签值与单文档新值是同一个用户语义资源：两者都渲染为「临时记事本」。
        case "scratchpad_note":
        case "scratchpad_notebook":
            return t("userQuestions.securityAccess.resourceScratchpadNotebook");
        default:
            return t("userQuestions.securityAccess.resourceUnknown");
    }
});

const resultLabel = computed(() =>
    props.row.result === "allowed"
        ? t("userQuestions.securityAccess.resultAllowed")
        : t("userQuestions.securityAccess.resultUnknown"),
);

/** 顶部与元数据行共用同一次格式化结果，避免同一时刻两个时钟读数。 */
const accessedAtLabel = computed(() => formatDateTime(props.row.accessedAt));
</script>

<template>
    <article
        class="flex flex-col gap-1.5 rounded-md border border-border/60 p-3 text-sm"
        :data-testid="`notifications-security-access-${row.id}`"
        :data-resource-type="row.resourceType"
        @click="emit('read')"
    >
        <div class="flex flex-wrap items-start justify-between gap-2">
            <div class="flex min-w-0 flex-wrap items-center gap-1.5">
                <Badge
                    variant="outline"
                    class="shrink-0 text-[11px] text-muted-foreground"
                    data-testid="notifications-security-access-type"
                >
                    {{ resourceTypeLabel }}
                </Badge>
                <span class="min-h-5 min-w-0 text-sm font-medium break-words">
                    <ShieldAlert class="mr-1 inline size-3.5 shrink-0" aria-hidden="true" />
                    {{ notificationTypeLabel }}
                </span>
            </div>
            <span class="shrink-0 text-xs tabular-nums text-muted-foreground">
                {{ formatDateTime(row.accessedAt) }}
            </span>
        </div>

        <p class="text-xs text-muted-foreground">
            <span>{{ t("userQuestions.securityAccess.actorLabel") }}</span>
            <span class="ml-1 text-foreground">{{ actorLabel }}</span>
            <template v-if="row.agentPrincipalId">
                <span class="mx-1.5">·</span>
                <span>{{ t("userQuestions.securityAccess.agentLabel") }}</span>
                <span class="ml-1 text-foreground">{{ shortId(row.agentPrincipalId) }}</span>
            </template>
        </p>

        <p class="text-xs break-words text-muted-foreground">
            <span>{{ t("userQuestions.securityAccess.resourceLabel") }}</span>
            <span class="ml-1 font-mono text-foreground">{{ row.resourceId }}</span>
        </p>

        <p class="text-xs break-words">
            <span class="text-muted-foreground">{{
                t("userQuestions.securityAccess.reasonLabel")
            }}</span>
            <span class="ml-1">{{ row.reason }}</span>
        </p>

        <div
            class="flex flex-wrap items-center gap-2 text-[11px] text-muted-foreground"
            data-testid="notifications-security-access-meta"
        >
            <span>{{ t("userQuestions.securityAccess.resultLabel") }}</span>
            <span>{{ resultLabel }}</span>
            <span class="mx-0.5">·</span>
            <span>{{ t("userQuestions.securityAccess.accessedAt") }}</span>
            <span>{{ accessedAtLabel }}</span>
        </div>
    </article>
</template>
