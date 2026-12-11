<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useI18n } from "vue-i18n";
import { useRoute } from "vue-router";
import { api, type ApiWorkspaceMember, type WorkspaceAgentBinding } from "../../composables/api";
import { logger } from "../../lib/logger";
import { readTabWorkspaceId } from "../../lib/workspaceContext";

/**
 * Friendly editor for `agent-config.defaultParticipants`.
 *
 * The wire value stays a JSON string in the config draft. Each row is one principal plus its
 * delivery tokens; unknown keys on an existing row are copied back untouched so a normal edit
 * never rewrites the rest of the stored payload.
 */
const props = defineProps<{
    modelValue: string;
    controlId: string;
    disabled?: boolean;
    testId?: string;
}>();

const emit = defineEmits<{ "update:modelValue": [value: string] }>();
const { t } = useI18n();
const route = useRoute();

const DELIVERY_TOKENS = ["to", "cc", "mention_only"] as const;
type DeliveryToken = (typeof DELIVERY_TOKENS)[number];
type ParticipantKind = "AGENT" | "HUMAN";

interface ParticipantEntry extends Record<string, unknown> {
    principalKind?: ParticipantKind;
    principalId?: string;
    role?: string;
    deliveryDefaults?: string[];
}

interface DirectoryEntry {
    key: string;
    principalKind: ParticipantKind;
    principalId: string;
    name: string;
}

/**
 * The stored key has three states, not two: absent (no override, new sessions inherit), an
 * explicit empty array (the user chose no default recipients), and a configured array.
 */
interface ParticipantRows {
    rows: ParticipantEntry[];
    configured: boolean;
}

function readParticipantRows(raw: string | null | undefined): ParticipantRows | null {
    if (!raw?.trim()) return { rows: [], configured: false };
    try {
        const value: unknown = JSON.parse(raw);
        if (!Array.isArray(value)) return null;
        if (!value.every((row) => row !== null && typeof row === "object" && !Array.isArray(row))) {
            return null;
        }
        return { rows: value as ParticipantEntry[], configured: true };
    } catch {
        return null;
    }
}

function participantRowKey(row: ParticipantEntry): string {
    const kind = row.principalKind === "HUMAN" ? "HUMAN" : "AGENT";
    return `${kind}:${row.principalId ?? ""}`;
}

function participantTokens(row: ParticipantEntry): DeliveryToken[] {
    if (!Array.isArray(row.deliveryDefaults)) return [];
    const declared = row.deliveryDefaults;
    return DELIVERY_TOKENS.filter((token) => declared.includes(token));
}

/**
 * A GUARD is a fixed reviewer: CP strips `to` from its defaults because it cannot answer as a
 * normal recipient. The editor mirrors that instead of offering a checkbox whose saved value
 * the server would silently drop.
 */
function deliveryTokenAllowed(row: ParticipantEntry, token: DeliveryToken): boolean {
    return !(row.role === "GUARD" && token === "to");
}

function withDeliveryToken(
    row: ParticipantEntry,
    token: DeliveryToken,
    checked: boolean,
): ParticipantEntry {
    const tokens = new Set(participantTokens(row));
    if (checked && deliveryTokenAllowed(row, token)) tokens.add(token);
    else tokens.delete(token);
    return {
        ...row,
        deliveryDefaults: DELIVERY_TOKENS.filter((item) => tokens.has(item)),
    };
}

const parsedRows = computed(() => readParticipantRows(props.modelValue));
const rows = computed(() => parsedRows.value?.rows ?? []);
const canEdit = computed(() => !props.disabled && parsedRows.value !== null);

const workspaceId = computed(() => {
    const param = route.params.workspaceId;
    return readTabWorkspaceId() ?? (typeof param === "string" ? param : "");
});
const agents = ref<WorkspaceAgentBinding[]>([]);
const members = ref<ApiWorkspaceMember[]>([]);
const directoryState = ref<"idle" | "loading" | "ready" | "failed">("idle");

const directory = computed<DirectoryEntry[]>(() => [
    ...agents.value
        .filter((agent) => agent.bound && !agent.disabled && agent.origin !== "SYSTEM_PRESET")
        .map((agent) => ({
            key: `AGENT:${agent.principalId}`,
            principalKind: "AGENT" as const,
            principalId: agent.principalId,
            name: agent.name,
        })),
    ...members.value.map((member) => ({
        key: `HUMAN:${member.userId}`,
        principalKind: "HUMAN" as const,
        principalId: member.userId,
        name: member.name?.trim() || member.username || member.email,
    })),
]);

