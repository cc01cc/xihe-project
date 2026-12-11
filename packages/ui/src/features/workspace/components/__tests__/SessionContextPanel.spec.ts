import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";
import { defineComponent, h } from "vue";
import SessionContextPanel from "../SessionContextPanel.vue";
import { setSelectValue } from "../../../../test-utils/select";
import { useSessionStore } from "@/stores/session";
import { messages as realMessages } from "@/i18n";
import { shortId } from "../../../../lib/shortId";
import type * as apiModule from "../../../../composables/api";
import type * as chatModule from "../../chat/stores/chat";
import type { SessionParticipantListResponse } from "../../../../types/participant";

// Ids live in the hoisted block: the module factory below runs during the import phase,
// i.e. before the module body's `const` declarations are initialised.
const {
    selectBranch,
    getSessionParticipants,
    getWorkspaceEnvironment,
    getSession,
    listSessionRuns,
    getChatRunStatus,
    requestMock,
    SESSION_ID,
    ROOT_BRANCH_ID,
    CHILD_BRANCH_ID,
    ORPHAN_BRANCH_ID,
    branchState,
} = vi.hoisted(() => {
    const SESSION = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
        ROOT = "44444444-4444-4444-8444-444444444444",
        CHILD = "55555555-5555-4555-8555-555555555555",
        ORPHAN = "66666666-6666-4666-8666-666666666666",
        branch = (branchId: string, parentBranchId: string | null) => ({
            branchId,
            parentBranchId,
            forkPointMessageId: null,
            forkPointRunId: null,
            createdAt: "2026-11-22T00:00:00Z",
        });
    return {
        selectBranch: vi.fn<(sessionId: string, id: string) => boolean>(),
        getWorkspaceEnvironment: vi.fn<(id: string) => Promise<{ executionMode: string }>>(),
        requestMock: vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
        getSessionParticipants:
            vi.fn<(sessionId: string) => Promise<SessionParticipantListResponse>>(),
        getSession: vi.fn<(sessionId: string) => Promise<unknown>>(),
        listSessionRuns: vi.fn<(sessionId: string, options?: unknown) => Promise<unknown>>(),
        getChatRunStatus: vi.fn<(runId: string) => Promise<unknown>>(),
        SESSION_ID: SESSION,
        ROOT_BRANCH_ID: ROOT,
        CHILD_BRANCH_ID: CHILD,
        ORPHAN_BRANCH_ID: ORPHAN,
        // task-786：可变夹具 —— 三种 label 输入（根 / 正常子 / 父分支不在列表里的孤儿）
        // 必须由真实 `useSessionBranches` 计算，而不是让 store 直接喂 label。
        branchState: {
            branches: [branch(ROOT, null), branch(CHILD, ROOT)] as Array<{
                branchId: string;
                parentBranchId: string | null;
                forkPointMessageId: null;
                forkPointRunId: null;
                createdAt: string;
            }>,
            selectedId: ROOT as string,
        },
    };
});

vi.mock("../../chat/stores/chat", async (importOriginal) => {
    const actual = await importOriginal<typeof chatModule>();
    return {
        ...actual,
        useChatStore: () => ({
            getSessionBranches: () => branchState.branches,
            getSelectedBranchId: () => branchState.selectedId,
            isStreaming: () => false,
            selectBranch,
        }),
    };
});

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getSessionParticipants,
            getWorkspaceEnvironment,
            getSession,
            listSessionRuns,
            getChatRunStatus,
        },
        request: requestMock,
    };
});

const i18n = createI18n({
    legacy: false,
    locale: "en",
    fallbackLocale: "en",
    messages: { en: realMessages.en },
});

