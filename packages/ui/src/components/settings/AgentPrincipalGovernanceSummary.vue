<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { AlertTriangle, ShieldCheck } from "@lucide/vue";
import { useI18n } from "vue-i18n";
import LoaderCircle from "@/components/MotionStateIcon.vue";
import { api, ApiError, request } from "../../composables/api";
import { presentCauseError, type ErrorPresentation } from "../../lib/errorMessages";
import { DATE_FALLBACK, formatDateTime } from "../../lib/dateFormat";
import ShortIdText from "../ShortIdText.vue";
import { Badge } from "../ui/badge";
import { Button } from "../ui/button";
import ErrorBlock from "./AgentPrincipalDetailErrorBlock.vue";

/**
 * task-1986 — Agent 治理摘要。
 *
 * <p>Read face is only `GET /agent-principals/{principalId}/governance?workspaceId=` (task-1995).
 * The four-tier content policy and the data partition come from the single-principal read
 * (task-1910) because the governance projection deliberately does not carry them. The page never
 * re-implements CP authorization: 403 is a permission conclusion, a failure is an outage.</p>
 *
 * <p><b>Honest break-glass boundary</b>: D-2005 retired the principal-level receipt and the
 * per-resource gate (`AgentUserDataReadGuard`) has no production resource consumer yet, so there
 * is no per-resource owner-read HTTP route to call. This component therefore only (1) decides
 * whether to show the entry from the real `AGENT_OWNER_BREAK_GLASS` atom at the same scope, and
 * (2) links to a concrete per-resource read page when one is supplied. With no such page it says
 * the backend wiring is missing and sends no request; it never paints a receipt as granted access.</p>
 */
const props = withDefaults(
    defineProps<{
        principalId: string;
        /** Authorizing + cohort workspace; empty = no workspace selected yet. */
        workspaceId: string;
        /**
         * Owner display name resolved by the host from the workspace roster. Missing => short id
         * plus an explicit "name unavailable" badge; the UUID is never presented as a name.
         */
        ownerDisplayName?: string | null;
        /**
         * Drawer use: an ordinary member must not even see a "governance" block that says
         * forbidden. The bindings page keeps the explicit 403 conclusion; the drawer hides it.
         */
        hideWhenForbidden?: boolean;
    }>(),
    { ownerDisplayName: null, hideWhenForbidden: false },
);

/**
 * task-1986 keeps the governance wire parser in this component: the card's write scope is this
 * file, its spec, the drawer, the bindings page and the i18n file — not `composables/api/*`.
 * Shapes follow `AgentGovernanceView` in `spec/protocol/http/openapi.yaml`; anything beyond
 * `AgentGovernanceRunSummary` is dropped, so a run summary can never carry prompts, messages or
 * tool payloads into the UI.
 */
type AgentDataPartition = "principal" | "acting_user" | "workspace";
type AgentContentVisibilityPolicy =
    | "owner_metadata_only"
    | "owner_content_with_consent"
    | "owner_content_always"
    | "break_glass_only";

interface AgentGovernanceRunSummary {
    runId: string;
    sessionId: string;
    status: string;
    startedAt: string | null;
    finishedAt: string | null;
    trigger: string | null;
    origin: string | null;
    parentRunId: string | null;
    errorCode: string | null;
}

interface AgentGovernanceDecision {
    id: string;
    principalId: string;
    onBehalfOfUserId: string;
    subjectKind: "approval" | "user_question";
    subjectId: string;
    outcome: "allow" | "deny" | "defer";
    confidence: number;
    reversible: boolean;
    basisRefs: string[];
    reason: string | null;
    createdAt: string;
}

interface AgentGovernanceSessionRow {
    id: string;
    title: string | null;
    readable: boolean;
    archived: boolean;
    role: string;
    kind: string | null;
    spawnedFromSessionId: string | null;
    spawnedAt: string | null;
    createdAt: string | null;
    updatedAt: string | null;
}

interface AgentGovernance {
    principalId: string;
    name: string;
    ownerUserId: string | null;
    disabled: boolean;
    disabledAt: string | null;
    origin: "USER" | "SYSTEM_PRESET";
    defaultModelProvider: string | null;
    defaultModelName: string | null;
    acceptsDelegation: boolean;
    binding: { workspaceId: string; bound: boolean; capSource: string | null };
    participationCounts: { all: number; primary: number; member: number; guard: number };
    sessions: AgentGovernanceSessionRow[];
    delegatedSessionCounts: { all: number; direct: number };
    runs: AgentGovernanceRunSummary[];
    decisions: AgentGovernanceDecision[];
}

