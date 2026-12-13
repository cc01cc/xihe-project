<script setup lang="ts">
import { computed, ref, watch } from "vue";
import { useQueryClient } from "@tanstack/vue-query";
import { useT } from "@/i18n/useT";
import { useRouter } from "vue-router";
import {
    api,
    ApiError,
    request,
    type ApiOrgUnitMember,
    type ApiPreset,
    type WorkspaceAgentEffectiveCap,
} from "../../../composables/api";
import { Button } from "../../../components/ui/button";
import { logger } from "../../../lib/logger";
import { fetchPresets, rbacQueryKeys } from "../../../composables/queries/rbacQueries";
import { workspacePath } from "../../../lib/routes";
import OrgMemberActivitySection from "./OrgMemberActivitySection.vue";
import OrgMemberWorkspaceRow from "./OrgMemberWorkspaceRow.vue";
import OrgMemberWorkspacePicker from "./OrgMemberWorkspacePicker.vue";

/**
 * 抽屉里唯一的「工作区」段（账号与智能体共用）。
 *
 * <p>所有工作区相关动作集中在这里：滚动列表多选加入、已加入行、三段式权限、跳转与移除。
 * 不在抽屉里再开第二个工作区入口。</p>
 *
 * <p><b>判定来源</b>：账号逐个工作区读 `effective-permissions`（任务 52 的服务端投影），
 * 一次命中就带出该成员的全部工作区行与有效原子；智能体读 `effective-cap`。两者都是
 * 服务端求值，本组件**不做交集**。404 / 403 在契约里与「不可读」同形，界面只说「未加入或不可读」。</p>
 */
type AtomRow = {
    actionClass: string;
    resource?: string;
    label?: string;
    description?: string;
};
/** 与 `GET /members/{id}/effective-permissions` 的投影同形（显式再导出清单不在本卡写域内）。 */
type Projection = {
    instanceCapabilities: string[];
    instancePermissions: Array<{ actionClass: string; resource: string }>;
    workspaces: Array<{
        workspaceId: string;
        workspaceRole: string | null;
        permissions: Array<{ actionClass: string; resource: string }>;
    }>;
};
type Probe = {
    status: "added" | "absent" | "unconfirmed" | "denied";
    role: string | null;
    cap: WorkspaceAgentEffectiveCap | null;
};

/** 一次自动检查的工作区数；「继续检查」按同样步长追加，避免打开抽屉就打出 N 个请求。 */
const PROBE_STEP = 5;

const queryClient = useQueryClient();

const props = defineProps<{
    member: ApiOrgUnitMember | null;
}>();
const emit = defineEmits<{ close: [] }>();
const t = useT();
const router = useRouter();

const workspaces = ref<Array<{ id: string; name: string }>>([]);
const listState = ref<"idle" | "loading" | "ready" | "error">("idle");
const probes = ref<Record<string, Probe>>({});
const catalogAtoms = ref<Array<{ name: string; displayName?: string; description?: string }>>([]);
const checked = ref(0);
const probeGoal = ref(0);
const presets = ref<ApiPreset[]>([]);
const projection = ref<Projection | null>(null);
const search = ref("");
const selected = ref<string[]>([]);
const addBusy = ref(false);
const addProblem = ref("");
const confirmRemoveId = ref("");
const removeBusyId = ref("");

const kind = computed(() => props.member?.memberKind ?? "human");

function reset(): void {
    workspaces.value = [];
    listState.value = "idle";
    probes.value = {};
    catalogAtoms.value = [];
    checked.value = 0;
    probeGoal.value = 0;
    presets.value = [];
    projection.value = null;
    search.value = "";
    selected.value = [];
    addProblem.value = "";
    confirmRemoveId.value = "";
    removeBusyId.value = "";
}

function setProbe(workspaceId: string, probe: Probe): void {
    probes.value = { ...probes.value, [workspaceId]: probe };
}

function statusOf(workspaceId: string): Probe["status"] | "unknown" {
    return probes.value[workspaceId]?.status ?? "unknown";
}

