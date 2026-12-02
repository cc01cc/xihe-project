import { flushPromises, mount } from "@vue/test-utils";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { i18n } from "../../../../i18n";
import { request } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import DecisionContextCard from "../components/DecisionContextCard.vue";

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof actual.request>(),
    };
});

const mockedRequest = vi.mocked(request);

beforeEach(() => {
    i18n.global.locale.value = "en";
    mockedRequest.mockResolvedValue([
        {
            id: "decision-1",
            title: "Ship rollout",
            summary: "Finish the release gate.",
            projectKey: "XH",
            status: "effective",
            visibility: "private",
            decidedAt: null,
            href: "/decisions/decision-1",
            links: [
                {
                    type: "calendar",
                    id: "calendar-1",
                    title: "Release review",
                    subtitle: "",
                    status: "accepted",
                    visibility: "private",
                    masked: true,
                    href: "/calendar/calendar-1",
                },
            ],
        },
        {
            id: "decision-2",
            title: "Publish notes",
            summary: "Share the rollout notes.",
            projectKey: "XH",
            status: "effective",
            visibility: "workspace",
            decidedAt: null,
            href: "/decisions/decision-2",
            links: [],
        },
    ]);
});

afterEach(() => {
    i18n.global.locale.value = "zh-Hans";
    vi.clearAllMocks();
});

describe("DecisionContextCard", () => {
    it("renders decision context and visibility in English without raw keys", async () => {
        const wrapper = mount(DecisionContextCard, {
            props: { workspaceId: "workspace-1", projectKey: "XH" },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const card = wrapper.get('[data-testid="decision-context-card"]');
        expect(card.text()).toContain("Related effective decisions");
        expect(card.text()).toContain("Read-only; filtered by workspace and project.");
        expect(card.text()).toContain("Private");
        expect(card.text()).toContain("Workspace");
        expect(card.text()).toContain("Busy time");
        expect(card.text()).not.toContain("sessionSettings.relatedDecisions");
        expect(card.text()).not.toMatch(/\p{Script=Han}/u);
        wrapper.unmount();
    });
});
