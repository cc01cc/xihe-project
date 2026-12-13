import { config, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { reactive } from "vue";
import { createPinia } from "pinia";
import MobileChatSheet from "../components/MobileChatSheet.vue";
import { i18n } from "../../../i18n";

const agentState = reactive({
    status: "idle",
    currentToolCall: null,
    pendingApprovals: [] as Array<{ sessionId?: string; state?: string }>,
});

vi.mock("../../../stores/agent", () => ({
    useAgentStore: () => ({ agentState }),
}));
// MobileChatSheet reads sessionStore.sessions for agentPrincipalId (cad8e727);
// keep it mocked like the agent store so the component does not need an active Pinia.
vi.mock("../../../stores/session", () => ({
    useSessionStore: () => ({ sessions: [] }),
}));
// cad8e727 added useI18n() to the component setup；夹具用真实 locale 后不再需要替 `t`。
// 夹具用**真实 locale**（注入 `../../../i18n` 的 i18n 实例）：`t` 若原样回显键名，
// 渲染结果里就会出现裸键（护栏判红）。
(config.global.plugins ??= []).push(i18n);
vi.mock("../../../components/ui/sheet/Sheet.vue", () => ({
    default: { template: "<div><slot /></div>" },
}));
vi.mock("../../../components/ui/sheet/SheetContent.vue", () => ({
    default: {
        name: "SheetContent",
        emits: ["pointerDownOutside"],
        template: "<div><slot /></div>",
    },
}));
vi.mock("../../../components/ui/sheet/SheetHeader.vue", () => ({
    default: { template: "<div><slot /></div>" },
}));
vi.mock("../../../components/ui/sheet/SheetTitle.vue", () => ({
    default: { template: "<div><slot /></div>" },
}));
vi.mock("../../../components/ui/sheet/SheetDescription.vue", () => ({
    default: { template: "<div><slot /></div>" },
}));
vi.mock("../chat/components/ChatPanel.vue", () => ({
    default: { template: "<div />" },
}));
// 成员面板不属于审批关闭行为；其深层图标与列表由对应组件测试覆盖。
vi.mock("../components/MobileMembersSheet.vue", () => ({
    default: { template: "<div />" },
}));
vi.mock("@lucide/vue", () => ({
    MessageCircle: { template: "<i />" },
}));

/**
 * The outside-dismissal guard must stay scoped to this sheet's session,
 * mirroring ChatPanel's approval filter.
 */
describe("MobileChatSheet approval dismissal guard", () => {
    beforeEach(() => {
        agentState.pendingApprovals = [];
    });

    function mountOpen(sessionId: string) {
        const wrapper = mount(MobileChatSheet, {
            props: { sessionId },
            // MobileChatSheet 新增参与者 store 后需要与应用相同的 Pinia 注入。
            global: { plugins: [createPinia()] },
        });
        (wrapper.vm as unknown as { toggle: () => void }).toggle();
        return wrapper;
    }

    function emitPointerDownOutside(wrapper: ReturnType<typeof mountOpen>) {
        const content = wrapper.findComponent({ name: "SheetContent" }),
            event = { preventDefault: vi.fn<() => void>() };
        content.vm.$emit("pointerDownOutside", event);
        return event;
    }

    it("keeps outside dismissal when another session has a pending approval", () => {
        agentState.pendingApprovals = [{ sessionId: "other-session", state: "pending" }];

        const event = emitPointerDownOutside(mountOpen("session-1"));

        expect(event.preventDefault).not.toHaveBeenCalled();
    });

    it("blocks outside dismissal while this session's approval is pending", () => {
        agentState.pendingApprovals = [{ sessionId: "session-1", state: "pending" }];

        const event = emitPointerDownOutside(mountOpen("session-1"));

        expect(event.preventDefault).toHaveBeenCalled();
    });
});
