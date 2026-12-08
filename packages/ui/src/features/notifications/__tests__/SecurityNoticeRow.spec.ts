import { beforeEach, describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import { useAuthStore } from "../../../stores/auth";
import SecurityNoticeRow from "../components/SecurityNoticeRow.vue";
import type { SecurityAccessNotice } from "../useSecurityNotices";

function notice(overrides: Partial<SecurityAccessNotice> = {}): SecurityAccessNotice {
    return {
        id: "22222222-2222-4222-8222-222222222222",
        notificationType: "agent_owner_access",
        actorUserId: "11111111-1111-4111-8111-111111111111",
        agentPrincipalId: "33333333-3333-4333-8333-333333333333",
        resourceType: "memory",
        resourceId: "memory-1",
        reason: "review request",
        result: "allowed",
        accessedAt: "2026-12-06T04:00:00Z",
        readAt: null,
        ...overrides,
    };
}

function mountRow(row: SecurityAccessNotice) {
    return mount(SecurityNoticeRow, {
        props: { row },
        global: { plugins: [i18n] },
    });
}

beforeEach(() => {
    setActivePinia(createPinia());
    useAuthStore().$patch({ user: { id: "11111111-1111-4111-8111-111111111111" } as never });
});

describe("SecurityNoticeRow（task-1999 行渲染）", () => {
    it("只显示访问元数据，不出现受保护正文或 secret", () => {
        const wrapper = mountRow(notice());

        expect(wrapper.text()).toContain("review request");
        expect(wrapper.text()).toContain("memory-1");
        expect(wrapper.text()).not.toContain("protected body");
        expect(wrapper.text()).not.toContain("api-key");
        expect(wrapper.find("[data-testid^='notifications-security-access']").exists()).toBe(true);
    });

    it("resourceType 切换为 scratchpad_notebook 与未知值都仍渲染一行中性标签", () => {
        const nextValue = mountRow(notice({ resourceType: "scratchpad_notebook" }));
        expect(nextValue.text()).toContain("临时记事本");
        expect(nextValue.find("article").exists()).toBe(true);

        const unknown = mountRow(notice({ resourceType: "future_resource" }));
        expect(unknown.text()).toContain("其他资源");
        expect(unknown.find("article").exists()).toBe(true);
    });

    it("notificationType 未知值同样走中性兜底，不静默丢弃整行", () => {
        const wrapper = mountRow(notice({ notificationType: "future_notice" }));
        expect(wrapper.text()).toContain("其他访问记录");
        expect(wrapper.find("article").exists()).toBe(true);
    });

    it("点击行发出 read 事件（已读由读模型统一处理）", async () => {
        const wrapper = mountRow(notice());
        await wrapper.get("article").trigger("click");
        expect(wrapper.emitted("read")).toHaveLength(1);
    });
});