const directoryByKey = computed(() => new Map(directory.value.map((entry) => [entry.key, entry])));

function rowName(row: ParticipantEntry): string {
    return (
        directoryByKey.value.get(participantRowKey(row))?.name ??
        (row.principalKind === "HUMAN"
            ? t("settings.defaultParticipantsUnknownHuman")
            : t("settings.defaultParticipantsUnknownAgent"))
    );
}

/**
 * Business words first: the row's sentence must answer what this person does in the session.
 * The stored session role remains available as a secondary hint, so "内置" still appears for a
 * GUARD without turning every agent into an opaque enum.
 */
function rowBusinessRole(row: ParticipantEntry): string {
    return row.principalKind === "HUMAN"
        ? t("settings.defaultParticipantsRoleHuman")
        : t("settings.defaultParticipantsRoleAgent");
}

function rowSessionRoleHint(row: ParticipantEntry): string | null {
    return row.role === "GUARD" ? t("settings.defaultParticipantsRoleGuard") : null;
}

function deliveryLabel(token: DeliveryToken): string {
    return t(`settings.defaultParticipantsDelivery.${token}`);
}

function writeRows(next: ParticipantEntry[]): void {
    emit("update:modelValue", JSON.stringify(next, null, 2));
}

function toggleDelivery(index: number, token: DeliveryToken, checked: boolean): void {
    if (!canEdit.value) return;
    const next = rows.value.map((row, rowIndex) => {
        if (rowIndex !== index) return row;
        return withDeliveryToken(row, token, checked);
    });
    writeRows(next);
}

function removeRow(index: number): void {
    if (!canEdit.value) return;
    writeRows(rows.value.filter((_, rowIndex) => rowIndex !== index));
}

const addable = computed(() => {
    const used = new Set(rows.value.map(participantRowKey));
    return directory.value.filter((entry) => !used.has(entry.key));
});

function addParticipant(entry: DirectoryEntry): void {
    if (!canEdit.value) return;
    writeRows([
        ...rows.value,
        {
            principalKind: entry.principalKind,
            principalId: entry.principalId,
            role: "MEMBER",
            deliveryDefaults: ["mention_only"],
        },
    ]);
}

watch(
    workspaceId,
    async (id) => {
        agents.value = [];
        members.value = [];
        directoryState.value = "idle";
        if (!id) return;
        directoryState.value = "loading";
        const [agentResult, memberResult] = await Promise.allSettled([
            api.getWorkspaceAgents(id),
            api.listWorkspaceMembers(id),
        ]);
        if (workspaceId.value !== id) return;
        if (agentResult.status === "fulfilled") agents.value = agentResult.value;
        else logger.warn("default participants: workspace agents read failed", agentResult.reason);
        if (memberResult.status === "fulfilled") members.value = memberResult.value;
        else
            logger.warn("default participants: workspace members read failed", memberResult.reason);
        directoryState.value =
            agentResult.status === "fulfilled" && memberResult.status === "fulfilled"
                ? "ready"
                : "failed";
    },
    { immediate: true },
);

const editorTestId = computed(() => props.testId || "default-participants-editor");
</script>