const TemplateStub = defineComponent({
    props: { sessionId: { type: String, default: "" } },
    setup: (props) => () =>
        h("div", { "data-testid": "stub-context-template", "data-session": props.sessionId }),
});
const ContextSourcesStub = defineComponent({
    props: { sessionId: { type: String, default: "" } },
    setup: (props) => () =>
        h("div", { "data-testid": "stub-context-sources", "data-session": props.sessionId }),
});
const McpBudgetSectionStub = defineComponent({
    props: {
        sessionId: { type: String, default: "" },
        workspaceId: { type: String, default: "" },
    },
    setup: (props) => () =>
        h("div", {
            "data-testid": "stub-session-mcp-budget",
            "data-session": props.sessionId,
            "data-workspace": props.workspaceId,
        }),
});
const AgentGrantStub = defineComponent({
    props: {
        sessionId: { type: String, default: "" },
        workspaceId: { type: String, default: "" },
    },
    setup: (props) => () =>
        h("div", {
            "data-testid": "stub-session-agent-grant",
            "data-session": props.sessionId,
            "data-workspace": props.workspaceId,
        }),
});

function mountPanel(sessionId: string | null = SESSION_ID) {
    return mount(SessionContextPanel, {
        props: { sessionId },
        global: {
            plugins: [i18n],
            stubs: {
                SessionMemberDetailDrawer: true,
                SessionContextTemplate: TemplateStub,
                ContextSourcesU1: ContextSourcesStub,
                SessionMcpBudgetSection: McpBudgetSectionStub,
                SessionAgentGrantPanel: AgentGrantStub,
            },
        },
    });
}

beforeEach(() => {
    setActivePinia(createPinia());
    useSessionStore().sessions = [
        {
            id: SESSION_ID,
            workspaceId: "22222222-2222-4222-8222-222222222222",
        } as never,
    ];
    branchState.branches = [
        {
            branchId: ROOT_BRANCH_ID,
            parentBranchId: null,
            forkPointMessageId: null,
            forkPointRunId: null,
            createdAt: "2026-11-22T00:00:00Z",
        },
        {
            branchId: CHILD_BRANCH_ID,
            parentBranchId: ROOT_BRANCH_ID,
            forkPointMessageId: null,
            forkPointRunId: null,
            createdAt: "2026-11-22T00:00:01Z",
        },
    ];
    branchState.selectedId = ROOT_BRANCH_ID;
    selectBranch.mockReset();
    selectBranch.mockReturnValue(true);
    getSessionParticipants.mockReset();
    getSessionParticipants.mockResolvedValue({
        participants: [],
        capabilities: { view: true, manage: true, mention: true, speakAs: true },
    });
    getWorkspaceEnvironment.mockReset();
    getWorkspaceEnvironment.mockResolvedValue({ executionMode: "windows-host" });
    getSession.mockReset();
    getSession.mockResolvedValue({
        id: SESSION_ID,
        title: "Session",
        workingRootId: null,
        effectiveWorkingRootId: null,
        workingRootSource: null,
    });
    listSessionRuns.mockReset();
    listSessionRuns.mockResolvedValue({
        sessionId: SESSION_ID,
        page: 0,
        size: 1,
        runs: [],
    });
    getChatRunStatus.mockReset();
    requestMock.mockReset();
    requestMock.mockImplementation((path: string, options?: RequestInit) => {
        if (path.endsWith("/isolation")) {
            if (options?.method === "PATCH") {
                const body = JSON.parse(String(options.body ?? "{}"));
                return Promise.resolve({ isolation: body.isolation ?? "workspace" });
            }
            return Promise.resolve({ isolation: "workspace" });
        }
        if (path.endsWith("/config")) {
            return Promise.resolve({ values: {} });
        }
        return Promise.resolve({});
    });
});

