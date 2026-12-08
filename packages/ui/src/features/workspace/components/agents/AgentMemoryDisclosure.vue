<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { api, ApiError, request } from "../../../../composables/api";
import type { WorkspaceAgentBinding } from "../../../../composables/api";
import { validateField } from "../../../../lib/formValidation";
import { logger } from "../../../../lib/logger";
import ShortIdText from "../../../../components/ShortIdText.vue";
import {
    Dialog,
    DialogContent,
    DialogDescription,
    DialogFooter,
    DialogHeader,
    DialogTitle,
} from "../../../../components/ui/dialog";
import { Button } from "../../../../components/ui/button";

/**
 * task-1918: the factual memory disclosure strip.
 *
 * <p>Owner comes from the existing governance read; the four-tier policy and partition come from the
 * single-principal read (same sources as task-1986). Memory retention has no wire field anywhere in
 * the current contract, so it is reported as "not declared" instead of inventing a number.</p>
 *
 * <p>task-1918 / D-2005: break-glass is a per-resource read, not a principal-level receipt. The
 * owner must name one concrete memory id and supply a reason; CP writes the durable audit and the
 * data-subject notice in the same transaction. There is no route that enumerates another user's
 * memory rows, so the dialog asks for the id explicitly instead of fabricating a list.</p>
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
const viewerId = ref<string | null>(null);
const canBreakGlass = ref(false);
const permissionsKnown = ref(false);
let generation = 0;

const breakGlassOpen = ref(false);
const breakGlassMemoryId = ref("");
const breakGlassReason = ref("");
const breakGlassConfirmed = ref(false);
const breakGlassBusy = ref(false);
const breakGlassError = ref("");
const breakGlassReceipt = ref<BreakGlassReceipt | null>(null);

interface BreakGlassReceipt {
    id: string;
    masked: boolean;
    maskedReason: string | null;
    content: string;
    updatedAt: string | null;
}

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

function atomHeld(permissions: unknown): boolean {
    const root = record(permissions);
    if (!root) return false;
    const instance = Array.isArray(root.instancePermissions) ? root.instancePermissions : [];
    const workspaces = Array.isArray(root.workspaces) ? root.workspaces : [];
    const workspaceAtoms = workspaces.flatMap((workspace) => {
        const row = record(workspace);
        return Array.isArray(row?.permissions) ? row.permissions : [];
    });
    return [...instance, ...workspaceAtoms].some((entry) => {
        const atom = record(entry);
        return atom?.actionClass === "action:AGENT_OWNER_BREAK_GLASS";
    });
}

function parseReceipt(raw: unknown): BreakGlassReceipt {
    const envelope = record(raw);
    const memory = record(envelope?.memory);
    if (
        !memory ||
        typeof memory.id !== "string" ||
        typeof memory.masked !== "boolean" ||
        typeof memory.content !== "string" ||
        !(memory.maskedReason === null || typeof memory.maskedReason === "string") ||
        !(memory.updatedAt === null || typeof memory.updatedAt === "string")
    ) {
        throw new Error("memory disclosure response is malformed");
    }
    return {
        id: memory.id,
        masked: memory.masked,
        maskedReason: memory.maskedReason,
        content: memory.content,
        updatedAt: memory.updatedAt,
    };
}

async function load(): Promise<void> {
    const ticket = ++generation;
    state.value = "loading";
    facts.value = null;
    viewerId.value = null;
    canBreakGlass.value = false;
    permissionsKnown.value = false;
    try {
        const query = new URLSearchParams({ workspaceId: props.workspaceId });
        const [governanceRaw, principalRaw, permissionsRaw] = await Promise.all([
            request<unknown>(
                `/agent-principals/${encodeURIComponent(props.agent.principalId)}/governance?${query.toString()}`,
            ),
            api.getAgentPrincipal(props.agent.principalId),
            api.getSelfPermissions().catch(() => null),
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
        const permissions = record(permissionsRaw);
        viewerId.value = typeof permissions?.userId === "string" ? permissions.userId : null;
        permissionsKnown.value = permissions !== null;
        canBreakGlass.value = permissions !== null && atomHeld(permissions);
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

const breakGlassBlockedReason = computed(() => {
    if (state.value !== "ready" || !facts.value) return "";
    if (!permissionsKnown.value || !viewerId.value) {
        return t(K + "agentMemoryBreakGlassPermissionsUnknown");
    }
    if (facts.value.owner !== viewerId.value) {
        return t(K + "agentMemoryBreakGlassOwnerOnly");
    }
    if (!canBreakGlass.value) {
        return t(K + "agentMemoryBreakGlassAtomMissing");
    }
    return "";
});

const breakGlassEligible = computed(
    () =>
        state.value === "ready" &&
        facts.value?.policy === "break_glass_only" &&
        breakGlassBlockedReason.value === "",
);

const breakGlassMemoryIdValidation = computed(() =>
    validateField("agent.memoryId", breakGlassMemoryId.value),
);
const breakGlassReasonValidation = computed(() =>
    validateField("agent.breakGlassReason", breakGlassReason.value),
);
const breakGlassConfirmValidation = computed(() =>
    validateField("agent.breakGlassConfirm", breakGlassConfirmed.value),
);
const breakGlassMemoryIdError = computed(() => {
    const validation = breakGlassMemoryIdValidation.value;
    return validation.showError && validation.primaryIssue
        ? t(validation.primaryIssue.messageKey)
        : "";
});
const breakGlassReasonError = computed(() => {
    const validation = breakGlassReasonValidation.value;
    return validation.showError && validation.primaryIssue
        ? t(validation.primaryIssue.messageKey)
        : "";
});
const breakGlassCanSubmit = computed(
    () =>
        breakGlassMemoryIdValidation.value.valid &&
        breakGlassReasonValidation.value.valid &&
        breakGlassConfirmValidation.value.valid &&
        !breakGlassBusy.value,
);

function openBreakGlass(): void {
    if (!breakGlassEligible.value) return;
    breakGlassError.value = "";
    breakGlassReceipt.value = null;
    breakGlassMemoryId.value = "";
    breakGlassReason.value = "";
    breakGlassConfirmed.value = false;
    breakGlassOpen.value = true;
}

async function submitBreakGlass(): Promise<void> {
    if (breakGlassBusy.value) return;
    const memoryId = breakGlassMemoryIdValidation.value;
    const reason = breakGlassReasonValidation.value;
    const confirmed = breakGlassConfirmValidation.value;
    const invalid = [memoryId, reason, confirmed].find((validation) => !validation.valid);
    if (invalid) {
        breakGlassError.value = t(invalid.primaryIssue?.messageKey ?? "validation.fieldRequired");
        return;
    }
    breakGlassBusy.value = true;
    breakGlassError.value = "";
    try {
        const query = new URLSearchParams({ reason: reason.normalizedValue });
        const raw = await request<unknown>(
            `/agent-principals/${encodeURIComponent(props.agent.principalId)}/memories/${encodeURIComponent(memoryId.normalizedValue)}?${query.toString()}`,
        );
        breakGlassReceipt.value = parseReceipt(raw);
        breakGlassOpen.value = false;
    } catch (cause) {
        if (cause instanceof ApiError) {
            breakGlassError.value =
                cause.problem.code === "AGENT_OWNER_BREAK_GLASS_REASON_REQUIRED"
                    ? t(K + "agentMemoryBreakGlassReasonRequired")
                    : cause.problem.status === 403
                      ? t(K + "agentMemoryBreakGlassForbidden")
                      : t(K + "agentMemoryBreakGlassFailed");
        } else {
            breakGlassError.value = t(K + "agentMemoryBreakGlassFailed");
        }
        logger.warn("Break-glass memory read failed", cause);
    } finally {
        breakGlassBusy.value = false;
    }
}

function closeReceipt(): void {
    breakGlassReceipt.value = null;
}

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
            class="mt-2 space-y-2 border-t pt-2"
            data-testid="agent-memory-break-glass"
        >
            <div class="flex flex-wrap items-center gap-2">
                <button
                    type="button"
                    class="rounded-md border px-2 py-1 text-xs disabled:opacity-50"
                    :disabled="!breakGlassEligible"
                    data-testid="agent-memory-break-glass-action"
                    @click="openBreakGlass"
                >
                    {{ t(K + "agentMemoryBreakGlassAction") }}
                </button>
                <span
                    v-if="breakGlassBlockedReason"
                    class="text-xs text-muted-foreground"
                    data-testid="agent-memory-break-glass-blocked"
                >
                    {{ breakGlassBlockedReason }}
                </span>
                <span v-else class="text-xs text-muted-foreground">
                    {{ t(K + "agentMemoryBreakGlassReady") }}
                </span>
            </div>
            <div
                v-if="breakGlassReceipt"
                class="rounded-md border border-amber-500/40 bg-amber-500/5 p-2 text-xs"
                data-testid="agent-memory-break-glass-receipt"
            >
                <div class="flex flex-wrap items-start justify-between gap-2">
                    <p class="font-medium">{{ t(K + "agentMemoryBreakGlassReceiptTitle") }}</p>
                    <button
                        type="button"
                        class="rounded-md border px-2 py-0.5"
                        data-testid="agent-memory-break-glass-receipt-close"
                        @click="closeReceipt"
                    >
                        {{ t(K + "agentMemoryBreakGlassClose") }}
                    </button>
                </div>
                <p
                    class="mt-1 text-muted-foreground"
                    data-testid="agent-memory-break-glass-receipt-audit"
                >
                    {{ t(K + "agentMemoryBreakGlassReceiptAudit") }}
                </p>
                <p
                    v-if="breakGlassReceipt.masked"
                    class="mt-1 text-muted-foreground"
                    data-testid="agent-memory-break-glass-receipt-masked"
                >
                    {{
                        t(K + "agentMemoryBreakGlassReceiptMasked", {
                            reason:
                                breakGlassReceipt.maskedReason ??
                                t(K + "agentMemoryDisclosureUnknown"),
                        })
                    }}
                </p>
                <pre
                    v-else
                    class="mt-1 max-h-60 overflow-auto whitespace-pre-wrap break-words font-sans"
                    data-testid="agent-memory-break-glass-receipt-content"
                    >{{ breakGlassReceipt.content }}</pre>
            </div>
        </div>
    </div>

    <Dialog :open="breakGlassOpen" @update:open="(value: boolean) => (breakGlassOpen = value)">
        <DialogContent data-testid="agent-memory-break-glass-dialog">
            <DialogHeader>
                <DialogTitle>{{ t(K + "agentMemoryBreakGlassDialogTitle") }}</DialogTitle>
                <DialogDescription>
                    {{ t(K + "agentMemoryBreakGlassDialogDesc") }}
                </DialogDescription>
            </DialogHeader>
            <div class="space-y-3">
                <div
                    class="rounded-md border border-border px-3 py-2 text-xs text-muted-foreground"
                    data-testid="agent-memory-break-glass-scope"
                >
                    {{ t(K + "agentMemoryBreakGlassScope") }}
                </div>
                <label class="block space-y-1 text-sm">
                    <span class="font-medium">{{ t(K + "agentMemoryBreakGlassMemoryId") }}</span>
                    <input
                        v-model="breakGlassMemoryId"
                        type="text"
                        autocomplete="off"
                        maxlength="200"
                        data-form-field="agent.memoryId"
                        class="w-full rounded-md border bg-background px-2 py-1 text-sm"
                        :placeholder="t(K + 'agentMemoryBreakGlassMemoryIdPlaceholder')"
                        data-testid="agent-memory-break-glass-memory-id"
                    />
                    <span
                        v-if="breakGlassMemoryIdError"
                        role="alert"
                        class="block text-xs text-destructive"
                        data-testid="agent-memory-break-glass-memory-id-error"
                    >
                        {{ breakGlassMemoryIdError }}
                    </span>
                </label>
                <label class="block space-y-1 text-sm">
                    <span class="font-medium">{{ t(K + "agentMemoryBreakGlassReason") }}</span>
                    <textarea
                        v-model="breakGlassReason"
                        maxlength="500"
                        rows="3"
                        data-form-field="agent.breakGlassReason"
                        class="w-full rounded-md border bg-background px-2 py-1 text-sm"
                        :placeholder="t(K + 'agentMemoryBreakGlassReasonPlaceholder')"
                        data-testid="agent-memory-break-glass-reason"
                    />
                    <span class="block text-xs text-muted-foreground">
                        {{ t(K + "agentMemoryBreakGlassReasonHint") }}
                    </span>
                    <span
                        v-if="breakGlassReasonError"
                        role="alert"
                        class="block text-xs text-destructive"
                        data-testid="agent-memory-break-glass-reason-error"
                    >
                        {{ breakGlassReasonError }}
                    </span>
                </label>
                <label class="flex items-start gap-2 text-xs">
                    <input
                        v-model="breakGlassConfirmed"
                        type="checkbox"
                        data-form-field="agent.breakGlassConfirm"
                        class="mt-0.5"
                        data-testid="agent-memory-break-glass-confirm"
                    />
                    <span>{{ t(K + "agentMemoryBreakGlassConfirm") }}</span>
                </label>
                <p
                    v-if="breakGlassError"
                    role="alert"
                    class="text-xs text-destructive"
                    data-testid="agent-memory-break-glass-error"
                >
                    {{ breakGlassError }}
                </p>
            </div>
            <DialogFooter>
                <Button
                    type="button"
                    variant="outline"
                    :disabled="breakGlassBusy"
                    data-testid="agent-memory-break-glass-cancel"
                    @click="breakGlassOpen = false"
                >
                    {{ t(K + "cancel") }}
                </Button>
                <Button
                    type="button"
                    variant="destructive"
                    :disabled="!breakGlassCanSubmit"
                    data-testid="agent-memory-break-glass-submit"
                    @click="submitBreakGlass"
                >
                    {{
                        breakGlassBusy
                            ? t(K + "agentMemoryBreakGlassSubmitting")
                            : t(K + "agentMemoryBreakGlassSubmit")
                    }}
                </Button>
            </DialogFooter>
        </DialogContent>
    </Dialog>
</template>
