import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import RunGroupHeader from "../components/RunGroupHeader.vue";
import { runShortCode } from "../runView";

/**
 * PLAN-0659 T1.1：run 头（runId 短码 + 主体名 + 状态徽标 + 耗时 + 折叠开关）。
 * 身份只用 `data-run-id` 全文断言（短码仅展示）。
 */
const i18n = createI18n({
    legacy: false,
    locale: "zh",
    messages: {
        zh: {
            chat: {
                runHeader: { toggle: "展开或折叠 run {run}" },
                followUpStatusCompleted: "已完成",
                followUpStatusFailed: "失败",
                derivedStateStatus: {
                    running: "运行中",
                    cancelling: "正在取消",
                },
                runState: { awaitingApproval: "等待审批", queued: "排队中" },
            },
            auditPanels: { sessionTitle: "审计" },
            errors: { technicalDetail: "技术详情" },
        },
    },
});

function mountHeader(props: Record<string, unknown> = {}) {
    return mount(RunGroupHeader, {
        props: {
            runId: "3f2a9c11-aaaa-bbbb-cccc-dddddddddddd",
            status: "succeeded",
            createdAt: "2026-11-04T10:00:00.000Z",
            terminalAt: "2026-11-04T10:00:03.400Z",
            principalName: "Atlas · 架构",
            collapsed: false,
            ...props,
        },
        global: { plugins: [i18n] },
    });
}

describe("RunGroupHeader", () => {
    it("renders run short code, principal, status and duration", () => {
        const wrapper = mountHeader();

        const header = wrapper.get('[data-testid="run-header"]');
        expect(header.attributes("data-run-id")).toBe("3f2a9c11-aaaa-bbbb-cccc-dddddddddddd");
        expect(header.attributes("data-run-status")).toBe("succeeded");
        expect(wrapper.get('[data-testid="run-header-run-id"]').text()).toBe(
            `run-${runShortCode("3f2a9c11-aaaa-bbbb-cccc-dddddddddddd")}`,
        );
        expect(wrapper.get('[data-testid="run-header-principal"]').text()).toContain("Atlas");
        expect(wrapper.get('[data-testid="run-header-status"]').text()).toBe("已完成");
        expect(wrapper.get('[data-testid="run-header-duration"]').text()).toBe("3.4s");
        expect(header.attributes("data-failed")).toBeUndefined();
    });

    it("marks failed runs on the collapsed header line (no expand needed)", () => {
        const wrapper = mountHeader({ status: "failed", terminalOutcome: "error" });

        const header = wrapper.get('[data-testid="run-header"]');
        expect(header.attributes("data-failed")).toBe("true");
        expect(wrapper.get('[data-testid="run-header-status"]').classes().join(" ")).toContain(
            "text-destructive",
        );
    });

    it("shows the readable failure reason first and keeps the code in technical details", () => {
        const wrapper = mountHeader({
            status: "failed",
            terminalOutcome: "error",
            collapsed: true,
            failureReason: "对话流中断，请重试",
            failureCode: "AGENT_STREAM_FAILED",
            failureDetail: "provider failed",
        });

        const failure = wrapper.get('[data-testid="run-header-failure"]');
        expect(failure.attributes("open")).toBeUndefined();
        const summary = wrapper.get('[data-testid="run-header-failure-summary"]');
        expect(summary.text()).toContain("对话流中断，请重试");
        expect(summary.text()).not.toContain("AGENT_STREAM_FAILED");
        const details = wrapper.get('[data-testid="run-header-failure-details"]');
        expect(details.text()).toContain("AGENT_STREAM_FAILED");
        expect(details.text()).toContain("provider failed");
    });

    it("reflects collapsed state and emits toggle", async () => {
        const wrapper = mountHeader({ collapsed: true });
        const toggle = wrapper.get('[data-testid="run-header-toggle"]');
        expect(toggle.attributes("aria-expanded")).toBe("false");

        await toggle.trigger("click");
        expect(wrapper.emitted("toggle")).toHaveLength(1);
    });

    it("omits duration while the run is still active (no terminalAt)", () => {
        const wrapper = mountHeader({ status: "running", terminalAt: null });
        expect(wrapper.find('[data-testid="run-header-duration"]').exists()).toBe(false);
    });

    it("uses the shared motion primitive for live and terminal status transitions", () => {
        const running = mountHeader({ status: "running", terminalAt: null });
        expect(
            running.get('[data-testid="run-header-motion"]').attributes("data-motion-state"),
        ).toBe("running");
        expect(running.get('[data-testid="run-header-motion"]').classes()).toContain(
            "animate-spin",
        );

        const succeeded = mountHeader();
        expect(
            succeeded.get('[data-testid="run-header-motion"]').attributes("data-motion-state"),
        ).toBe("completed");
        expect(succeeded.get('[data-testid="run-header-motion"]').classes()).not.toContain(
            "animate-spin",
        );
        expect(
            succeeded
                .get('[data-testid="run-header-status"]')
                .get("[data-status-state]")
                .attributes("data-status-state"),
        ).toBe("succeeded");
    });

    it("renders awaiting approval as a static warning, not a running spinner", () => {
        const wrapper = mountHeader({ status: "awaiting_approval", terminalAt: null });
        const motion = wrapper.get('[data-testid="run-header-motion"]');

        expect(motion.attributes("data-motion-state")).toBe("pending");
        expect(motion.classes()).not.toContain("animate-spin");
        expect(motion.classes().join(" ")).toContain("text-amber-600");
        expect(motion.classes().join(" ")).toContain("circle-alert");
        expect(wrapper.get('[data-testid="run-header-status"]').text()).toBe("等待审批");
    });

    it("exposes a labelled audit entry that emits openAudit", async () => {
        const wrapper = mountHeader();
        const audit = wrapper.get('[data-testid="run-header-audit"]');

        expect(audit.attributes("aria-label")).toBe("审计");
        await audit.trigger("click");
        expect(wrapper.emitted("openAudit")).toHaveLength(1);
    });
});