function absorbProjection(next: Projection): void {
    projection.value = next;
    const byId = new Map(next.workspaces.map((row) => [row.workspaceId, row]));
    const merged: Record<string, Probe> = { ...probes.value };
    for (const workspace of workspaces.value) {
        const hit = byId.get(workspace.id);
        merged[workspace.id] = hit
            ? { status: "added", role: hit.workspaceRole, cap: null }
            : {
                  status: statusOf(workspace.id) === "denied" ? "denied" : "unconfirmed",
                  role: null,
                  cap: null,
              };
    }
    probes.value = merged;
    // 一次投影已覆盖全部工作区成员关系，不必再逐个探测。
    checked.value = workspaces.value.length;
    probeGoal.value = workspaces.value.length;
}

async function loadPresets(): Promise<void> {
    try {
        // 与角色绑定面板/写入面板共用实例预设目录（键族见 rbacQueries）。
        presets.value = await queryClient.query({
            queryKey: rbacQueryKeys.presets(),
            queryFn: fetchPresets,
        });
    } catch (cause) {
        // 缺少 MANAGE_ROLES 时上限列显示「—」；有效权限仍由投影给出，不因此报错。
        logger.warn("Failed to list presets for the member detail sheet: " + String(cause));
    }
}

async function loadAtomCatalog(): Promise<void> {
    try {
        catalogAtoms.value = (await api.presetsCatalog()).atoms;
    } catch (cause) {
        // The member detail remains readable without descriptions; atoms fall back to the
        // localized preset label or the wire code.
        logger.warn("Failed to read the permission-atom catalog: " + String(cause));
    }
}

/**
 * Effective-cap rows carry only the canonical atom code. Reuse the
 * server-localized names and descriptions from the permission catalog instead
 * of printing the machine code; an atom outside the catalog still falls back.
 */
const atomMeta = computed(() => {
    const meta = new Map<string, { label?: string; description?: string }>();
    for (const atom of catalogAtoms.value) {
        meta.set(atom.name, { label: atom.displayName, description: atom.description });
    }
    for (const preset of presets.value) {
        for (const atom of preset.atoms) {
            const existing = meta.get(atom.name);
            meta.set(atom.name, {
                label: existing?.label ?? atom.displayName,
                description: existing?.description ?? atom.description,
            });
        }
    }
    return meta;
});

function atomFields(code: string) {
    const meta = atomMeta.value.get(code);
    return { label: meta?.label, description: meta?.description };
}

/** 权限原子行 = 自身字段 + 派生显示字段。抽成具名函数：在 `map` 回调里展开会被 `oxc/no-map-spread` 拦。 */
function permissionAtomRow(atom: { actionClass: string; resource: string }): AtomRow {
    return {
        actionClass: atom.actionClass,
        resource: atom.resource,
        ...atomFields(atom.actionClass),
    };
}

async function probeHuman(workspace: { id: string; name: string }): Promise<void> {
    if (!props.member || projection.value) return;
    try {
        absorbProjection(
            await api.getMemberEffectivePermissions(workspace.id, props.member.memberId),
        );
    } catch (cause) {
        const notFound = cause instanceof ApiError && cause.problem.status === 404;
        if (!notFound) {
            logger.warn(
                "Failed to evaluate member permissions in " + workspace.id + ": " + String(cause),
            );
        }
        setProbe(workspace.id, {
            status: notFound ? "unconfirmed" : "denied",
            role: null,
            cap: null,
        });
    }
}

async function probeAgent(workspace: { id: string; name: string }): Promise<void> {
    if (!props.member) return;
    try {
        const cap = await api.getWorkspaceAgentEffectiveCap(workspace.id, props.member.memberId);
        setProbe(workspace.id, { status: "added", role: null, cap });
    } catch (cause) {
        // 契约：未绑定的工作区答 403（与不可读同形），界面只说「未加入或不可读」。
        const absent = cause instanceof ApiError && cause.problem.status === 403;
        if (!absent) {
            logger.warn("Failed to read agent cap in " + workspace.id + ": " + String(cause));
        }
        setProbe(workspace.id, {
            status: absent ? "unconfirmed" : "denied",
            role: null,
            cap: null,
        });
    }
}