function isRecord(raw: unknown): raw is Record<string, unknown> {
    return typeof raw === "object" && raw !== null && !Array.isArray(raw);
}

function isPartition(value: unknown): value is AgentDataPartition {
    return value === "principal" || value === "acting_user" || value === "workspace";
}

function isPolicy(value: unknown): value is AgentContentVisibilityPolicy {
    return (
        value === "owner_metadata_only" ||
        value === "owner_content_with_consent" ||
        value === "owner_content_always" ||
        value === "break_glass_only"
    );
}

function countOf(value: unknown): number | null {
    return typeof value === "number" && Number.isInteger(value) && value >= 0 ? value : null;
}

function textOrNull(value: unknown): string | null {
    return typeof value === "string" ? value : null;
}

/**
 * Strict envelope: a malformed row is dropped per row (the counts stay server-computed and
 * truthful), but a malformed envelope throws — an empty list must never stand in for "read failed".
 */
function parseAgentGovernance(raw: unknown): AgentGovernance {
    if (!isRecord(raw)) throw new Error("governance response is not an object");
    const binding = isRecord(raw.binding) ? raw.binding : null;
    const counts = isRecord(raw.participationCounts) ? raw.participationCounts : null;
    const delegated = isRecord(raw.delegatedSessionCounts) ? raw.delegatedSessionCounts : null;
    const all = countOf(counts?.all);
    const primary = countOf(counts?.primary);
    const member = countOf(counts?.member);
    const guard = countOf(counts?.guard);
    const delegatedAll = countOf(delegated?.all);
    const delegatedDirect = countOf(delegated?.direct);
    const origin = raw.origin === "USER" || raw.origin === "SYSTEM_PRESET" ? raw.origin : null;
    if (
        typeof raw.principalId !== "string" ||
        raw.principalId === "" ||
        typeof raw.name !== "string" ||
        raw.name === "" ||
        origin === null ||
        typeof raw.disabled !== "boolean" ||
        !(raw.disabledAt === null || typeof raw.disabledAt === "string") ||
        typeof raw.acceptsDelegation !== "boolean" ||
        !(raw.ownerUserId === null || typeof raw.ownerUserId === "string") ||
        binding === null ||
        typeof binding.workspaceId !== "string" ||
        typeof binding.bound !== "boolean" ||
        !(binding.capSource === null || typeof binding.capSource === "string") ||
        all === null ||
        primary === null ||
        member === null ||
        guard === null ||
        delegatedAll === null ||
        delegatedDirect === null ||
        !Array.isArray(raw.sessions) ||
        !Array.isArray(raw.runs) ||
        !Array.isArray(raw.decisions)
    ) {
        throw new Error("governance response is malformed (AgentGovernanceView)");
    }
    const sessions = raw.sessions.flatMap((row): AgentGovernanceSessionRow[] => {
        if (!isRecord(row)) return [];
        if (
            typeof row.id !== "string" ||
            row.id === "" ||
            typeof row.readable !== "boolean" ||
            typeof row.archived !== "boolean" ||
            typeof row.role !== "string" ||
            !(row.title === null || typeof row.title === "string") ||
            !(row.kind === null || typeof row.kind === "string") ||
            !(row.spawnedFromSessionId === null || typeof row.spawnedFromSessionId === "string") ||
            !(row.spawnedAt === null || typeof row.spawnedAt === "string") ||
            !(row.createdAt === null || typeof row.createdAt === "string") ||
            !(row.updatedAt === null || typeof row.updatedAt === "string")
        ) {
            return [];
        }
        return [
            {
                id: row.id,
                title: row.readable ? textOrNull(row.title) : null,
                readable: row.readable,
                archived: row.archived,
                role: row.role,
                kind: textOrNull(row.kind),
                spawnedFromSessionId: textOrNull(row.spawnedFromSessionId),
                spawnedAt: textOrNull(row.spawnedAt),
                createdAt: textOrNull(row.createdAt),
                updatedAt: textOrNull(row.updatedAt),
            },
        ];
    });
    const runs = raw.runs.flatMap((row): AgentGovernanceRunSummary[] => {
        if (!isRecord(row)) return [];
        if (
            typeof row.runId !== "string" ||
            row.runId === "" ||
            typeof row.sessionId !== "string" ||
            row.sessionId === "" ||
            typeof row.status !== "string" ||
            row.status === "" ||
            !(row.startedAt === null || typeof row.startedAt === "string") ||
            !(row.finishedAt === null || typeof row.finishedAt === "string") ||
            !(row.errorCode === null || typeof row.errorCode === "string")
        ) {
            return [];
        }
        return [
            {
                runId: row.runId,
                sessionId: row.sessionId,
                status: row.status,
                startedAt: row.startedAt,
                finishedAt: row.finishedAt,
                trigger: textOrNull(row.trigger),
                origin: textOrNull(row.origin),
                parentRunId: textOrNull(row.parentRunId),
                errorCode: row.errorCode,
            },
        ];
    });
    const decisions = raw.decisions.flatMap((row): AgentGovernanceDecision[] => {
        if (!isRecord(row)) return [];
        const subjectKind =
            row.subjectKind === "approval" || row.subjectKind === "user_question"
                ? row.subjectKind
                : null;
        const outcome =
            row.outcome === "allow" || row.outcome === "deny" || row.outcome === "defer"
                ? row.outcome
                : null;
        if (
            typeof row.id !== "string" ||
            row.id === "" ||
            typeof row.principalId !== "string" ||
            row.principalId === "" ||
            typeof row.onBehalfOfUserId !== "string" ||
            row.onBehalfOfUserId === "" ||
            subjectKind === null ||
            typeof row.subjectId !== "string" ||
            row.subjectId === "" ||
            outcome === null ||
            typeof row.confidence !== "number" ||
            !Number.isFinite(row.confidence) ||
            row.confidence < 0 ||
            row.confidence > 1 ||
            typeof row.reversible !== "boolean" ||
            !Array.isArray(row.basisRefs) ||
            !row.basisRefs.every((basisRef) => typeof basisRef === "string") ||
            !(row.reason === null || typeof row.reason === "string") ||
            typeof row.createdAt !== "string" ||
            row.createdAt === ""
        ) {
            return [];
        }
        return [
            {
                id: row.id,
                principalId: row.principalId,
                onBehalfOfUserId: row.onBehalfOfUserId,
                subjectKind,
                subjectId: row.subjectId,
                outcome,
                confidence: row.confidence,
                reversible: row.reversible,
                basisRefs: row.basisRefs,
                reason: row.reason,
                createdAt: row.createdAt,
            },
        ];
    });
    return {
        principalId: raw.principalId,
        name: raw.name,
        ownerUserId: raw.ownerUserId,
        disabled: raw.disabled,
        disabledAt: raw.disabledAt,
        origin,
        defaultModelProvider: textOrNull(raw.defaultModelProvider),
        defaultModelName: textOrNull(raw.defaultModelName),
        acceptsDelegation: raw.acceptsDelegation,
        binding: {
            workspaceId: binding.workspaceId,
            bound: binding.bound,
            capSource: binding.capSource,
        },
        participationCounts: { all, primary, member, guard },
        sessions,
        delegatedSessionCounts: { all: delegatedAll, direct: delegatedDirect },
        runs,
        decisions,
    };
}

