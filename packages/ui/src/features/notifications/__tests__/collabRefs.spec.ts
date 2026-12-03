import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";

import { i18n } from "../../../i18n";
import { request } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import DecisionGapAlert from "../components/DecisionGapAlert.vue";
import DecisionContextCard from "../../workspace/chat/components/DecisionContextCard.vue";

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof request>(),
    };
});

const requestMock = vi.mocked(request);
const WORKSPACE = "11111111-1111-4111-8111-111111111111";
const DECISION = "22222222-2222-4222-8222-222222222222";

beforeEach(() => {
    vi.clearAllMocks();
});

describe("collaboration refs UI", () => {
    it("loads decision gaps and derives their routes from structured refs", async () => {
        requestMock.mockImplementation(async () => {
            return [
                {
                    id: DECISION,
                    title: "Decision title",
                    summary: "Decision summary",
                    projectKey: "project-x",
                    status: "effective",
                    visibility: "workspace",
                    unfulfilled: true,
                },
            ];
        });

        const wrapper = mount(DecisionGapAlert, {
            props: { workspaceId: WORKSPACE },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        expect(requestMock).toHaveBeenCalledTimes(1);
        expect(requestMock.mock.calls[0]?.[0]).toContain(
            `/workspaces/${WORKSPACE}/decisions?screen=unfulfilled`,
        );
        expect(wrapper.get("a").attributes("href")).toBe(
            `/workbench/${WORKSPACE}/decisions?focus=decision:${DECISION}`,
        );
    });

    it("renders zero decision gaps as a neutral healthy state, not a warning", async () => {
        const wrapper = mount(DecisionGapAlert, {
            props: { workspaceId: WORKSPACE, decisions: [] },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const alert = wrapper.get('[data-testid="decision-gap-alert"]');
        expect(alert.attributes("data-state")).toBe("healthy");
        expect(alert.attributes("aria-live")).toBeUndefined();
        expect(alert.classes()).not.toContain("bg-amber-500/10");
        expect(alert.text()).toContain("没有落空决策");
        expect(alert.text()).not.toContain("生效未落实");
    });

    it("renders effective decision context and does not issue one get per decision", async () => {
        requestMock.mockResolvedValue([
            {
                id: DECISION,
                title: "Decision title",
                summary: "Decision summary",
                projectKey: "project-x",
                status: "effective",
                visibility: "workspace",
                decidedAt: "2026-12-01T00:00:00Z",
                workspaceId: WORKSPACE,
                links: [
                    {
                        type: "calendar",
                        id: "33333333-3333-4333-8333-333333333333",
                        workspaceId: WORKSPACE,
                        title: "Busy",
                        subtitle: "2026-12-01T09:00:00Z - 2026-12-01T10:00:00Z",
                        status: "accepted",
                        visibility: "workspace",
                        masked: true,
                    },
                ],
            },
        ]);

        const wrapper = mount(DecisionContextCard, {
            props: { workspaceId: WORKSPACE, projectKey: "project-x" },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        expect(requestMock).toHaveBeenCalledTimes(1);
        expect(String(requestMock.mock.calls[0]?.[0])).toContain(
            `/workspaces/${WORKSPACE}/refs/decision-context?projectKey=project-x`,
        );
        expect(wrapper.text()).toContain("Decision title");
        expect(wrapper.text()).toContain("忙碌时段");
        expect(wrapper.findAll("a")).toHaveLength(2);
    });
});
