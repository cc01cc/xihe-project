import { ref } from "vue";
import type {
    AgentRoleBinding,
    AgentSkillBinding,
    ApiPreset,
    DelegateSpawnSessions,
    WorkspaceAgentBinding,
    WorkspaceAgentEffectiveCap,
    WorkspaceAgentMemory,
    WorkspaceAgentPermission,
} from "../../../composables/api";
import type { AgentSkillCandidate } from "../components/agentSkillCandidates";
import type { MyMemoryExport, MyMemoryRow } from "../components/agentMemoryPartitions";

/**
 * WorkspaceAgentsPanel 的**状态容器**（task-1098 tranche2）。
 *
 * <p>面板原本是 1570 行 `<script setup>`；拆成「状态容器 + 按域 action composable」后，
 * 每个 action 文件用同一组 ref（ref 身份稳定，可安全解构），行为与原实现逐行对应。</p>
 */
export interface WorkspaceAgentBindableCandidate {
    principalId: string;
    name: string;
    origin: "USER" | "SYSTEM_PRESET";
    disabled: boolean;
    isDefault: boolean;
    bindable: boolean;
    unbindableReason: string | null;
}

export interface McpServerOption {
    name: string;
    canonicalId: string | null;
}

export function createAgentsPanelState() {
    return {
        agents: ref<WorkspaceAgentBinding[]>([]),
        loading: ref(false),
        saving: ref(false),
        error: ref(""),
        status: ref(""),
        defaultAgentBusy: ref<string | null>(null),
        defaultAgentError: ref(""),

        candidates: ref<WorkspaceAgentBindableCandidate[]>([]),
        candidatesState: ref<"loading" | "ready" | "forbidden" | "failed">("loading"),
        candidatesErrorCode: ref(""),

        permissions: ref<WorkspaceAgentPermission[]>([]),
        editingPrincipalId: ref<string | null>(null),
        effectiveCap: ref<WorkspaceAgentEffectiveCap | null>(null),
        effectiveCapLoading: ref(false),
        effectiveCapError: ref(""),
        capMode: ref<"inherit" | "explicit">("explicit"),

        memoryPrincipalId: ref<string | null>(null),
        memories: ref<WorkspaceAgentMemory[]>([]),
        memoryState: ref<"idle" | "loading" | "ready" | "failed">("idle"),
        memoryError: ref(""),
        memoryCreateOpen: ref(false),
        memoryCreateContent: ref(""),
        memoryCreatePinned: ref(false),
        memoryEditingId: ref<string | null>(null),
        memoryEditContent: ref(""),
        memoryEditPinned: ref(false),
        memoryPendingArchiveId: ref<string | null>(null),
        memoryWriteBusy: ref(false),
        memoryActionError: ref(""),
        memoryToggleBusy: ref(false),
        memoryToggleError: ref(""),
        showArchivedMemories: ref(false),
        /**
         * task-1918: the "mine" partition comes from the subject export face. It is current-user
         * scoped and may contain rows of several agents, so it is never merged into `memories`.
         */
        myMemories: ref<MyMemoryRow[]>([]),
        myMemoryExport: ref<MyMemoryExport | null>(null),
        myMemoryState: ref<"idle" | "loading" | "ready" | "failed">("idle"),
        myMemoryError: ref(""),
        myMemoryBusyId: ref<string | null>(null),
        myMemoryActionError: ref(""),
        myMemoryExportBusy: ref(false),

        rbacPrincipalId: ref<string | null>(null),
        agentRoles: ref<AgentRoleBinding[]>([]),
        agentSkills: ref<AgentSkillBinding[]>([]),
        rbacState: ref<"idle" | "loading" | "ready" | "failed">("idle"),
        rbacError: ref(""),
        roleCandidates: ref<ApiPreset[]>([]),
        skillCandidates: ref<AgentSkillCandidate[]>([]),
        selectedRoleId: ref(""),
        selectedSkillId: ref(""),
        rbacBusy: ref(false),
        rbacActionError: ref(""),

        mcpServers: ref<McpServerOption[]>([]),
        mcpState: ref<"idle" | "loading" | "ready" | "failed">("idle"),
        mcpError: ref(""),
        selectedPresetId: ref(""),
        presetImportMessage: ref(""),

        spawnPrincipalId: ref<string | null>(null),
        spawnSessions: ref<DelegateSpawnSessions | null>(null),
        spawnState: ref<"idle" | "loading" | "ready" | "forbidden" | "failed">("idle"),
        spawnError: ref(""),
        spawnIncludeArchived: ref(false),

        archiveStatusSupported: ref(true),
        unbindConfirmationId: ref<string | null>(null),
        disableConfirmationId: ref<string | null>(null),

        capabilityState: ref<"loading" | "ready" | "failed">("loading"),
        instanceAtoms: ref<string[]>([]),
        workspaceAtoms: ref<string[]>([]),

        appliedExpandId: ref<string | null>(null),
        appliedCapExpandId: ref<string | null>(null),

        principalDetailTarget: ref<WorkspaceAgentBinding | null>(null),
        principalDetailOpen: ref(false),
    };
}

export type AgentsPanelState = ReturnType<typeof createAgentsPanelState>;