/** The four-tier policy and partition live on the single-principal read, not on governance. */
function parseSubjectFacts(raw: unknown): {
    dataPartition: AgentDataPartition | null;
    contentVisibilityPolicy: AgentContentVisibilityPolicy | null;
} {
    if (!isRecord(raw)) {
        return { dataPartition: null, contentVisibilityPolicy: null };
    }
    return {
        dataPartition: isPartition(raw.dataPartition) ? raw.dataPartition : null,
        contentVisibilityPolicy: isPolicy(raw.contentVisibilityPolicy)
            ? raw.contentVisibilityPolicy
            : null,
    };
}

const { t } = useI18n();
const K = "agentPrincipalGovernance.";

const state = ref<"idle" | "loading" | "ready" | "forbidden" | "failed">("idle");
const governance = ref<AgentGovernance | null>(null);
const subjectFacts = ref<{
    dataPartition: AgentDataPartition | null;
    contentVisibilityPolicy: AgentContentVisibilityPolicy | null;
}>({ dataPartition: null, contentVisibilityPolicy: null });
const failure = ref<ErrorPresentation | null>(null);
/** In-flight request generation: a response for a previous target must never land. */
let generation = 0;

/** Atoms at the same scope; null = projection not back yet, so the entry stays hidden. */
const heldAtoms = ref<Set<string> | null>(null);
const breakGlassAtomMissing = ref(false);