async function runProbes(limit: number): Promise<void> {
    const member = props.member;
    if (!member || listState.value !== "ready") return;
    const end = Math.min(limit, workspaces.value.length);
    for (let index = checked.value; index < end; index += 1) {
        const workspace = workspaces.value[index];
        if (!workspace) continue;
        checked.value = index + 1;
        if (member.memberKind === "human") await probeHuman(workspace);
        else await probeAgent(workspace);
        if (projection.value) break;
    }
    checked.value = Math.max(checked.value, end);
    probeGoal.value = Math.max(probeGoal.value, end);
}

function probeMore(): void {
    probeGoal.value = Math.min(probeGoal.value + PROBE_STEP, workspaces.value.length);
    void runProbes(probeGoal.value);
}

async function load(): Promise<void> {
    reset();
    if (!props.member) return;
    listState.value = "loading";
    try {
        workspaces.value = (await api.listWorkspaces()).map((workspace) => ({
            id: workspace.id,
            name: workspace.name,
        }));
        listState.value = "ready";
    } catch (cause) {
        logger.warn("Failed to list workspaces for the member detail sheet: " + String(cause));
        listState.value = "error";
        return;
    }
    if (props.member.memberKind === "human") void loadPresets();
    void loadAtomCatalog();
    probeGoal.value = Math.min(PROBE_STEP, workspaces.value.length);
    await runProbes(probeGoal.value);
}

async function probeOne(workspaceId: string, keepAddedOnFailure = false): Promise<void> {
    const member = props.member;
    if (!member) return;
    const workspace = workspaces.value.find((entry) => entry.id === workspaceId);
    if (!workspace) return;
    try {
        if (member.memberKind === "human") {
            absorbProjection(await api.getMemberEffectivePermissions(workspaceId, member.memberId));
        } else {
            const cap = await api.getWorkspaceAgentEffectiveCap(workspaceId, member.memberId);
            setProbe(workspaceId, { status: "added", role: null, cap });
        }
    } catch (cause) {
        if (keepAddedOnFailure) {
            setProbe(workspaceId, { status: "added", role: null, cap: null });
        } else {
            logger.warn("Failed to refresh workspace row: " + String(cause));
        }
    }
}

function problemOf(cause: unknown): string {
    if (cause instanceof ApiError) {
        const code = cause.problem.code ? cause.problem.code + " · " : "";
        return code + (cause.problem.detail ?? cause.message);
    }
    if (cause instanceof Error) return cause.message;
    return String(cause);
}

async function resolveUsername(): Promise<string> {
    const member = props.member;
    if (!member) throw new Error(t("orgMembers.detailWorkspacesHumanUsernameMissing"));
    try {
        // 组织成员读面不带 username；账号加入工作区的写面按 username 定位。
        const detail = await request<{ username?: string | null }>(
            "/users/" + encodeURIComponent(member.memberId),
        );
        if (typeof detail?.username === "string" && detail.username.trim()) {
            return detail.username.trim();
        }
    } catch (cause) {
        logger.warn("Failed to read the member username: " + String(cause));
    }
    const fallback = member.displayName?.trim() ?? "";
    if (!fallback) throw new Error(t("orgMembers.detailWorkspacesHumanUsernameMissing"));
    return fallback;
}

