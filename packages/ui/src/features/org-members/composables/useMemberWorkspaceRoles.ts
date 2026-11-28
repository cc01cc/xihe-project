import { computed, ref, type ComputedRef, type Ref } from "vue";
import { api, type ApiOrgUnitMember } from "../../../composables/api";
import { logger } from "../../../lib/logger";

/**
 * task-1496：成员详情「工作区成员角色」段的取数逻辑从抽屉里切出来。
 *
 * <p>为什么要切：`OrgMemberDetailSheet.vue` 是 file-size 基线内条目（只许变小），
 * 新增实例主体挂载点后需要等量腾出空间；这段取数自带上限、逐工作区容错与三态，
 * 是无状态边界，搬走不改行为。</p>
 *
 * <p>口径不变：逐个工作区拉成员表是 N 次请求、每次都可能 403 ⇒ 设上限并显示给用户；
 * 单个工作区 403 只把该行标成「无权查看」，不把整段打成错误。</p>
 */
export const WORKSPACE_PROBE_CAP = 5;

export interface WorkspaceRoleRow {
    workspaceId: string;
    workspaceName: string;
    role: string | null;
    denied: boolean;
}

export interface MemberWorkspaceRoles {
    wsRows: Ref<WorkspaceRoleRow[]>;
    wsChecked: Ref<number>;
    wsState: Ref<"idle" | "loading" | "done" | "error">;
    wsCapParams: ComputedRef<{ checked: number; cap: number }>;
    loadWorkspaceRoles: () => Promise<void>;
    resetWorkspaceRoles: () => void;
}

export function useMemberWorkspaceRoles(
    member: () => ApiOrgUnitMember | null,
): MemberWorkspaceRoles {
    const wsRows = ref<WorkspaceRoleRow[]>([]);
    const wsChecked = ref(0);
    const wsState = ref<"idle" | "loading" | "done" | "error">("idle");

    function resetWorkspaceRoles(): void {
        wsRows.value = [];
        wsChecked.value = 0;
        wsState.value = "idle";
    }

    async function loadWorkspaceRoles(): Promise<void> {
        const target = member();
        if (!target || target.memberKind !== "human" || wsState.value === "loading") return;
        wsState.value = "loading";
        wsRows.value = [];
        wsChecked.value = 0;
        let workspaces;
        try {
            workspaces = await api.listWorkspaces();
        } catch (cause) {
            logger.warn("Failed to list workspaces for the member detail sheet: " + String(cause));
            wsState.value = "error";
            return;
        }
        for (const workspace of workspaces.slice(0, WORKSPACE_PROBE_CAP)) {
            wsChecked.value += 1;
            let row: WorkspaceRoleRow;
            try {
                const members = await api.listWorkspaceMembers(workspace.id);
                const hit = members.find((candidate) => candidate.userId === target.memberId);
                row = {
                    workspaceId: workspace.id,
                    workspaceName: workspace.name,
                    role: hit?.role ?? null,
                    denied: false,
                };
            } catch (cause) {
                // 逐个容错：某个工作区 403 不能把整段打成错误 —— 「无权查看」与「查不到」是两件事。
                logger.warn(
                    "Failed to read members of workspace " + workspace.id + ": " + String(cause),
                );
                row = {
                    workspaceId: workspace.id,
                    workspaceName: workspace.name,
                    role: null,
                    denied: true,
                };
            }
            wsRows.value = [...wsRows.value, row];
        }
        wsState.value = "done";
    }

    const wsCapParams = computed(() => ({ checked: wsChecked.value, cap: WORKSPACE_PROBE_CAP }));

    return { wsRows, wsChecked, wsState, wsCapParams, loadWorkspaceRoles, resetWorkspaceRoles };
}