const BREAK_GLASS_ACTION = "action:AGENT_OWNER_BREAK_GLASS";

/** Roster-resolved owner label; null = the workspace roster did not carry the owner. */
const rosterOwnerName = ref<string | null>(null);

const dataPartition = computed<AgentDataPartition | null>(() => subjectFacts.value.dataPartition);
const contentPolicy = computed<AgentContentVisibilityPolicy | null>(
    () => subjectFacts.value.contentVisibilityPolicy,
);

const ownerName = computed<string | null>(() => {
    const fromHost = props.ownerDisplayName?.trim() ?? "";
    if (fromHost.length > 0) return fromHost;
    return rosterOwnerName.value;
});

const breakGlassVisible = computed(() => heldAtoms.value !== null && !breakGlassAtomMissing.value);
/**
 * "代读" means a verified acting-user context. The governance projection exposes the partition
 * but not an acting-user identity, so this is a truthful signal only for acting_user subjects;
 * it is never inferred for principal/workspace partitions.
 */
const hasProxyRead = computed<boolean>(
    () => dataPartition.value === "acting_user" && governance.value?.binding.bound === true,
);
const hasProxyActivity = computed<boolean>(() => hasProxyRead.value);

const participation = computed(() => governance.value?.participationCounts ?? null);
const participationSessions = computed<AgentGovernanceSessionRow[]>(
    () => governance.value?.sessions ?? [],
);
const delegated = computed(() => governance.value?.delegatedSessionCounts ?? null);
const redactedCount = computed<number>(
    () => (governance.value?.sessions ?? []).filter((row) => !row.readable).length,
);
const runs = computed<AgentGovernanceRunSummary[]>(() => governance.value?.runs ?? []);
const decisions = computed<AgentGovernanceDecision[]>(() => governance.value?.decisions ?? []);

function partitionLabel(value: AgentDataPartition | null): string {
    if (value === "principal") return t(K + "partitionPrincipal");
    if (value === "acting_user") return t(K + "partitionActingUser");
    if (value === "workspace") return t(K + "partitionWorkspace");
    return t(K + "policyUnknown");
}

function policyLabel(value: AgentContentVisibilityPolicy | null): string {
    if (value === "owner_metadata_only") return t(K + "policyMetadataOnly");
    if (value === "owner_content_with_consent") return t(K + "policyWithConsent");
    if (value === "owner_content_always") return t(K + "policyAlways");
    if (value === "break_glass_only") return t(K + "policyBreakGlass");
    return t(K + "policyUnknown");
}

function policyDescription(value: AgentContentVisibilityPolicy | null): string {
    if (value === "owner_metadata_only") return t(K + "policyMetadataOnlyDesc");
    if (value === "owner_content_with_consent") return t(K + "policyWithConsentDesc");
    if (value === "owner_content_always") return t(K + "policyAlwaysDesc");
    if (value === "break_glass_only") return t(K + "policyBreakGlassDesc");
    return t(K + "policyUnknownDesc");
}

function statusLabel(status: string): string {
    // Open vocabulary: an unmapped status renders verbatim rather than disappearing.
    const key = `${K}runStatus.${status}`;
    const translated = t(key);
    return translated === key ? status : translated;
}

function subjectKindLabel(kind: AgentGovernanceDecision["subjectKind"]): string {
    return kind === "approval"
        ? t(K + "decisionSubjectApproval")
        : t(K + "decisionSubjectUserQuestion");
}

function outcomeLabel(outcome: AgentGovernanceDecision["outcome"]): string {
    if (outcome === "allow") return t(K + "decisionOutcomeAllow");
    if (outcome === "deny") return t(K + "decisionOutcomeDeny");
    return t(K + "decisionOutcomeDefer");
}

