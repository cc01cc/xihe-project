import { describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createMemoryHistory, createRouter } from "vue-router";
import { i18n } from "../../../../i18n";
import RunAnchorItem from "../components/RunAnchorItem.vue";
import type { DerivedRunAnchor } from "../derivedAnchors";
import { runShortCode } from "../runView";

/**
 * task-1 / D-1846：anchor 卡片（呈现层）。三条断言面：
 *  - 状态文案/tier 来自 `runStateView`（同一张表，不在这里另立词）；
 *  - 主体名优先、UUID 永不上屏、无名时退化为 run 短码（契约 A4.3）；
 *  - 整卡是真链接，点击 SPA 进入子会话并聚焦本 run（契约 A5）。
 */
function anchor(overrides: Partial<DerivedRunAnchor> = {}): DerivedRunAnchor {
    return {
        key: "run-1",
        runId: "11111111-2222-3333-4444-555555555555",
        sessionId: "child-session-1",
        workspaceId: "workspace-1",
        spawnedFromSessionId: "parent",
        startedAt: "2026-11-18T10:00:00.000Z",
        agentPrincipalId: "principal-xh",
        agentPrincipalName: "xh lead",
        subject: null,
        status: "running",
        terminalAt: null,
        ...overrides,
    };
}

function mountItem(value: DerivedRunAnchor) {
    return mount(RunAnchorItem, {
        props: { anchor: value },
        global: { plugins: [i18n] },
    });
}

describe("RunAnchorItem (task-1 derived anchor)", () => {
    it("shows the principal name, the derived status label and stays a real link", () => {
        const wrapper = mountItem(anchor({ status: "running" }));
        expect(wrapper.get('[data-testid="run-anchor-label"]').text()).toBe("xh lead");
        expect(wrapper.get('[data-testid="run-anchor-status"]').text()).toBe(
            i18n.global.t("chat.derivedStateStatus.running"),
        );
        expect(wrapper.get('[data-testid="run-anchor"]').attributes("data-anchor-tier")).toBe(
            "active",
        );
        // 在途不显示耗时（runView 的既有裁定：不引定时器重渲染）。
        expect(wrapper.find('[data-testid="run-anchor-duration"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="run-anchor-open"]').element.tagName).toBe("A");
        expect(wrapper.get('[data-testid="run-anchor-open"]').attributes("href")).toBe(
            `/workbench/workspace-1/session/child-session-1?focus=run:11111111-2222-3333-4444-555555555555`,
        );
        // UUID 不上屏（DEV-032）；身份只在 DOM 属性上供断言/排障。
        expect(wrapper.text()).not.toContain("1111");
        expect(wrapper.get('[data-testid="run-anchor"]').attributes("data-anchor-run-id")).toBe(
            "11111111-2222-3333-4444-555555555555",
        );
    });

    it("updates in place: terminal status keeps the same DOM identity and gains a duration", () => {
        const running = mountItem(anchor({ status: "running" }));
        const done = mountItem(
            anchor({ status: "succeeded", terminalAt: "2026-11-18T10:00:03.400Z" }),
        );

        expect(done.get('[data-testid="run-anchor"]').attributes("data-anchor-session-id")).toBe(
            running.get('[data-testid="run-anchor"]').attributes("data-anchor-session-id"),
        );
        expect(done.get('[data-testid="run-anchor"]').attributes("data-anchor-tier")).toBe(
            "terminal",
        );
        expect(done.get('[data-testid="run-anchor-duration"]').text()).toBe("3.4s");
        expect(done.get('[data-testid="run-anchor-status"]').text()).toBe(
            i18n.global.t("chat.followUpStatusCompleted"),
        );
    });

    it("marks failures explicitly instead of staying silent (N4)", () => {
        const wrapper = mountItem(
            anchor({ status: "failed", terminalAt: "2026-11-18T10:00:20.000Z" }),
        );
        const status = wrapper.get('[data-testid="run-anchor-status"]');
        expect(status.text()).toBe(i18n.global.t("chat.followUpStatusFailed"));
        expect(status.classes()).toContain("text-destructive");
        expect(wrapper.get('[data-testid="run-anchor"]').attributes("data-anchor-status")).toBe(
            "failed",
        );
    });

    it("falls back to a run short code when no principal name is resolvable (N5)", () => {
        const wrapper = mountItem(
            anchor({
                agentPrincipalName: null,
                subject: null,
                runId: "abcdef12-0000-0000-0000-0000",
            }),
        );
        expect(wrapper.get('[data-testid="run-anchor-label"]').text()).toBe(
            `run-${runShortCode("abcdef12-0000-0000-0000-0000")}`,
        );
    });

    it("renders no status label at all when the status is unknown (never guesses)", () => {
        const wrapper = mountItem(anchor({ status: null }));
        expect(wrapper.find('[data-testid="run-anchor-status"]').exists()).toBe(false);
        expect(wrapper.get('[data-testid="run-anchor"]').attributes("data-anchor-tier")).toBe(
            undefined,
        );
    });

    it("links to the child session with an accessible open label", () => {
        const wrapper = mountItem(anchor());
        expect(wrapper.get('[data-testid="run-anchor-open"]').attributes("aria-label")).toContain(
            "xh lead",
        );
        expect(wrapper.get('[data-testid="run-anchor-open"]').attributes("href")).toContain(
            "focus=run:",
        );
    });

    it("shows a distinct task name next to the principal when it is not an inherited title", () => {
        const wrapper = mountItem(anchor({ subject: "dsd 迁移方案" }));
        expect(wrapper.get('[data-testid="run-anchor-subject"]').text()).toBe("dsd 迁移方案");
    });

    it("previews the child session through the shared popover without nesting links", () => {
        const wrapper = mountItem(anchor());
        expect(wrapper.find('[data-slot="hover-card-trigger"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="run-anchor-open"] a').exists()).toBe(false);
        expect(wrapper.findAll("a")).toHaveLength(1);
    });

    it("focuses and highlights the addressed run on a deep link", async () => {
        const router = createRouter({
            history: createMemoryHistory(),
            routes: [
                {
                    path: "/workbench/:workspaceId/session/:sessionId",
                    component: { template: "<div />" },
                },
            ],
        });
        await router.push(
            "/workbench/workspace-1/session/parent?focus=run:11111111-2222-3333-4444-555555555555",
        );
        await router.isReady();
        expect(router.currentRoute.value.query.focus).toBe(
            "run:11111111-2222-3333-4444-555555555555",
        );
        const wrapper = mount(RunAnchorItem, {
            props: { anchor: anchor() },
            global: { plugins: [i18n, router] },
        });
        await flushPromises();

        expect(wrapper.get('[data-testid="run-anchor"]').attributes("data-focused")).toBe("true");
        wrapper.unmount();
    });
});