describe("SessionContextPanel (PLAN-0626 M2)", () => {
    it("renders the four settings partitions with the pre-existing testids", async () => {
        // testid 稳定的意义：5 个 e2e spec 只需加"打开面板"一步，无需换选择器。
        const wrapper = mountPanel();
        await flushPromises();

        // task-90: exactly one node carries `session-settings-expanded`, and its DOM id is
        // unique (it used to collide with the mobile sheet wrapper's id).
        expect(wrapper.findAll('[data-testid="session-settings-expanded"]')).toHaveLength(1);
        expect(wrapper.get('[data-testid="session-settings-expanded"]').attributes("id")).toBe(
            `session-settings-body-${SESSION_ID}`,
        );
        for (const section of ["member-permission", "template", "context", "branch"]) {
            expect(
                wrapper.find(`[data-testid="session-settings-section-${section}"]`).exists(),
            ).toBe(true);
        }
        expect(
            wrapper.find('[data-testid="session-settings-section-tool-parameters"]').exists(),
        ).toBe(false);
        const budget = wrapper.get('[data-testid="stub-session-mcp-budget"]');
        expect(wrapper.find('[data-testid="session-settings-section-mcp-budget"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="session-settings-section-agent-grant"]').exists()).toBe(
            true,
        );
        const grant = wrapper.get('[data-testid="stub-session-agent-grant"]');
        expect(grant.attributes("data-session")).toBe(SESSION_ID);
        expect(grant.attributes("data-workspace")).toBe("22222222-2222-4222-8222-222222222222");
        expect(budget.attributes("data-session")).toBe(SESSION_ID);
        expect(budget.attributes("data-workspace")).toBe("22222222-2222-4222-8222-222222222222");
        expect(wrapper.get('[data-testid="session-branch-select"]').element).toBeTruthy();
        // Every child control receives the panel's session, not a stale one.
        for (const stub of ["context-template", "context-sources"]) {
            expect(wrapper.get(`[data-testid="stub-${stub}"]`).attributes("data-session")).toBe(
                SESSION_ID,
            );
        }
    });

    it("puts the final config snapshot first and uses the shared nested section shell", async () => {
        const wrapper = mountPanel();
        await flushPromises();

        const ids = wrapper
            .findAll('[data-testid^="session-settings-section-"]')
            .map((section) => section.attributes("data-testid"));
        expect(ids.indexOf("session-settings-section-config-snapshot")).toBeGreaterThanOrEqual(0);
        expect(ids.indexOf("session-settings-section-config-snapshot")).toBeLessThan(
            ids.indexOf("session-settings-section-member-permission"),
        );
        expect(
            wrapper.get('[data-testid="session-settings-section-config-snapshot"]').classes(),
        ).toContain("rounded-md");
    });

    it("shows the empty state (and no controls) without a session", async () => {
        const wrapper = mountPanel(null);
        await flushPromises();

        expect(wrapper.get('[data-testid="session-context-panel-empty"]').text()).toContain(
            "No active session",
        );
        expect(wrapper.find('[data-testid="session-settings-expanded"]').exists()).toBe(false);
        // The branch select must not be rendered with an empty session id.
        expect(wrapper.find('[data-testid="session-branch-select"]').exists()).toBe(false);
    });

    it("selects a branch through the shared store instead of owning branch state", async () => {
        const wrapper = mountPanel();
        await flushPromises();

        await setSelectValue(wrapper, '[data-testid="session-branch-select"]', CHILD_BRANCH_ID);

        expect(selectBranch).toHaveBeenCalledWith(SESSION_ID, CHILD_BRANCH_ID);
    });

    it("rebinds the controls when the session changes", async () => {
        const wrapper = mountPanel();
        await flushPromises();

        await wrapper.setProps({ sessionId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb" });

        expect(wrapper.get('[data-testid="session-branch-select"]').attributes("id")).toBe(
            "session-branch-bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        );
        expect(getSessionParticipants).toHaveBeenLastCalledWith(
            "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
        );
    });

    /**
     * task-786：`- 分支 617c28e1` 的两种可能输入必须被单测钉住 ——
     * ① 正常子分支（父分支在返回列表里）⇒ 深度前缀 `- ` + 「分支 <id8>」；
     * ② 父分支不在列表里（孤儿）⇒ 不回退成子项缩进，只给「分支 <id8>」。
     * 根分支永远显示「主路径」。标签由 `useSessionBranches` 计算，store 只供 wire 数据。
     */
    describe("branch option labels", () => {
        async function labelOf(branchId: string): Promise<string> {
            branchState.selectedId = branchId;
            const wrapper = mountPanel();
            await flushPromises();
            return wrapper.get('[data-testid="session-branch-select"]').attributes("title") ?? "";
        }

        it("labels the root branch (parentBranchId === null) as the main path", async () => {
            expect(await labelOf(ROOT_BRANCH_ID)).toBe("Main path");
        });

        // task-1533：短标识口径收进 `shortId()`，断言引用口径本身而非写死前 8 位。
        it("labels a normal child branch with a single depth prefix", async () => {
            expect(await labelOf(CHILD_BRANCH_ID)).toBe(`- Branch ${shortId(CHILD_BRANCH_ID)}`);
        });

        it("labels an orphan branch (parent not in the list) without an indentation prefix", async () => {
            branchState.branches = [
                {
                    branchId: ORPHAN_BRANCH_ID,
                    parentBranchId: ROOT_BRANCH_ID,
                    forkPointMessageId: null,
                    forkPointRunId: null,
                    createdAt: "2026-11-22T00:00:02Z",
                },
            ];
            expect(await labelOf(ORPHAN_BRANCH_ID)).toBe(`Branch ${shortId(ORPHAN_BRANCH_ID)}`);
        });
    });

    describe("task-1724 isolation mode", () => {
        it("defaults to workspace and lists host-mode invalid and still-effective controls", async () => {
            const wrapper = mountPanel();
            await flushPromises();
            const section = wrapper.get('[data-testid="session-isolation-section"]');
            expect(section.attributes("data-isolation")).toBe("workspace");
            const advisory = wrapper.get('[data-testid="session-isolation-host-advisory"]');
            expect(advisory.text()).toContain("host = unrestricted");
            expect(
                advisory.findAll('[data-testid^="session-isolation-host-invalid-"]'),
            ).toHaveLength(4);
            expect(advisory.findAll('[data-testid^="session-isolation-host-valid-"]')).toHaveLength(
                4,
            );
            const text = advisory.text();
            expect(text).toContain("File path scope");
            expect(text).toContain("Command path scope");
            expect(text).toContain("Write protection outside the workspace");
            expect(text).toContain("Network scope");
            expect(text).toContain(
                "Server-side permission atoms, authorization, and workspace capability checks",
            );
            expect(text).toContain("Credential leases");
            expect(text).toContain("Audit, approval, timeout, and cancellation");
            expect(text).toContain("Tool entry rejection");
        });

        it("disables scoped when the workspace is not MXC", async () => {
            const wrapper = mountPanel();
            await flushPromises();
            expect(wrapper.find('[data-testid="session-isolation-scoped-disabled"]').exists()).toBe(
                true,
            );
        });

        it("switches to scoped through PATCH and keeps the value on success", async () => {
            getWorkspaceEnvironment.mockResolvedValue({ executionMode: "windows-mxc" });
            const wrapper = mountPanel();
            await flushPromises();
            const section = wrapper.get('[data-testid="session-isolation-section"]');
            expect(section.attributes("data-execution-mode")).toBe("windows-mxc");
            await setSelectValue(
                wrapper,
                '[data-testid="session-isolation-select-trigger"]',
                "scoped",
            );
            await flushPromises();
            expect(section.attributes("data-isolation")).toBe("scoped");
        });
    });

    describe("task-1739 config summary IA", () => {
        type SnapshotValues = Record<
            string,
            { v: string; src: string; clamped: boolean; clampedFrom?: string | null }
        >;

        function mockSnapshot(values: SnapshotValues): void {
            requestMock.mockImplementation((path: string, options?: RequestInit) => {
                if (path.endsWith("/isolation")) {
                    if (options?.method === "PATCH") {
                        const body = JSON.parse(String(options.body ?? "{}"));
                        return Promise.resolve({ isolation: body.isolation ?? "workspace" });
                    }
                    return Promise.resolve({ isolation: "workspace" });
                }
                if (path.endsWith("/config")) {
                    return Promise.resolve({
                        digest: "sha256:fixture",
                        capturedAt: "2026-12-02T00:00:00Z",
                        values,
                    });
                }
                return Promise.resolve({});
            });
        }

        it("keeps the empty state when the session has no configured values", async () => {
            const wrapper = mountPanel();
            await flushPromises();

            expect(wrapper.find('[data-testid="session-config-snapshot-empty"]').exists()).toBe(
                true,
            );
            expect(
                wrapper.find('[data-testid="session-config-summary-group-model"]').exists(),
            ).toBe(false);
            expect(
                wrapper.find('[data-testid="session-settings-section-config-advanced"]').exists(),
            ).toBe(false);
        });

        it("does not surface approval, creation defaults or tool parameters", async () => {
            mockSnapshot({
                "approval-policy.mode": { v: "auto", src: "session", clamped: false },
                "agent-config.defaultParticipants": {
                    v: "[]",
                    src: "session",
                    clamped: false,
                },
                "context-templates.defaultTemplate": {
                    v: "{}",
                    src: "session",
                    clamped: false,
                },
                "model-config.templates": {
                    v: "[]",
                    src: "session",
                    clamped: false,
                },
                "mcp.toolAllowlist": { v: "read_file", src: "session", clamped: false },
            });
            const wrapper = mountPanel();
            await flushPromises();

            expect(wrapper.find('[data-testid="session-config-snapshot-empty"]').exists()).toBe(
                true,
            );
            expect(
                wrapper.find('[data-testid="session-settings-section-config-editor"]').exists(),
            ).toBe(false);
            expect(
                wrapper.find('[data-testid="session-settings-section-tool-parameters"]').exists(),
            ).toBe(false);
        });

        it("mounts the task-1861 editor after the read-only summary and before members", async () => {
            mockSnapshot({
                "agent-config.runMaxTurns": {
                    v: "12",
                    src: "session",
                    clamped: false,
                },
            });
            const wrapper = mountPanel();
            await flushPromises();

            const ids = wrapper
                .findAll('[data-testid^="session-settings-section-"]')
                .map((section) => section.attributes("data-testid"));
            expect(ids.indexOf("session-settings-section-config-editor")).toBeGreaterThanOrEqual(0);
            expect(ids.indexOf("session-settings-section-config-editor")).toBeGreaterThan(
                ids.indexOf("session-settings-section-config-snapshot"),
            );
            expect(ids.indexOf("session-settings-section-config-editor")).toBeLessThan(
                ids.indexOf("session-settings-section-member-permission"),
            );
        });

        it("folds non-session values by domain and keeps their source layer visible", async () => {
            mockSnapshot({
                "model-config.modelParams": {
                    v: JSON.stringify({
                        providerId: "openai",
                        model: "gpt-4o",
                    }),
                    src: "workspace",
                    clamped: false,
                },
                "approval-policy.mode": {
                    v: "manual",
                    src: "workspace-default",
                    clamped: true,
                    clampedFrom: "auto",
                },
            });
            const wrapper = mountPanel();
            await flushPromises();

            const model = wrapper.get('[data-testid="session-config-summary-group-model"]');
            expect(model.attributes("data-overrides")).toBe("0");
            expect(model.attributes("data-inherited")).toBe("1");
            expect(model.text()).toContain("openai / gpt-4o");
            expect(model.text()).not.toContain("model-config.modelParams");
            expect(
                wrapper.get('[data-testid="session-config-summary-inherited-toggle-model"]').text(),
            ).toContain("1");
            expect(
                wrapper
                    .get(
                        '[data-testid="session-config-summary-inherited-src-model-config.modelParams"]',
                    )
                    .text(),
            ).toBe("Workspace");
            expect(
                wrapper.find('[data-testid="session-config-summary-group-approval"]').exists(),
            ).toBe(false);
        });

        it("puts session overrides before inherited values inside each domain", async () => {
            mockSnapshot({
                "model-config.modelParams": {
                    v: JSON.stringify({
                        providerId: "anthropic",
                        model: "claude",
                    }),
                    src: "session",
                    clamped: false,
                },
                "model-config.defaults.keepRecentMessages": {
                    v: "12",
                    src: "user",
                    clamped: false,
                },
            });
            const wrapper = mountPanel();
            await flushPromises();

            const model = wrapper.get('[data-testid="session-config-summary-group-model"]');
            expect(model.attributes("data-overrides")).toBe("1");
            expect(
                model.find('[data-testid="session-config-summary-overrides-model"]').exists(),
            ).toBe(true);
            expect(
                model
                    .find(
                        '[data-testid="session-config-summary-override-model-config.modelParams"]',
                    )
                    .exists(),
            ).toBe(true);
            expect(
                model
                    .get('[data-testid="session-config-summary-src-model-config.modelParams"]')
                    .text(),
            ).toBe("Session");
            const context = wrapper.get('[data-testid="session-config-summary-group-context"]');
            expect(context.attributes("data-inherited")).toBe("1");
        });

        it("keeps raw keys and values behind a closed advanced disclosure", async () => {
            const raw = JSON.stringify({ providerId: "openai", model: "x" });
            mockSnapshot({
                "model-config.modelParams": {
                    v: raw,
                    src: "instance",
                    clamped: false,
                },
            });
            const wrapper = mountPanel();
            await flushPromises();

            expect(
                wrapper
                    .find('[data-testid="session-config-snapshot-model-config.modelParams"]')
                    .exists(),
            ).toBe(false);
            await wrapper.get('[data-testid="session-config-advanced-toggle"]').trigger("click");
            await flushPromises();

            const advanced = wrapper.get(
                '[data-testid="session-config-snapshot-model-config.modelParams"]',
            );
            expect(advanced.text()).toContain("model-config.modelParams");
            expect(advanced.text()).toContain("openai");
            expect(advanced.attributes("data-source")).toBe("instance");
        });

        it("disables the isolation selector while saving and rolls back a failed save", async () => {
            getWorkspaceEnvironment.mockResolvedValue({ executionMode: "windows-mxc" });
            const patchGate: { resolve?: (value: unknown) => void } = {};
            requestMock.mockImplementation((path: string, options?: RequestInit) => {
                if (path.endsWith("/isolation")) {
                    if (options?.method === "PATCH") {
                        return new Promise((resolve) => {
                            patchGate.resolve = resolve;
                        });
                    }
                    return Promise.resolve({ isolation: "workspace" });
                }
                if (path.endsWith("/config")) {
                    return Promise.resolve({
                        digest: "sha256:fixture",
                        capturedAt: "2026-12-02T00:00:00Z",
                        values: {},
                    });
                }
                return Promise.resolve({});
            });
            const wrapper = mountPanel();
            await flushPromises();

            await setSelectValue(
                wrapper,
                '[data-testid="session-isolation-select-trigger"]',
                "scoped",
            );
            expect(
                wrapper
                    .get('[data-testid="session-isolation-select-trigger"]')
                    .attributes("disabled"),
            ).toBeDefined();
            expect(
                wrapper.get('[data-testid="session-isolation-section"]').attributes("data-saving"),
            ).toBe("true");

            patchGate.resolve?.({ isolation: "scoped" });
            await flushPromises();
            expect(
                wrapper
                    .get('[data-testid="session-isolation-section"]')
                    .attributes("data-isolation"),
            ).toBe("scoped");
            expect(
                wrapper
                    .get('[data-testid="session-isolation-select-trigger"]')
                    .attributes("disabled"),
            ).toBeUndefined();

            requestMock.mockImplementation((path: string, options?: RequestInit) => {
                if (path.endsWith("/isolation")) {
                    if (options?.method === "PATCH") return Promise.reject(new Error("boom"));
                    return Promise.resolve({ isolation: "workspace" });
                }
                if (path.endsWith("/config")) {
                    return Promise.resolve({
                        digest: "sha256:fixture",
                        capturedAt: "2026-12-02T00:00:00Z",
                        values: {},
                    });
                }
                return Promise.resolve({});
            });
            const failing = mountPanel();
            await flushPromises();
            await setSelectValue(
                failing,
                '[data-testid="session-isolation-select-trigger"]',
                "scoped",
            );
            await flushPromises();

            expect(failing.find('[data-testid="session-isolation-error"]').exists()).toBe(true);
            expect(
                failing
                    .get('[data-testid="session-isolation-section"]')
                    .attributes("data-isolation"),
            ).toBe("workspace");
        });
    });
});
