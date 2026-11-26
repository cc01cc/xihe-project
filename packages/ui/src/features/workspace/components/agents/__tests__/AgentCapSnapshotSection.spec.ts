/**
 * task-1133 要求 2（F24 残余）：冻结上限徽标首屏只给摘要，全量收进折叠区。
 *
 * <p>判据三件：① 首屏有「已冻结 N 项」且不含逐项明细；② 展开后明细逐条可读（不丢信息）；
 * ③ 折叠态真的**不渲染**明细节点（不是 `display:none`）—— 把 `CollapsibleContent` 改成
 * `v-show` 会让第 ③ 条红。</p>
 */
import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { reactive } from "vue";
import { i18n } from "../../../../../i18n";
import AgentCapSnapshotSection from "../AgentCapSnapshotSection.vue";

function panelStub() {
    return reactive({
        saving: false,
        mcpServers: [] as Array<{ name: string }>,
        mcpState: "ready",
        mcpError: "",
        canManageWorkspaceAgents: true,
        startEditing: () => undefined,
        atomDisplayLabel: (action: string) => action,
    });
}

const AGENT = {
    principalId: "p-1",
    name: "Agent One",
    templateId: null,
    templateName: null,
    createdAt: "2026-11-25T00:00:00Z",
    permissionsSnapshot: [
        { actionClass: "chat.read", resource: "*" },
        { actionClass: "tool.run", resource: "ws-1" },
    ],
    capSource: "explicit",
    bound: true,
    disabled: false,
};

function mountSection() {
    return mount(AgentCapSnapshotSection, {
        props: {
            panel: panelStub() as never,
            agent: AGENT as never,
            workspaceId: "ws-1",
        },
        global: { plugins: [i18n], stubs: { RouterLink: true } },
    });
}

describe("task-1133 F24 冻结上限摘要 + 折叠", () => {
    it("首屏只给「已冻结 N 项」，明细不渲染；展开后逐条可读", async () => {
        const wrapper = mountSection();
        const cap = wrapper.get('[data-testid="workspace-agent-cap"]');
        expect(wrapper.get('[data-testid="workspace-agent-cap-summary"]').text()).toContain(
            "已冻结 2 项",
        );
        expect(cap.text()).not.toContain("chat.read");
        expect(cap.text()).not.toContain("tool.run");

        await wrapper.get('[data-testid="workspace-agent-cap-toggle-p-1"]').trigger("click");

        const expanded = wrapper.get('[data-testid="workspace-agent-cap"]').text();
        expect(expanded).toContain("chat.read");
        expect(expanded).toContain("tool.run");
        expect(expanded).toContain("ws-1");
    });
});
