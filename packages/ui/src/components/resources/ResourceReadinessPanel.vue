<script setup lang="ts">
import { computed, onMounted, watch } from "vue";
import { useI18n } from "vue-i18n";
import { Bot, Plug, RefreshCw, Sparkles } from "@lucide/vue";
import MotionStateIcon from "../MotionStateIcon.vue";

import { useAuthStore } from "../../stores/auth";
import { Badge } from "../ui/badge";
import { Button } from "../ui/button";
import {
    PERMISSION_UNAVAILABLE_CODE,
    WORKSPACE_UNAVAILABLE_CODE,
    useResourceReadiness,
    type ResourceReadinessState,
} from "../../features/resources/readiness/useResourceReadiness";

/**
 * task-2134/task-2135: the first-run "what do I already have" projection.
 *
 * <p>This panel only renders what the existing read faces returned. A missing permission or a
 * failed request is shown as its own state instead of being rendered as "not installed" —
 * otherwise an outage would look like an empty instance.</p>
 */
const props = withDefaults(defineProps<{ compact?: boolean }>(), { compact: false });

const { t } = useI18n();
const auth = useAuthStore();
const { snapshot, loading, load } = useResourceReadiness();

function reload(): void {
    void load({
        workspaceId: auth.currentWorkspaceId,
        canManageInstance: auth.hasInstanceAdminCapability,
    });
}

onMounted(reload);
watch([() => auth.currentWorkspaceId, () => auth.hasInstanceAdminCapability], reload);

const skillItems = computed(() => snapshot.value.skills.items.slice(0, props.compact ? 4 : 8));
const hiddenSkillCount = computed(
    () => snapshot.value.skills.items.length - skillItems.value.length,
);

function stateLabel(state: ResourceReadinessState): string {
    if (state === "ready") return t("onboarding.resources.stateReady");
    if (state === "empty") return t("onboarding.resources.stateEmpty");
    if (state === "unavailable") return t("onboarding.resources.stateUnavailable");
    return t("onboarding.resources.stateUnreadable");
}

function stateVariant(state: ResourceReadinessState): "secondary" | "outline" | "destructive" {
    if (state === "ready") return "secondary";
    if (state === "unreadable") return "destructive";
    return "outline";
}

function failureText(state: ResourceReadinessState, code: string | null): string {
    if (!code) return "";
    if (state === "unavailable") return t("onboarding.resources.unavailable", { code });
    return t("onboarding.resources.readFailed", { code });
}

const agentSummary = computed(() => {
    const agents = snapshot.value.agents;
    if (agents.state === "unavailable" && agents.errorCode === WORKSPACE_UNAVAILABLE_CODE) {
        return t("onboarding.resources.agentNoWorkspace");
    }
    if (agents.state === "ready" && agents.defaultAgentName) {
        return t("onboarding.resources.agentSummary", {
            count: agents.total,
            name: agents.defaultAgentName,
        });
    }
    if (agents.state === "empty") return t("onboarding.resources.agentNone");
    return "";
});

const skillSummary = computed(() => {
    const skills = snapshot.value.skills;
    if (skills.state === "empty") return t("onboarding.resources.skillsNone");
    if (skills.state !== "ready") return "";
    const available = t("onboarding.resources.skillsSummary", { count: skills.available });
    const bound = skills.boundKnown
        ? t("onboarding.resources.skillsBound", { count: skills.boundCount })
        : t("onboarding.resources.skillsBindingUnknown");
    return `${available} · ${bound}`;
});

const mcpSummary = computed(() => {
    const mcp = snapshot.value.mcp;
    if (mcp.state === "unavailable" && mcp.errorCode === PERMISSION_UNAVAILABLE_CODE) {
        return t("onboarding.resources.mcpNoPermission");
    }
    if (mcp.state === "empty") return t("onboarding.resources.mcpNone");
    if (mcp.state !== "ready" && mcp.state !== "unreadable") return "";
    return t("onboarding.resources.mcpSummary", {
        catalog: mcp.catalog,
        installed: mcp.installed,
        enabled: mcp.enabled,
    });
});
</script>