<template>
    <div
        :id="parsedRows === null ? undefined : controlId"
        class="min-w-0 flex-1 space-y-2"
        :data-override="
            parsedRows === null ? undefined : parsedRows.configured ? 'set' : 'inherited'
        "
        :data-testid="editorTestId"
    >
        <template v-if="parsedRows === null">
            <p class="text-xs text-destructive" role="status">
                {{ t("settings.defaultParticipantsInvalidJson") }}
            </p>
            <textarea
                :id="controlId"
                class="min-h-24 w-full rounded-lg border border-input bg-transparent px-2.5 py-1.5 font-mono text-xs"
                :value="modelValue"
                :disabled="disabled"
                :data-testid="`${editorTestId}-raw`"
                @input="emit('update:modelValue', ($event.target as HTMLTextAreaElement).value)"
            />
        </template>

        <template v-else>
            <p class="text-xs text-muted-foreground">
                {{ t("settings.defaultParticipantsHint") }}
            </p>
            <p class="text-xs text-muted-foreground" data-testid="default-participants-scope-hint">
                {{ t("settings.defaultParticipantsScopeHint") }}
            </p>
            <p
                class="text-xs font-medium text-foreground"
                data-testid="default-participants-current-state"
            >
                {{
                    !parsedRows.configured
                        ? t("settings.defaultParticipantsStateInherited")
                        : parsedRows.rows.length > 0
                          ? t("settings.defaultParticipantsStateOverride", {
                                count: parsedRows.rows.length,
                            })
                          : t("settings.defaultParticipantsStateExplicitEmpty")
                }}
            </p>

            <ul v-if="rows.length > 0" class="space-y-1.5">
                <li
                    v-for="(row, index) in rows"
                    :key="participantRowKey(row) || index"
                    class="rounded-lg border border-border/70 bg-muted/20 px-2.5 py-2"
                    :data-testid="`${editorTestId}-row-${index}`"
                >
                    <div class="flex flex-wrap items-center gap-2">
                        <span class="min-w-0 truncate text-sm font-medium">
                            {{ rowName(row) }}
                        </span>
                        <span
                            class="shrink-0 rounded border border-border px-1 py-0.5 text-xs text-muted-foreground"
                        >
                            {{ rowBusinessRole(row) }}
                        </span>
                        <span
                            v-if="rowSessionRoleHint(row)"
                            class="shrink-0 text-xs text-muted-foreground"
                            :data-testid="`${editorTestId}-role-hint-${index}`"
                            :title="t('settings.defaultParticipantsRoleHint')"
                        >
                            {{ rowSessionRoleHint(row) }}
                        </span>
                        <button
                            type="button"
                            class="ml-auto shrink-0 rounded px-1 text-xs text-muted-foreground hover:text-foreground focus-visible:ring-2 focus-visible:ring-ring/50 focus-visible:outline-none"
                            :disabled="!canEdit"
                            :data-testid="`${editorTestId}-remove-${index}`"
                            @click="removeRow(index)"
                        >
                            {{ t("settings.defaultParticipantsRemove") }}
                        </button>
                    </div>
                    <div class="mt-1.5 flex flex-wrap items-center gap-x-3 gap-y-1">
                        <label
                            v-for="token in DELIVERY_TOKENS"
                            :key="token"
                            class="inline-flex items-center gap-1 text-xs"
                        >
                            <input
                                type="checkbox"
                                :checked="participantTokens(row).includes(token)"
                                :disabled="!canEdit || !deliveryTokenAllowed(row, token)"
                                :data-testid="`${editorTestId}-${token}-${index}`"
                                @change="
                                    toggleDelivery(
                                        index,
                                        token,
                                        ($event.target as HTMLInputElement).checked,
                                    )
                                "
                            />
                            <span
                                :title="
                                    deliveryTokenAllowed(row, token)
                                        ? undefined
                                        : t('settings.defaultParticipantsGuardNoTo')
                                "
                                >{{ deliveryLabel(token) }}</span
                            >
                        </label>
                    </div>
                </li>
            </ul>
            <p v-else class="text-xs text-muted-foreground">
                {{ t("settings.defaultParticipantsEmpty") }}
            </p>

            <div v-if="addable.length > 0" class="space-y-1">
                <p class="text-xs text-muted-foreground">
                    {{ t("settings.defaultParticipantsAddLabel") }}
                </p>
                <div class="flex flex-wrap gap-1">
                    <button
                        v-for="entry in addable"
                        :key="entry.key"
                        type="button"
                        class="inline-flex items-center gap-1 rounded-full border border-border px-2 py-0.5 text-xs hover:bg-accent disabled:cursor-not-allowed disabled:opacity-50"
                        :disabled="!canEdit"
                        :data-testid="`${editorTestId}-add-${entry.key}`"
                        @click="addParticipant(entry)"
                    >
                        <span>{{ entry.name }}</span>
                        <span class="text-muted-foreground">
                            {{
                                entry.principalKind === "HUMAN"
                                    ? t("settings.defaultParticipantsRoleHuman")
                                    : t("settings.defaultParticipantsRoleAgent")
                            }}
                        </span>
                    </button>
                </div>
            </div>
            <p
                v-else-if="directoryState === 'ready' && rows.length === 0"
                class="text-xs text-muted-foreground"
            >
                {{ t("settings.defaultParticipantsNoCandidates") }}
            </p>
            <p v-if="directoryState === 'failed'" class="text-xs text-destructive" role="status">
                {{ t("settings.defaultParticipantsDirectoryFailed") }}
            </p>
            <div class="flex flex-wrap items-center gap-2">
                <span
                    v-if="!parsedRows.configured"
                    class="text-xs text-muted-foreground"
                    :data-testid="`${editorTestId}-inherited-note`"
                >
                    {{ t("settings.defaultParticipantsInheritedNote") }}
                </span>
            </div>
        </template>
    </div>
</template>
