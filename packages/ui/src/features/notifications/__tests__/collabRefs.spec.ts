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
    it("loads decision gaps and their server hrefs with exactly two requests", async () => {
        requestMock.mockImplementation(async (url) => {
            if (String(url).includes("/refs/resolve")) {
                return [
                    {
                        type: "decision",
                        id: DECISION,
                        title: "Decision title",
                        href: `/workspace/${WORKSPACE}/decisions?decisionId=${DECISION}`,
                    },
                ];
            }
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

        expect(requestMock).toHaveBeenCalledTimes(2);
        expect(requestMock.mock.calls[0]?.[0]).toContain(
            `/workspaces/${WORKSPACE}/decisions?screen=unfulfilled`,
        );
        expect(wrapper.get("a").attributes("href")).toBe(
            `/workspace/${WORKSPACE}/decisions?decisionId=${DECISION}`,
        );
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
                href: `/workspace/${WORKSPACE}/decisions?decisionId=${DECISION}`,
                links: [
                    {
                        type: "calendar",
                        id: "33333333-3333-4333-8333-333333333333",
                        title: "Busy",
                        subtitle: "2026-12-01T09:00:00Z - 2026-12-01T10:00:00Z",
                        status: "accepted",
                        visibility: "workspace",
                        masked: true,
                        href: `/calendar?workspaceId=${WORKSPACE}&eventId=33333333-3333-4333-8333-333333333333`,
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