<template>
    <section
        data-testid="resource-readiness"
        class="rounded-lg border bg-background"
        :class="compact ? 'p-3' : 'p-4'"
    >
        <div class="flex items-start justify-between gap-2">
            <div class="min-w-0">
                <h3 class="text-sm font-medium">{{ t("onboarding.resources.title") }}</h3>
                <p class="mt-1 text-xs leading-5 text-muted-foreground">
                    {{ t("onboarding.resources.subtitle") }}
                </p>
            </div>
            <Button
                variant="ghost"
                size="sm"
                data-testid="resource-readiness-refresh"
                :disabled="loading"
                :aria-label="t('onboarding.resources.refresh')"
                @click="reload"
            >
                <MotionStateIcon v-if="loading" state="running" size="size-3.5" />
                <RefreshCw v-else class="size-3.5" aria-hidden="true" />
            </Button>
        </div>

        <p
            v-if="loading"
            role="status"
            data-testid="resource-readiness-loading"
            class="mt-3 text-xs text-muted-foreground"
        >
            {{ t("onboarding.resources.loading") }}
        </p>
        <div v-else class="mt-3 space-y-2.5">
            <section
                data-testid="resource-readiness-agents"
                class="rounded-md border px-2.5 py-2"
                :aria-label="t('onboarding.resources.agents')"
            >
                <div class="flex items-center gap-2">
                    <Bot class="size-4 shrink-0 text-muted-foreground" aria-hidden="true" />
                    <h4 class="text-xs font-medium">{{ t("onboarding.resources.agents") }}</h4>
                    <Badge
                        :variant="stateVariant(snapshot.agents.state)"
                        class="ml-auto font-normal"
                    >
                        {{ stateLabel(snapshot.agents.state) }}
                    </Badge>
                </div>
                <p v-if="agentSummary" class="mt-1 text-xs text-muted-foreground">
                    {{ agentSummary }}
                </p>
                <p
                    v-if="snapshot.agents.errorCode"
                    data-testid="resource-readiness-agents-error"
                    class="mt-1 text-xs text-destructive"
                >
                    {{ failureText(snapshot.agents.state, snapshot.agents.errorCode) }}
                </p>
            </section>

            <section
                data-testid="resource-readiness-skills"
                class="rounded-md border px-2.5 py-2"
                :aria-label="t('onboarding.resources.skills')"
            >
                <div class="flex items-center gap-2">
                    <Sparkles class="size-4 shrink-0 text-muted-foreground" aria-hidden="true" />
                    <h4 class="text-xs font-medium">{{ t("onboarding.resources.skills") }}</h4>
                    <Badge
                        :variant="stateVariant(snapshot.skills.state)"
                        class="ml-auto font-normal"
                    >
                        {{ stateLabel(snapshot.skills.state) }}
                    </Badge>
                </div>
                <p v-if="skillSummary" class="mt-1 text-xs text-muted-foreground">
                    {{ skillSummary }}
                </p>
                <ul v-if="skillItems.length" class="mt-1.5 space-y-1">
                    <li
                        v-for="item in skillItems"
                        :key="item.skillId"
                        class="flex items-center gap-2 text-xs"
                    >
                        <span class="truncate" :title="item.name">{{ item.name }}</span>
                        <span
                            v-if="snapshot.skills.boundKnown"
                            class="ml-auto shrink-0 text-muted-foreground"
                        >
                            {{
                                item.bound
                                    ? t("onboarding.resources.bound")
                                    : t("onboarding.resources.available")
                            }}
                        </span>
                    </li>
                    <li
                        v-if="hiddenSkillCount > 0"
                        data-testid="resource-readiness-skills-more"
                        class="text-xs text-muted-foreground"
                    >
                        {{ t("onboarding.resources.more", { count: hiddenSkillCount }) }}
                    </li>
                </ul>
                <p
                    v-if="snapshot.skills.errorCode"
                    data-testid="resource-readiness-skills-error"
                    class="mt-1 text-xs text-destructive"
                >
                    {{ failureText(snapshot.skills.state, snapshot.skills.errorCode) }}
                </p>
            </section>

            <section
                data-testid="resource-readiness-mcp"
                class="rounded-md border px-2.5 py-2"
                :aria-label="t('onboarding.resources.mcp')"
            >
                <div class="flex items-center gap-2">
                    <Plug class="size-4 shrink-0 text-muted-foreground" aria-hidden="true" />
                    <h4 class="text-xs font-medium">{{ t("onboarding.resources.mcp") }}</h4>
                    <Badge :variant="stateVariant(snapshot.mcp.state)" class="ml-auto font-normal">
                        {{ stateLabel(snapshot.mcp.state) }}
                    </Badge>
                </div>
                <p v-if="mcpSummary" class="mt-1 text-xs text-muted-foreground">
                    {{ mcpSummary }}
                </p>
                <p
                    v-if="snapshot.mcp.errorCode"
                    data-testid="resource-readiness-mcp-error"
                    class="mt-1 text-xs text-destructive"
                >
                    {{ failureText(snapshot.mcp.state, snapshot.mcp.errorCode) }}
                </p>
            </section>
        </div>

        <p
            data-testid="resource-readiness-third-party-note"
            class="mt-3 text-xs leading-5 text-muted-foreground"
        >
            {{ t("onboarding.resources.thirdPartyNote") }}
        </p>
    </section>
</template>
