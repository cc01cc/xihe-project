/**
 * 工作区智能体 mock 的**可写内存态**（夹具与 handler 共用）。
 *
 * <p>`reset()` 会整体替换三个数组，所以两边都通过 `fixtureState.<集合>` 读写属性，
 * 而不是各自持一份引用 —— 只持引用的话 reset 之后就指向旧数组，写面会悄悄失效。</p>
 */
import type {
    MockAgentMemoryRow,
    MockAgentRoleBindingRow,
    MockWorkspaceAgentRow,
} from "./workspaceAgents";

export interface WorkspaceAgentFixtureState {
    agents: MockWorkspaceAgentRow[];
    memories: MockAgentMemoryRow[];
    roleBindings: MockAgentRoleBindingRow[];
}

export const fixtureState: WorkspaceAgentFixtureState = {
    agents: [],
    memories: [],
    roleBindings: [],
};