function outcomeClass(outcome: AgentGovernanceDecision["outcome"]): string {
    if (outcome === "allow") return "border-emerald-500/40 text-emerald-700 dark:text-emerald-400";
    if (outcome === "deny") return "border-destructive/40 text-destructive";
    return "border-amber-500/40 text-amber-700 dark:text-amber-400";
}

async function load(): Promise<void> {
    const workspaceId = props.workspaceId;
    if (!workspaceId) {
        governance.value = null;
        subjectFacts.value = { dataPartition: null, contentVisibilityPolicy: null };
        failure.value = null;
        rosterOwnerName.value = null;
        state.value = "idle";
        return;
    }
    const ticket = ++generation;
    state.value = "loading";
    failure.value = null;
    try {
        const query = new URLSearchParams({ workspaceId });
        const [governanceRaw, principalRaw, permissions] = await Promise.all([
            request<unknown>(
                `/agent-principals/${encodeURIComponent(props.principalId)}/governance?${query.toString()}`,
            ),
            request<unknown>(`/agent-principals/${encodeURIComponent(props.principalId)}`),
            api.getSelfPermissions(),
        ]);
        if (ticket !== generation) return;
        const governanceRow = parseAgentGovernance(governanceRaw);
        governance.value = governanceRow;
        subjectFacts.value = parseSubjectFacts(principalRaw);
        const instanceAtoms = (permissions.instancePermissions ?? []).map(
            (atom) => atom.actionClass,
        );
        const workspaceAtoms = (permissions.workspaces ?? [])
            .filter((workspace) => workspace.workspaceId === workspaceId)
            .flatMap((workspace) => workspace.permissions ?? [])
            .map((atom) => atom.actionClass);
        const atoms = new Set([...instanceAtoms, ...workspaceAtoms]);
        heldAtoms.value = atoms;
        breakGlassAtomMissing.value = !atoms.has(BREAK_GLASS_ACTION);
        state.value = "ready";
        await resolveOwnerName(governanceRow.ownerUserId, workspaceId);
    } catch (cause) {
        if (ticket !== generation) return;
        governance.value = null;
        subjectFacts.value = { dataPartition: null, contentVisibilityPolicy: null };
        if (cause instanceof ApiError && cause.problem.status === 403) {
            state.value = "forbidden";
            return;
        }
        state.value = "failed";
        failure.value = presentCauseError(t, cause, t(K + "loadFailed"));
    }
}

/**
 * There is no non-admin user directory, so the roster of the workspace the summary is read in is
 * the only honest source for a display name. A miss keeps the short id plus "name unavailable";
 * the owner id is never rendered as a name.
 */
async function resolveOwnerName(userId: string | null, workspaceId: string): Promise<void> {
    rosterOwnerName.value = null;
    if (!userId || !workspaceId) return;
    const ticket = generation;
    try {
        const members = await api.listWorkspaceMembers(workspaceId);
        if (ticket !== generation) return;
        const match = members.find((member) => member.userId === userId);
        rosterOwnerName.value = match?.name?.trim() || match?.username?.trim() || null;
    } catch {
        if (ticket === generation) rosterOwnerName.value = null;
    }
}

watch(
    () => [props.principalId, props.workspaceId] as const,
    () => {
        heldAtoms.value = null;
        breakGlassAtomMissing.value = false;
        rosterOwnerName.value = null;
        void load();
    },
    { immediate: true },
);

function retry(): void {
    void load();
}
</script>

