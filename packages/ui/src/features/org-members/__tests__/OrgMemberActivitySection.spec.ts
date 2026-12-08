import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { ApiError, request } from "../../../composables/api";
import { i18n } from "../../../i18n";
import OrgMemberActivitySection from "../components/OrgMemberActivitySection.vue";
import type * as apiModule from "../../../composables/api";

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return { ...actual, request: vi.fn<typeof apiModule.request>() };
});

const mockedRequest = vi.mocked(request, true);
const MEMBER_ID = "10000000-0000-4000-8000-000000000001";
const WORKSPACE_ID = "20000000-0000-4000-8000-000000000001";
const READABLE_ID = "30000000-0000-4000-8000-000000000001";
const HIDDEN_ID = "30000000-0000-4000-8000-000000000002";

function summary(overrides: Record<string, unknown> = {}) {
    return {
        workspaceId: WORKSPACE_ID,
        subjectUserId: MEMBER_ID,
        sessions: {
            counts: { all: 2, owned: 1, participant: 1 },
            sessions: [
                {
                    id: READABLE_ID,
                    title: "readable subject session",
                    readable: true,
                    archived: false,
                    role: "OWNER",
                    kind: "standard",
                    spawnedFromSessionId: null,
                    spawnedAt: null,
                    createdAt: "2026-12-08T10:00:00Z",
                    updatedAt: "2026-12-08T10:00:00Z",
                },
                {
                    id: HIDDEN_ID,
                    title: "secret title",
                    readable: false,
                    archived: false,
                    role: "MEMBER",
                    kind: "spawn",
                    spawnedFromSessionId: null,
                    spawnedAt: null,
                    createdAt: "2026-12-08T09:00:00Z",
                    updatedAt: "2026-12-08T09:00:00Z",
                },
            ],
            truncated: false,
            limit: 500,
        },
        approvals: { all: 3, pending: 1, approved: 2, rejected: 0, expired: 0 },
        tasks: { all: 4, pending: 2, inProgress: 1, completed: 1 },
        decisions: { all: 5, allow: 3, deny: 1, defer: 1 },
        ...overrides,
    };
}

function mountSection(raw: Record<string, unknown>) {
    mockedRequest.mockResolvedValue(raw);
    return mount(OrgMemberActivitySection, {
        props: {
            member: {
                memberKind: "human",
                memberId: MEMBER_ID,
                orgUnitId: "unit-1",
                displayName: "Alice",
            },
            workspaces: [{ id: WORKSPACE_ID, name: "Workspace" }],
            preferredWorkspaceIds: [WORKSPACE_ID],
        },
        global: { plugins: [i18n] },
    });
}

beforeEach(() => {
    vi.clearAllMocks();
});

describe("OrgMemberActivitySection（task-1888）", () => {
    it("reads one workspace aggregate and never renders an unreadable title", async () => {
        const wrapper = mountSection(summary());
        await flushPromises();

        expect(mockedRequest).toHaveBeenCalledTimes(1);
        expect(mockedRequest).toHaveBeenCalledWith(
            `/members/${MEMBER_ID}/subject-summary?workspaceId=${WORKSPACE_ID}`,
        );
        expect(wrapper.get('[data-testid="org-member-activity-sessions-count"]').text()).toContain(
            "共 2 个参与的会话",
        );
        expect(wrapper.text()).toContain("readable subject session");
        expect(wrapper.text()).not.toContain("secret title");
        expect(
            wrapper.find(`[data-testid="org-member-activity-session-${HIDDEN_ID}"]`).text(),
        ).toContain("该会话对你不可见");
        expect(wrapper.get('[data-testid="org-member-activity-approvals-count"]').text()).toContain(
            "待处理 1",
        );
        expect(wrapper.get('[data-testid="org-member-activity-decisions-count"]').text()).toBe("5");
    });

    it("keeps a 403 as a permission conclusion instead of an empty list", async () => {
        mockedRequest.mockRejectedValue(
            new ApiError({
                status: 403,
                code: "WORKSPACE_FORBIDDEN",
                detail: "forbidden",
                requestId: "test-request",
            }),
        );
        const wrapper = mount(OrgMemberActivitySection, {
            props: {
                member: {
                    memberKind: "human",
                    memberId: MEMBER_ID,
                    orgUnitId: "unit-1",
                    displayName: "Alice",
                },
                workspaces: [{ id: WORKSPACE_ID, name: "Workspace" }],
            },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        expect(wrapper.find('[data-testid="org-member-activity-forbidden"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="org-member-activity-empty"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="org-member-activity-error"]').exists()).toBe(false);
    });
});