async function addSelected(): Promise<void> {
    const member = props.member;
    if (!member || addBusy.value || !selected.value.length) return;
    addBusy.value = true;
    addProblem.value = "";
    const failures: string[] = [];
    try {
        const username = member.memberKind === "human" ? await resolveUsername() : "";
        for (const workspaceId of selected.value) {
            try {
                if (member.memberKind === "human") {
                    await api.addWorkspaceMember(workspaceId, { username, role: "EDITOR" });
                    await probeOne(workspaceId, true);
                } else {
                    await api.updateWorkspaceAgentCap(workspaceId, member.memberId);
                    await probeOne(workspaceId, true);
                }
            } catch (cause) {
                failures.push(problemOf(cause));
            }
        }
        selected.value = [];
        if (failures.length) addProblem.value = failures.join(" · ");
    } catch (cause) {
        addProblem.value = problemOf(cause);
    } finally {
        addBusy.value = false;
    }
}

async function removeFromWorkspace(workspaceId: string): Promise<void> {
    const member = props.member;
    if (!member || removeBusyId.value) return;
    removeBusyId.value = workspaceId;
    addProblem.value = "";
    try {
        if (member.memberKind === "human") {
            await api.removeWorkspaceMember(workspaceId, member.memberId);
            if (projection.value) {
                projection.value = {
                    ...projection.value,
                    workspaces: projection.value.workspaces.filter(
                        (row) => row.workspaceId !== workspaceId,
                    ),
                };
            }
        } else {
            await api.deleteWorkspaceAgent(workspaceId, member.memberId);
        }
        setProbe(workspaceId, { status: "absent", role: null, cap: null });
        confirmRemoveId.value = "";
    } catch (cause) {
        addProblem.value = problemOf(cause);
    } finally {
        removeBusyId.value = "";
    }
}

function openWorkspace(workspaceId: string): void {
    const member = props.member;
    if (!member) return;
    const location =
        member.memberKind === "agent_principal"
            ? { path: workspacePath(workspaceId), query: { agent: member.memberId } }
            : { path: workspacePath(workspaceId) };
    void router.push(location);
    emit("close");
}

const addedRows = computed(() =>
    workspaces.value.filter((workspace) => statusOf(workspace.id) === "added"),
);
const addedWorkspaceIds = computed(() => addedRows.value.map((workspace) => workspace.id));

const statuses = computed(() => {
    const result: Record<string, Probe["status"] | "unknown"> = {};
    for (const workspace of workspaces.value) result[workspace.id] = statusOf(workspace.id);
    return result;
});

function rolePreset(role: string | null): ApiPreset | null {
    if (!role) return null;
    return presets.value.find((preset) => preset.name === "WS_" + role) ?? null;
}

function packLabel(role: string | null): string {
    const preset = rolePreset(role);
    return preset
        ? t("orgMembers.detailWorkspacesPack", { name: preset.displayName })
        : t("orgMembers.detailWorkspacesPackBaseline");
}

function rowPackLabel(workspaceId: string): string {
    if (kind.value === "agent_principal") {
        return probes.value[workspaceId]?.cap?.capSource.binding === "role-binding"
            ? t("orgMembers.detailWorkspacesPackInherited")
            : t("orgMembers.detailWorkspacesPackBaseline");
    }
    return packLabel(probes.value[workspaceId]?.role ?? null);
}

function selfAtoms(): AtomRow[] | null {
    const row = projection.value;
    if (!row) return null;
    return [
        ...row.instanceCapabilities.map((code) => ({
            actionClass: code,
            ...atomFields(code),
        })),
        ...row.instancePermissions.map(permissionAtomRow),
    ];
}

function ceilingAtoms(role: string | null): AtomRow[] | null {
    const preset = rolePreset(role);
    if (!preset) return null;
    return preset.atoms.map((atom) => ({
        actionClass: atom.name,
        resource: String(atom.resource),
        label: atom.displayName ?? atom.name,
        description: atom.description,
    }));
}

function effectiveAtoms(workspaceId: string): AtomRow[] | null {
    const row = projection.value?.workspaces.find((entry) => entry.workspaceId === workspaceId);
    if (!row) return null;
    return row.permissions.map(permissionAtomRow);
}

function agentAtoms(cap: WorkspaceAgentEffectiveCap | null): AtomRow[] | null {
    if (!cap) return null;
    return cap.effectiveCap.map((atom) => ({
        actionClass: atom.actionClass,
        resource: atom.resource,
        ...atomFields(atom.actionClass),
    }));
}

