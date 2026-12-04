import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { i18n } from "../../../../i18n";
import { request } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import DecisionsView from "../DecisionsView.vue";

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof actual.request>(),
    };
});

const routeState = vi.hoisted(() => ({
    params: { workspaceId: "11111111-1111-4111-8111-111111111111" } as Record<string, string>,
    query: {} as Record<string, string>,
}));

vi.mock("vue-router", () => ({
    useRoute: () => routeState,
}));

const requestMock = vi.mocked(request);
const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const DECISION = "22222222-2222-4222-8222-222222222222";
const TASK = "33333333-3333-4333-8333-333333333333";

function decisionRow(overrides: Record<string, unknown> = {}) {
    return {
        id: DECISION,
        workspaceId: WORKSPACE,
        projectKey: "XH",
        title: "Ship rollout",
        summary: "Finish the release gate.",
        status: "effective",
        visibility: "workspace",
        decidedBy: null,
        decidedByType: null,
        decidedAt: null,
        replaces: [],
        revisitWhen: null,
        deferUntil: null,
        refs: [],
        evidence: [],
        optionsConsidered: [],
        createdBy: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        createdByType: "human",
        createdAt: "2026-12-02T00:00:00Z",
        updatedAt: "2026-12-02T00:00:00Z",
        voidReason: null,
        unfulfilled: true,
        reviewDue: false,
        ...overrides,
    };
}

beforeEach(() => {
    vi.clearAllMocks();
    routeState.query = { focus: `decision:${DECISION}` };
    requestMock.mockResolvedValue([decisionRow()]);
});

describe("DecisionsView focus", () => {
    it("switches to the target screen and marks the focused decision", async () => {
        const wrapper = mount(DecisionsView, {
            global: { plugins: [i18n] },
        });
        await flushPromises();
        await wrapper.vm.$nextTick();

        expect(wrapper.get(`[data-testid="decision-${DECISION}"]`).attributes("data-focused")).toBe(
            "true",
        );
        expect(wrapper.find('[data-testid="decisions-empty-unfulfilled"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("renders known refs as entity links and keeps unknown refs readable", async () => {
        requestMock.mockResolvedValue([
            decisionRow({
                refs: [
                    { type: "task", id: TASK },
                    { type: "mystery", id: "opaque" },
                ],
            }),
        ]);

        const wrapper = mount(DecisionsView, {
            global: { plugins: [i18n] },
        });
        await flushPromises();
        await wrapper.vm.$nextTick();

        expect(wrapper.get(`[data-testid="decision-ref-task:${TASK}"]`).attributes("href")).toBe(
            `/workbench/${WORKSPACE}/tasks?focus=task:${TASK}`,
        );
        expect(wrapper.text()).toContain("mystery:opaque");
        expect(wrapper.find('[data-testid="decision-ref-mystery:opaque"]').exists()).toBe(false);
        wrapper.unmount();
    });
});
