import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import WorkingRootSection from "../WorkingRootSection.vue";
import { messages as realMessages } from "@/i18n";
import type * as apiModule from "../../../../composables/api";

const {
    authState,
    sessionState,
    getSession,
    updateSession,
    updateWorkspace,
    listSessionRuns,
    getChatRunStatus,
    applySessionRecord,
} = vi.hoisted(() => ({
    authState: {
        workspace: null as null | {
            id: string;
            hostPath?: string | null;
            defaultWorkingRootId: string | null;
            workspaceRole?: "OWNER" | "EDITOR" | "VIEWER" | null;
            canWrite?: boolean;
            roots: Array<{
                id: string;
                alias: string | null;
                position: number;
                access: "read" | "write";
                default: boolean;
                path?: string | null;
            }>;
        },
        canWriteWorkspace: true,
        refreshWorkspace: vi.fn<() => Promise<void>>(),
    },
    sessionState: {
        currentSession: null as null | { workingRootId?: string | null },
    },
    getSession: vi.fn<(sessionId: string) => Promise<unknown>>(),
    updateSession: vi.fn<(sessionId: string, patch: unknown) => Promise<unknown>>(),
    updateWorkspace: vi.fn<(workspaceId: string, patch: unknown) => Promise<unknown>>(),
    listSessionRuns: vi.fn<(sessionId: string, options?: unknown) => Promise<unknown>>(),
    getChatRunStatus: vi.fn<(runId: string) => Promise<unknown>>(),
    applySessionRecord: vi.fn<(record: unknown) => unknown>(),
}));

vi.mock("@/stores/auth", () => ({
    useAuthStore: () => authState,
}));

vi.mock("@/stores/session", () => ({
    useSessionStore: () => ({
        get currentSession() {
            return sessionState.currentSession;
        },
        applySessionRecord,
    }),
}));

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getSession,
            updateSession,
            updateWorkspace,
            listSessionRuns,
            getChatRunStatus,
        },
    };
});

vi.mock("vue-sonner", () => ({
    toast: {
        success: vi.fn<(...args: unknown[]) => void>(),
        error: vi.fn<(...args: unknown[]) => void>(),
    },
}));

const i18n = createI18n({
    legacy: false,
    locale: "en",
    fallbackLocale: "en",
    messages: { en: realMessages.en },
});

const SESSION_ID = "11111111-1111-4111-8111-111111111111";
const ROOT_A = {
    id: "root-a",
    alias: "alpha",
    position: 0,
    access: "write" as const,
    default: true,
    path: null,
};
const ROOT_B = {
    id: "root-b",
    alias: "beta",
    position: 1,
    access: "read" as const,
    default: false,
    path: "nested/beta",
};

function workspace(overrides: Partial<NonNullable<typeof authState.workspace>> = {}) {
    return {
        id: "ws-1",
        workspaceRole: "OWNER" as const,
        canWrite: true,
        defaultWorkingRootId: ROOT_A.id,
        roots: [ROOT_A, ROOT_B],
        ...overrides,
    };
}

function session(overrides: Record<string, unknown> = {}) {
    return {
        id: SESSION_ID,
        title: "Session",
        workingRootId: null,
        effectiveWorkingRootId: ROOT_A.id,
        workingRootSource: "workspace_default",
        ...overrides,
    };
}

function runStatus(workingRoot: unknown) {
    return {
        runId: "run-1",
        sessionId: SESSION_ID,
        origin: "user_submission",
        status: "succeeded",
        leaseExpired: false,
        pendingApprovals: [],
        tokenCount: 0,
        budgetConsumed: 0,
        runMaxTokens: 0,
        runMaxTokensCeiling: 0,
        budgetAccounting: "growth",
        workingRoot,
    };
}

function mountSection() {
    return mount(WorkingRootSection, {
        props: { sessionId: SESSION_ID },
        global: { plugins: [i18n] },
    });
}

beforeEach(() => {
    vi.clearAllMocks();
    authState.workspace = workspace();
    authState.canWriteWorkspace = true;
    authState.refreshWorkspace.mockResolvedValue(undefined);
    sessionState.currentSession = null;
    getSession.mockResolvedValue(session());
    updateSession.mockImplementation(async (_sessionId, patch) => {
        if ((patch as { clearWorkingRoot?: boolean }).clearWorkingRoot) {
            return session();
        }
        return session({
            workingRootId: (patch as { workingRootId?: string }).workingRootId,
            effectiveWorkingRootId: (patch as { workingRootId?: string }).workingRootId,
            workingRootSource: "session_override",
        });
    });
    updateWorkspace.mockResolvedValue({});
    listSessionRuns.mockResolvedValue({ sessionId: SESSION_ID, page: 0, size: 1, runs: [] });
    getChatRunStatus.mockResolvedValue(runStatus(null));
});

