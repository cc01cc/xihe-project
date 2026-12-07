<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { api, ApiError, request } from "../../../../composables/api";
import type { WorkspaceAgentBinding } from "../../../../composables/api";
import { logger } from "../../../../lib/logger";
import ShortIdText from "../../../../components/ShortIdText.vue";

/**
 * task-1918: the factual memory disclosure strip.
 *
 * <p>Owner comes from the existing governance read; the four-tier policy and partition come from the
 * single-principal read (same sources as task-1986). Memory retention has no wire field anywhere in
 * the current contract, so it is reported as "not declared" instead of inventing a number.</p>
 */
const props = defineProps<{
    workspaceId: string;
    agent: WorkspaceAgentBinding;
}>();
const { t } = useI18n();
const K = "workspace.";

type Partition = "principal" | "acting_user" | "workspace";
type Policy =
    | "owner_metadata_only"
    | "owner_content_with_consent"
    | "owner_content_always"
    | "break_glass_only";

interface Facts {
    owner: string | null;
    partition: Partition | null;
    policy: Policy | null;
}

const facts = ref<Facts | null>(null);
const state = ref<"idle" | "loading" | "ready" | "forbidden" | "failed">("idle");
let generation = 0;

function record(raw: unknown): Record<string, unknown> | null {
    return typeof raw === "object" && raw !== null && !Array.isArray(raw)
        ? (raw as Record<string, unknown>)
        : null;
}

function partitionOf(raw: unknown): Partition | null {
    return raw === "principal" || raw === "acting_user" || raw === "workspace" ? raw : null;
}

function policyOf(raw: unknown): Policy | null {
    return raw === "owner_metadata_only" ||
        raw === "owner_content_with_consent" ||
        raw === "owner_content_always" ||
        raw === "break_glass_only"
        ? raw
        : null;
}

async function load(): Promise<void> {
    const ticket = ++generation;
    state.value = "loading";
    facts.value = null;
    try {
        const query = new URLSearchParams({ workspaceId: props.workspaceId });
        const [governanceRaw, principalRaw] = await Promise.all([
            request<unknown>(
                `/agent-principals/${encodeURIComponent(props.agent.principalId)}/governance?${query.toString()}`,
            ),
            api.getAgentPrincipal(props.agent.principalId),
        ]);
        if (ticket !== generation) return;
        const governance = record(governanceRaw);
        const principal = record(principalRaw);
        if (!governance || !principal || typeof governance.ownerUserId !== "string") {
            throw new Error("governance/principal fact read is malformed");
        }
        facts.value = {
            owner: governance.ownerUserId,
            partition: partitionOf(principal.dataPartition),
            policy: policyOf(principal.contentVisibilityPolicy),
        };
        state.value = "ready";
    } catch (cause) {
        if (ticket !== generation) return;
        facts.value = null;
        if (cause instanceof ApiError && cause.problem.status === 403) {
            state.value = "forbidden";
            return;
        }
        logger.warn("Load agent memory disclosure failed", cause);
        state.value = "failed";
    }
}

watch(
    () => [props.agent.principalId, props.workspaceId] as const,
    () => void load(),
    { immediate: true },
);

const ownerNameUnavailable = computed(() => facts.value?.owner === null);

function partitionLabel(value: Partition | null): string {
    return value === "principal"
        ? t(K + "agentMemoryDisclosurePartitionPrincipal")
        : value === "acting_user"
          ? t(K + "agentMemoryDisclosurePartitionActingUser")
          : value === "workspace"
            ? t(K + "agentMemoryDisclosurePartitionWorkspace")
            : t(K + "agentMemoryDisclosureUnknown");
}

function policyLabel(value: Policy | null): string {
    return value === "owner_metadata_only"
        ? t(K + "agentMemoryDisclosurePolicyMetadataOnly")
        : value === "owner_content_with_consent"
          ? t(K + "agentMemoryDisclosurePolicyWithConsent")
          : value === "owner_content_always"
            ? t(K + "agentMemoryDisclosurePolicyAlways")
            : value === "break_glass_only"
              ? t(K + "agentMemoryDisclosurePolicyBreakGlass")
              : t(K + "agentMemoryDisclosureUnknown");
}
</script>

<template>
    <div class="rounded-md border bg-muted/20 p-2 text-xs" data-testid="agent-memory-disclosure">
        <p class="font-medium">{{ t(K + "agentMemoryDisclosureTitle") }}</p>
        <p
            v-if="state === 'loading'"
            role="status"
            class="mt-1 text-muted-foreground"
            data-testid="agent-memory-disclosure-loading"
        >
            {{ t(K + "agentMemoryLoading") }}
        </p>
        <p
            v-else-if="state === 'forbidden'"
            class="mt-1 text-muted-foreground"
            data-testid="agent-memory-disclosure-forbidden"
        >
            {{ t(K + "agentMemoryDisclosureForbidden") }}
        </p>
        <p
            v-else-if="state === 'failed'"
            class="mt-1 text-destructive"
            data-testid="agent-memory-disclosure-failed"
        >
            {{ t(K + "agentMemoryDisclosureFailed") }}
        </p>
        <dl v-else-if="state === 'ready' && facts" class="mt-1 grid gap-1 sm:grid-cols-2">
            <div data-testid="agent-memory-disclosure-owner">
                <dt class="text-muted-foreground">{{ t(K + "agentMemoryDisclosureOwner") }}</dt>
                <dd class="flex flex-wrap items-center gap-1">
                    <ShortIdText :uuid="facts.owner" :copyable="false" />
                    <span
                        v-if="ownerNameUnavailable"
                        class="rounded border px-1 py-0.5 text-muted-foreground"
                    >
                        {{ t(K + "agentMemoryDisclosureOwnerMissing") }}
                    </span>
                </dd>
            </div>
            <div data-testid="agent-memory-disclosure-partition">
                <dt class="text-muted-foreground">{{ t(K + "agentMemoryDisclosurePartition") }}</dt>
                <dd>{{ partitionLabel(facts.partition) }}</dd>
            </div>
            <div data-testid="agent-memory-disclosure-policy">
                <dt class="text-muted-foreground">{{ t(K + "agentMemoryDisclosurePolicy") }}</dt>
                <dd>{{ policyLabel(facts.policy) }}</dd>
            </div>
            <div data-testid="agent-memory-disclosure-retention">
                <dt class="text-muted-foreground">{{ t(K + "agentMemoryDisclosureRetention") }}</dt>
                <dd>{{ t(K + "agentMemoryDisclosureRetentionUndeclared") }}</dd>
            </div>
        </dl>
        <div
            v-if="state === 'ready' && facts?.policy === 'break_glass_only'"
            class="mt-2 flex flex-wrap items-center gap-2 border-t pt-2"
            data-testid="agent-memory-break-glass-disabled"
        >
            <button
                type="button"
                class="rounded-md border px-2 py-1 text-xs disabled:opacity-50"
                disabled
                data-testid="agent-memory-break-glass-action"
            >
                {{ t(K + "agentMemoryBreakGlassAction") }}
            </button>
            <span class="text-xs text-muted-foreground">
                {{ t(K + "agentMemoryBreakGlassUnavailable") }}
            </span>
        </div>
    </div>
</template>