<template>
    <section
        v-if="!(hideWhenForbidden && state === 'forbidden')"
        class="flex min-h-0 flex-col gap-3"
        data-testid="agent-governance-summary"
    >
        <div class="flex flex-wrap items-start justify-between gap-3">
            <div>
                <h2 class="text-base font-semibold">{{ t(K + "title") }}</h2>
                <p class="mt-1 text-sm text-muted-foreground">{{ t(K + "desc") }}</p>
            </div>
            <Button
                v-if="state === 'failed' || state === 'forbidden'"
                type="button"
                variant="outline"
                size="sm"
                data-testid="agent-governance-retry"
                :disabled="state === 'forbidden'"
                @click="retry"
            >
                {{ t(K + "retry") }}
            </Button>
        </div>

        <p
            v-if="!workspaceId"
            class="rounded-md border border-dashed p-4 text-sm text-muted-foreground"
            data-testid="agent-governance-need-workspace"
        >
            {{ t(K + "needWorkspace") }}
        </p>

        <p
            v-else-if="state === 'loading'"
            class="flex items-center gap-2 text-sm text-muted-foreground"
            data-testid="agent-governance-loading"
        >
            <LoaderCircle class="size-4" aria-hidden="true" />
            {{ t(K + "loading") }}
        </p>

        <p
            v-else-if="state === 'forbidden'"
            class="rounded-md border border-dashed p-4 text-sm text-muted-foreground"
            data-testid="agent-governance-forbidden"
        >
            {{ t(K + "forbidden") }}
        </p>

        <ErrorBlock
            v-else-if="state === 'failed' && failure"
            :presentation="failure"
            testid="agent-governance-error"
        />

        <template v-else-if="state === 'ready' && governance">
            <div class="grid gap-3 sm:grid-cols-2" data-testid="agent-governance-facts">
                <div class="rounded-md border p-3 text-sm">
                    <p class="text-xs text-muted-foreground">{{ t(K + "ownerLabel") }}</p>
                    <p
                        class="mt-1 flex flex-wrap items-center gap-2 font-medium"
                        data-testid="agent-governance-owner"
                    >
                        <span v-if="ownerName">{{ ownerName }}</span>
                        <ShortIdText :uuid="governance.ownerUserId" :copyable="false" />
                        <Badge
                            v-if="!ownerName && governance.ownerUserId"
                            variant="outline"
                            data-testid="agent-governance-owner-name-unavailable"
                            >{{ t(K + "ownerNameUnavailable") }}</Badge
                        >
                        <Badge v-if="!governance.ownerUserId" variant="outline">
                            {{ t(K + "ownerMissing") }}
                        </Badge>
                    </p>
                </div>

                <div class="rounded-md border p-3 text-sm">
                    <p class="text-xs text-muted-foreground">{{ t(K + "partitionLabel") }}</p>
                    <p class="mt-1 font-medium" data-testid="agent-governance-partition">
                        {{ partitionLabel(dataPartition) }}
                    </p>
                    <p class="mt-1 text-xs text-muted-foreground">{{ t(K + "partitionDesc") }}</p>
                </div>

                <div class="rounded-md border p-3 text-sm sm:col-span-2">
                    <p class="text-xs text-muted-foreground">{{ t(K + "policyLabel") }}</p>
                    <p
                        class="mt-1 font-medium"
                        data-testid="agent-governance-content-policy"
                        :data-policy="contentPolicy ?? 'unknown'"
                    >
                        {{ policyLabel(contentPolicy) }}
                    </p>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ policyDescription(contentPolicy) }}
                    </p>
                </div>

                <div class="rounded-md border p-3 text-sm">
                    <p class="text-xs text-muted-foreground">{{ t(K + "proxyLabel") }}</p>
                    <p
                        class="mt-1 flex flex-wrap items-center gap-2 font-medium"
                        data-testid="agent-governance-proxy"
                    >
                        <AlertTriangle
                            v-if="hasProxyActivity"
                            class="size-4 text-amber-600 dark:text-amber-400"
                            aria-hidden="true"
                        />
                        <ShieldCheck
                            v-else
                            class="size-4 text-muted-foreground"
                            aria-hidden="true"
                        />
                        {{ hasProxyActivity ? t(K + "proxyActive") : t(K + "proxyInactive") }}
                    </p>
                    <p
                        v-if="hasProxyActivity"
                        class="mt-1 text-xs text-muted-foreground"
                        data-testid="agent-governance-proxy-detail"
                    >
                        <span v-if="hasProxyRead">{{ t(K + "proxyReadActive") }}</span>
                    </p>
                    <p
                        class="mt-1 text-xs text-muted-foreground"
                        data-testid="agent-governance-proxy-decision"
                    >
                        {{ t(K + "proxyDecisionUnknown") }}
                    </p>
                </div>

                <div class="rounded-md border p-3 text-sm">
                    <p class="text-xs text-muted-foreground">{{ t(K + "bindingLabel") }}</p>
                    <p
                        class="mt-1 font-medium"
                        data-testid="agent-governance-binding"
                        :data-bound="governance.binding.bound ? 'true' : 'false'"
                    >
                        {{
                            governance.binding.bound
                                ? t(K + "bindingBound")
                                : t(K + "bindingUnbound")
                        }}
                    </p>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ governance.binding.capSource ?? t(K + "bindingNoCap") }}
                    </p>
                </div>
            </div>

            <div
                v-if="breakGlassVisible"
                class="rounded-md border border-destructive/40 bg-destructive/5 p-3 text-sm"
                data-testid="agent-governance-break-glass"
            >
                <h3 class="font-medium text-destructive">{{ t(K + "breakGlassTitle") }}</h3>
                <p class="mt-1 text-xs text-muted-foreground">{{ t(K + "breakGlassDesc") }}</p>
                <p
                    v-if="contentPolicy !== 'break_glass_only'"
                    class="mt-1 text-xs text-muted-foreground"
                    data-testid="agent-governance-break-glass-policy-hint"
                >
                    {{ t(K + "breakGlassPolicyHint") }}
                </p>
                <div class="mt-2 flex flex-wrap items-center gap-2">
                    <span
                        class="text-xs text-muted-foreground"
                        data-testid="agent-governance-break-glass-unavailable"
                    >
                        {{ t(K + "breakGlassUnavailable") }}
                    </span>
                </div>
            </div>

            <div
                v-if="participation && delegated"
                class="grid gap-3 sm:grid-cols-2"
                data-testid="agent-governance-activity"
            >
                <div class="rounded-md border p-3 text-sm">
                    <p class="text-xs text-muted-foreground">{{ t(K + "sessionsLabel") }}</p>
                    <p class="mt-1 font-medium" data-testid="agent-governance-sessions-count">
                        {{ t(K + "sessionsCount", { count: participation.all }) }}
                    </p>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{
                            t(K + "sessionsBreakdown", {
                                primary: participation.primary,
                                member: participation.member,
                                guard: participation.guard,
                            })
                        }}
                    </p>
                </div>
                <div class="rounded-md border p-3 text-sm">
                    <p class="text-xs text-muted-foreground">{{ t(K + "delegatedLabel") }}</p>
                    <p class="mt-1 font-medium" data-testid="agent-governance-delegated-count">
                        {{
                            t(K + "delegatedCount", {
                                count: delegated.all,
                                direct: delegated.direct,
                            })
                        }}
                    </p>
                </div>
            </div>

            <p
                v-if="redactedCount > 0"
                class="text-xs text-muted-foreground"
                data-testid="agent-governance-redacted"
            >
                {{ t(K + "redactedHint", { count: redactedCount }) }}
            </p>

            <div class="rounded-md border" data-testid="agent-governance-decisions">
                <div class="border-b px-3 py-2">
                    <h3 class="text-sm font-medium">{{ t(K + "decisionsTitle") }}</h3>
                    <p class="mt-1 text-xs text-muted-foreground">
                        {{ t(K + "decisionsDesc") }}
                    </p>
                </div>
                <p
                    v-if="decisions.length === 0"
                    class="px-3 py-3 text-sm text-muted-foreground"
                    data-testid="agent-governance-decisions-empty"
                >
                    {{ t(K + "decisionsEmpty") }}
                </p>
                <ul v-else class="divide-y">
                    <li
                        v-for="decision in decisions"
                        :key="decision.id"
                        class="space-y-1 px-3 py-3 text-sm"
                        :data-testid="`agent-governance-decision-${decision.id}`"
                    >
                        <div class="flex flex-wrap items-center gap-2">
                            <Badge variant="outline" class="border-amber-500/40">
                                {{ t(K + "decisionOnBehalf") }}
                            </Badge>
                            <Badge variant="outline" :class="outcomeClass(decision.outcome)">
                                {{ outcomeLabel(decision.outcome) }}
                            </Badge>
                            <span class="text-xs text-muted-foreground">
                                {{ subjectKindLabel(decision.subjectKind) }}
                            </span>
                            <ShortIdText :uuid="decision.onBehalfOfUserId" :copyable="false" />
                            <span class="ms-auto text-xs text-muted-foreground">
                                {{ formatDateTime(decision.createdAt, DATE_FALLBACK) }}
                            </span>
                        </div>
                        <p class="text-xs text-muted-foreground">
                            {{
                                t(K + "decisionConfidence", {
                                    confidence: Math.round(decision.confidence * 100),
                                    reversible: decision.reversible
                                        ? t(K + "decisionReversibleYes")
                                        : t(K + "decisionReversibleNo"),
                                })
                            }}
                        </p>
                        <p v-if="decision.reason" class="text-xs text-muted-foreground">
                            {{ t(K + "decisionReason", { reason: decision.reason }) }}
                        </p>
                        <details
                            v-if="decision.basisRefs.length > 0"
                            class="text-xs text-muted-foreground"
                        >
                            <summary
                                class="cursor-pointer select-none"
                                :data-testid="`agent-governance-decision-basis-${decision.id}`"
                            >
                                {{ t(K + "decisionBasis", { count: decision.basisRefs.length }) }}
                            </summary>
                            <ul class="mt-1 space-y-0.5 font-mono">
                                <li v-for="ref in decision.basisRefs" :key="ref">
                                    {{ ref }}
                                </li>
                            </ul>
                        </details>
                    </li>
                </ul>
            </div>

            <ul
                v-if="participationSessions.length > 0"
                class="space-y-1.5"
                data-testid="agent-governance-sessions"
            >
                <li
                    v-for="row in participationSessions"
                    :key="row.id"
                    class="flex flex-wrap items-center gap-2 rounded-md border px-3 py-2 text-xs"
                    :data-testid="`agent-governance-session-${row.id}`"
                >
                    <span class="font-medium">
                        {{
                            row.readable
                                ? row.title || t("agentBindings.principalSessionsUntitled")
                                : t("agentBindings.principalSessionsTitleHidden")
                        }}
                    </span>
                    <ShortIdText :uuid="row.id" :copyable="false" />
                    <Badge v-if="row.archived" variant="outline">
                        {{ t("agentBindings.principalSessionsArchived") }}
                    </Badge>
                    <span class="ms-auto text-muted-foreground">
                        {{ formatDateTime(row.updatedAt, DATE_FALLBACK) }}
                    </span>
                </li>
            </ul>

            <div
                v-if="runs.length > 0"
                class="rounded-md border"
                data-testid="agent-governance-runs"
            >
                <h3 class="border-b px-3 py-2 text-sm font-medium">{{ t(K + "runsTitle") }}</h3>
                <div class="overflow-x-auto">
                    <table class="w-full border-collapse text-sm">
                        <thead class="bg-muted/50 text-left text-xs text-muted-foreground">
                            <tr>
                                <th scope="col" class="px-3 py-2 font-medium">
                                    {{ t(K + "runColumnStatus") }}
                                </th>
                                <th scope="col" class="px-3 py-2 font-medium">
                                    {{ t(K + "runColumnTrigger") }}
                                </th>
                                <th scope="col" class="px-3 py-2 font-medium">
                                    {{ t(K + "runColumnStarted") }}
                                </th>
                                <th scope="col" class="px-3 py-2 font-medium">
                                    {{ t(K + "runColumnFinished") }}
                                </th>
                                <th scope="col" class="px-3 py-2 font-medium">
                                    {{ t(K + "runColumnError") }}
                                </th>
                            </tr>
                        </thead>
                        <tbody>
                            <tr
                                v-for="run in runs"
                                :key="run.runId"
                                :data-testid="`agent-governance-run-${run.runId}`"
                            >
                                <td class="px-3 py-2">{{ statusLabel(run.status) }}</td>
                                <td class="px-3 py-2 text-muted-foreground">
                                    {{ run.trigger ?? DATE_FALLBACK }}
                                </td>
                                <td class="px-3 py-2 text-muted-foreground">
                                    {{ formatDateTime(run.startedAt, DATE_FALLBACK) }}
                                </td>
                                <td class="px-3 py-2 text-muted-foreground">
                                    {{ formatDateTime(run.finishedAt, DATE_FALLBACK) }}
                                </td>
                                <td class="px-3 py-2 font-mono text-xs">
                                    {{ run.errorCode ?? DATE_FALLBACK }}
                                </td>
                            </tr>
                        </tbody>
                    </table>
                </div>
            </div>
            <p
                v-else
                class="rounded-md border border-dashed p-4 text-sm text-muted-foreground"
                data-testid="agent-governance-runs-empty"
            >
                {{ t(K + "runsEmpty") }}
            </p>
        </template>
    </section>
</template>