watch(
    () => [props.member?.memberId, props.member?.memberKind] as const,
    () => void load(),
    { immediate: true },
);
</script>

<template>
    <section class="border-t pt-4" data-testid="org-member-detail-workspaces">
        <h3 class="text-sm font-semibold">{{ t("orgMembers.detailWorkspacesTitle") }}</h3>
        <p class="mt-1 text-xs text-muted-foreground">
            {{ t("orgMembers.detailWorkspacesDesc") }}
        </p>
        <p
            v-if="listState === 'loading'"
            class="mt-2 text-sm text-muted-foreground"
            data-testid="org-member-detail-workspaces-loading"
        >
            {{ t("orgMembers.detailWorkspacesLoading") }}
        </p>
        <p
            v-else-if="listState === 'error'"
            class="mt-2 text-sm text-destructive"
            data-testid="org-member-detail-workspaces-error"
        >
            {{ t("orgMembers.detailWorkspacesLoadError") }}
        </p>
        <template v-else-if="listState === 'ready'">
            <p
                class="mt-1 text-xs text-muted-foreground"
                data-testid="org-member-detail-workspaces-probe"
            >
                {{
                    t("orgMembers.detailWorkspacesProbe", {
                        checked,
                        total: workspaces.length,
                    })
                }}
                <span class="ms-1">{{ t("orgMembers.detailWorkspacesProbeHint") }}</span>
            </p>
            <Button
                v-if="checked < workspaces.length"
                type="button"
                variant="outline"
                size="sm"
                class="mt-1"
                data-testid="org-member-detail-workspaces-probe-more"
                @click="probeMore()"
            >
                {{ t("orgMembers.detailWorkspacesProbeMore") }}
            </Button>

            <ul
                v-if="addedRows.length"
                class="mt-3 flex flex-col gap-2"
                data-testid="org-member-detail-workspaces-rows"
            >
                <OrgMemberWorkspaceRow
                    v-for="workspace in addedRows"
                    :key="workspace.id"
                    :workspace="workspace"
                    :kind="kind"
                    :pack-label="rowPackLabel(workspace.id)"
                    :self-atoms="selfAtoms()"
                    :ceiling-atoms="ceilingAtoms(probes[workspace.id]?.role ?? null)"
                    :effective-atoms="
                        kind === 'human'
                            ? effectiveAtoms(workspace.id)
                            : agentAtoms(probes[workspace.id]?.cap ?? null)
                    "
                    :confirming="confirmRemoveId === workspace.id"
                    :removing="removeBusyId === workspace.id"
                    :remove-disabled="
                        kind === 'agent_principal' && probes[workspace.id]?.cap?.bound === false
                    "
                    :remove-title="
                        kind === 'agent_principal' && probes[workspace.id]?.cap?.bound === false
                            ? t('orgMembers.detailWorkspacesRoleBoundHint')
                            : undefined
                    "
                    @open="openWorkspace(workspace.id)"
                    @request-remove="confirmRemoveId = workspace.id"
                    @confirm-remove="void removeFromWorkspace(workspace.id)"
                    @cancel-remove="confirmRemoveId = ''"
                />
            </ul>
            <p
                v-else
                class="mt-2 text-sm text-muted-foreground"
                data-testid="org-member-detail-workspaces-empty"
            >
                {{ t("orgMembers.detailWorkspacesEmpty") }}
            </p>

            <OrgMemberWorkspacePicker
                v-model:search="search"
                v-model:selected="selected"
                :workspaces="workspaces"
                :statuses="statuses"
                :busy="addBusy"
                :problem="addProblem"
                @submit="void addSelected()"
            />

            <OrgMemberActivitySection
                :member="member"
                :workspaces="workspaces"
                :preferred-workspace-ids="addedWorkspaceIds"
            />
        </template>
    </section>
</template>