describe("WorkingRootSection (task-2091)", () => {
    it("shows the Workspace default and the inherited Session state", async () => {
        const wrapper = mountSection();
        await flushPromises();

        expect(wrapper.get('[data-testid="working-root-default"]').text()).toBe("alpha");
        expect(wrapper.get('[data-testid="working-root-session"]').text()).toBe(
            "Inherit the Workspace default",
        );
        expect(wrapper.get('[data-testid="working-root-session"]').attributes("data-source")).toBe(
            "workspace_default",
        );
        expect(
            wrapper.get('[data-testid="working-root-effective"]').attributes("data-root-id"),
        ).toBe(ROOT_A.id);
    });

    it("shows an explicit Session override and clears it back to inheritance", async () => {
        getSession.mockResolvedValue(
            session({
                workingRootId: ROOT_B.id,
                effectiveWorkingRootId: ROOT_B.id,
                workingRootSource: "session_override",
            }),
        );
        const wrapper = mountSection();
        await flushPromises();

        expect(wrapper.get('[data-testid="working-root-session"]').text()).toBe("beta");
        expect(
            wrapper
                .get(`[data-testid="working-root-option-${ROOT_B.id}"]`)
                .attributes("data-session-override"),
        ).toBe("true");

        await wrapper.get('[data-testid="working-root-inherit"]').trigger("click");
        await flushPromises();

        expect(updateSession).toHaveBeenCalledWith(SESSION_ID, { clearWorkingRoot: true });
        expect(wrapper.get('[data-testid="working-root-session"]').text()).toBe(
            "Inherit the Workspace default",
        );
        expect(applySessionRecord).toHaveBeenCalled();
    });

    it("orders roots by position but routes selection by rootId", async () => {
        authState.workspace = workspace({
            defaultWorkingRootId: ROOT_A.id,
            roots: [
                { ...ROOT_B, position: 0 },
                { ...ROOT_A, position: 2 },
            ],
        });
        const wrapper = mountSection();
        await flushPromises();

        const options = wrapper.findAll('li[data-testid^="working-root-option-"]');
        expect(options.map((option) => option.attributes("data-testid"))).toEqual([
            `working-root-option-${ROOT_B.id}`,
            `working-root-option-${ROOT_A.id}`,
        ]);
        expect(
            wrapper
                .get(`[data-testid="working-root-option-${ROOT_A.id}"]`)
                .attributes("data-default"),
        ).toBe("true");

        await wrapper.get(`[data-testid="working-root-use-${ROOT_A.id}"]`).trigger("click");
        await flushPromises();
        expect(updateSession).toHaveBeenCalledWith(SESSION_ID, { workingRootId: ROOT_A.id });
    });

    it("blocks selection and explains when the default root was deleted", async () => {
        authState.workspace = workspace({ defaultWorkingRootId: "deleted-root" });
        getSession.mockResolvedValue(
            session({
                effectiveWorkingRootId: "deleted-root",
                workingRootSource: "workspace_default",
            }),
        );
        const wrapper = mountSection();
        await flushPromises();

        expect(wrapper.get('[data-testid="working-root-blocked"]').text()).toContain(
            "default working directory was deleted or is unavailable",
        );
        expect(
            wrapper.get(`[data-testid="working-root-use-${ROOT_A.id}"]`).attributes("disabled"),
        ).toBeDefined();
        expect(
            wrapper.get(`[data-testid="working-root-use-${ROOT_B.id}"]`).attributes("disabled"),
        ).toBeDefined();
        expect(updateSession).not.toHaveBeenCalled();
    });

    it("shows the latest Run snapshot as read-only and never recomputes it from the default", async () => {
        listSessionRuns.mockResolvedValue({
            sessionId: SESSION_ID,
            page: 0,
            size: 1,
            runs: [{ runId: "run-1" }],
        });
        getChatRunStatus.mockResolvedValue(
            runStatus({
                rootId: ROOT_B.id,
                alias: "beta",
                source: "continuation",
                resolvedAt: "2026-12-08T00:00:00Z",
            }),
        );
        const wrapper = mountSection();
        await flushPromises();

        const snapshot = wrapper.get('[data-testid="working-root-run-snapshot"]');
        expect(snapshot.attributes("data-root-id")).toBe(ROOT_B.id);
        expect(snapshot.attributes("data-source")).toBe("continuation");
        expect(snapshot.attributes("data-readonly")).toBe("true");
        expect(wrapper.get('[data-testid="working-root-run-snapshot-root"]').text()).toBe("beta");
        expect(snapshot.findAll("button, input, select, textarea")).toHaveLength(0);
        expect(
            wrapper.get('[data-testid="working-root-effective"]').attributes("data-root-id"),
        ).toBe(ROOT_A.id);
    });
});
