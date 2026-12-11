import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { createI18n } from "vue-i18n";

import SessionAgentGrantPanel from "../SessionAgentGrantPanel.vue";
import { messages as realMessages } from "@/i18n";
import { useAuthStore } from "@/stores/auth";
import type { components } from "@/types/generated/openapi";
import type * as apiModule from "@/composables/api";

type SessionGrantView = components["schemas"]["SessionGrantView"];

const { requestMock, toastSuccess } = vi.hoisted(() => ({
    requestMock: vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
    toastSuccess: vi.fn<(message: string) => void>(),
}));

vi.mock("@/composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return { ...actual, request: requestMock };
});

vi.mock("vue-sonner", () => ({
    toast: {
        success: toastSuccess,
        error: vi.fn<(message?: unknown) => void>(),
    },
}));

const i18n = createI18n({
    legacy: false,
    locale: "en",
    fallbackLocale: "en",
    messages: { en: realMessages.en },
});

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const WORKSPACE_ID = "22222222-2222-4222-8222-222222222222";
const SKILL_A = "11111111-1111-4111-8111-111111111111";
const SKILL_B = "22222222-2222-4222-8222-222222222223";
const CREDENTIAL_A = "33333333-3333-4333-8333-333333333333";
const CREDENTIAL_B = "44444444-4444-4444-8444-444444444444";
const ROOT_A = "55555555-5555-4555-8555-555555555555";
let putFailure: unknown = null;

function grantView(overrides: Partial<SessionGrantView> = {}): SessionGrantView {
    return {
        sessionId: SESSION_ID,
        revision: 7,
        mcpServers: ["github"],
        toolNames: ["read_issue"],
        skillIds: [SKILL_A],
        credentialIds: [CREDENTIAL_A],
        sources: {
            mcpServers: "session",
            toolNames: "session",
            skillIds: "session",
            credentialIds: "session",
        },
        available: {
            mcpServers: ["github", "slack"],
            skillIds: [SKILL_A, SKILL_B],
            credentialIds: [CREDENTIAL_A, CREDENTIAL_B],
        },
        fileRoot: { rootId: ROOT_A, source: "session" },
        toolMode: "workspace",
        diagnostics: [],
        ...overrides,
    };
}

function installRequestMock(view: SessionGrantView = grantView()): void {
    requestMock.mockImplementation((path: string, options?: RequestInit) => {
        if (path === `/sessions/${SESSION_ID}/grant`) {
            if (options?.method === "PUT") {
                if (putFailure) return Promise.reject(putFailure);
                const body = JSON.parse(String(options.body ?? "{}")) as {
                    mcpServers: string[] | null;
                    toolNames: string[] | null;
                    skillIds: string[] | null;
                    credentialIds: string[] | null;
                };
                return Promise.resolve(
                    grantView({
                        revision: view.revision + 1,
                        mcpServers: body.mcpServers ?? [],
                        toolNames: body.toolNames,
                        skillIds: body.skillIds ?? [],
                        credentialIds: body.credentialIds,
                        sources: {
                            mcpServers: body.mcpServers === null ? "workspace" : "session",
                            toolNames: body.toolNames === null ? "workspace" : "session",
                            skillIds: body.skillIds === null ? "binding" : "session",
                            credentialIds: body.credentialIds === null ? "permission" : "session",
                        },
                    }),
                );
            }
            return Promise.resolve(view);
        }
        if (path === "/mcp") {
            return Promise.resolve({
                result: {
                    tools: [
                        { name: "read_issue", description: "Read an issue" },
                        { name: "create_issue", description: "Create an issue" },
                    ],
                },
            });
        }
        if (path.startsWith("/skills")) {
            return Promise.resolve({
                items: [
                    { skillId: SKILL_A, name: "review-pr" },
                    { skillId: SKILL_B, name: "write-tests" },
                ],
            });
        }
        if (path.startsWith("/credentials")) {
            return Promise.resolve({
                credentials: [
                    { id: CREDENTIAL_A, label: "GitHub token" },
                    { id: CREDENTIAL_B, label: "Release token" },
                ],
                count: 2,
            });
        }
        return Promise.resolve({});
    });
}

function mountPanel(workspaceId = WORKSPACE_ID) {
    const pinia = createPinia();
    setActivePinia(pinia);
    const auth = useAuthStore();
    auth.workspace = {
        id: WORKSPACE_ID,
        roots: [{ id: ROOT_A, alias: "primary", path: "H:/repo", access: "write", position: 0 }],
    } as never;
    return mount(SessionAgentGrantPanel, {
        props: { sessionId: SESSION_ID, workspaceId },
        global: { plugins: [i18n, pinia] },
    });
}

beforeEach(() => {
    requestMock.mockReset();
    toastSuccess.mockReset();
    putFailure = null;
    installRequestMock();
});

describe("task-2210 SessionAgentGrantPanel", () => {
    it("renders effective values, source layer, narrowing and the derived toolMode", async () => {
        const wrapper = mountPanel();
        await flushPromises();

        const summary = wrapper.get('[data-testid="session-agent-grant-summary"]');
        expect(summary.text()).toContain("github");
        expect(summary.text()).toContain("review-pr");
        expect(summary.text()).toContain("GitHub token");
        expect(summary.text()).toContain("This session");
        expect(summary.text()).toContain("2 available items to 1");
        const toolMode = wrapper.get('[data-testid="session-agent-grant-tool-mode"]');
        expect(toolMode.text()).toContain(
            "Tool face: workspace built-ins + allowed external tools",
        );
        expect(toolMode.text()).toContain(
            "Derived from the Session workspace; not directly configurable",
        );
        expect(toolMode.attributes("data-readonly")).toBe("true");
        expect(toolMode.element.querySelector("button, input, select, textarea")).toBeNull();
        expect(wrapper.get('[data-testid="session-agent-grant-file-root-note"]').text()).toContain(
            "Exactly one root",
        );
        expect(wrapper.get('[data-testid="session-agent-grant-layers"]').text()).toContain(
            "This session's final permission",
        );
        expect(summary.text()).toContain("2 MCP servers enabled by the workspace");
        expect(
            wrapper.find('[data-testid="session-agent-grant-mode-fileRoot-inherit"]').exists(),
        ).toBe(false);
    });

    it("offers only pool members and saves the explicit custom selection with If-Match", async () => {
        const wrapper = mountPanel();
        await flushPromises();

        expect(
            wrapper.find('[data-testid="session-agent-grant-select-mcpServers-retired"]').exists(),
        ).toBe(false);
        const slack = wrapper.get('[data-testid="session-agent-grant-select-mcpServers-slack"]');
        await slack.setValue(true);
        await wrapper.get('[data-testid="session-agent-grant-save"]').trigger("click");
        await flushPromises();

        const put = requestMock.mock.calls.find(
            ([path, options]) =>
                path === `/sessions/${SESSION_ID}/grant` && options?.method === "PUT",
        );
        expect(put).toBeTruthy();
        expect((put?.[1]?.headers as Record<string, string>)?.["If-Match"]).toBe("7");
        const body = JSON.parse(String(put?.[1]?.body)) as Record<string, unknown>;
        expect(body).toEqual({
            mcpServers: ["github", "slack"],
            toolNames: ["read_issue"],
            skillIds: [SKILL_A],
            credentialIds: [CREDENTIAL_A],
            revision: 7,
        });
        expect(body).not.toHaveProperty("toolMode");
        expect(toastSuccess).toHaveBeenCalledWith("Per-Agent permissions saved.");
    });

    it.each([1280, 1366])(
        "pins the overflow-safe summary layout contract at %ipx",
        async (width) => {
            const originalInnerWidth = window.innerWidth;
            Object.defineProperty(window, "innerWidth", {
                configurable: true,
                value: width,
            });
            try {
                const wrapper = mountPanel();
                await flushPromises();

                const table = wrapper.get('[data-testid="session-agent-grant-summary"]');
                expect(table.classes()).toContain("w-full");
                expect(table.classes()).toContain("table-fixed");
                expect(table.element.parentElement?.className).toContain("overflow-x-auto");

                const headers = table.findAll("thead th");
                expect(headers).toHaveLength(5);
                expect(headers.map((header) => header.attributes("style"))).toEqual([
                    "width: 16%;",
                    "width: 24%;",
                    "width: 16%;",
                    "width: 22%;",
                    "width: 22%;",
                ]);
                const headerText = headers.map((header) => header.text());
                expect(headerText).toEqual([
                    "Resource",
                    "Effective",
                    "Source layer",
                    "Upper boundary",
                    "Narrowed by",
                ]);
                wrapper.unmount();
            } finally {
                Object.defineProperty(window, "innerWidth", {
                    configurable: true,
                    value: originalInnerWidth,
                });
            }
        },
    );

    it("serializes inherit as null and none as an explicit empty list", async () => {
        const wrapper = mountPanel();
        await flushPromises();

        await wrapper
            .get('[data-testid="session-agent-grant-mode-mcpServers-inherit"]')
            .trigger("click");
        await wrapper
            .get('[data-testid="session-agent-grant-mode-skillIds-none"]')
            .trigger("click");
        await wrapper.get('[data-testid="session-agent-grant-save"]').trigger("click");
        await flushPromises();

        const put = requestMock.mock.calls.find(
            ([path, options]) =>
                path === `/sessions/${SESSION_ID}/grant` && options?.method === "PUT",
        );
        expect(JSON.parse(String(put?.[1]?.body))).toEqual({
            mcpServers: null,
            toolNames: ["read_issue"],
            skillIds: [],
            credentialIds: [CREDENTIAL_A],
            revision: 7,
        });
    });

    it("maps a 403 grant-bound rejection to readable copy and keeps the draft", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        putFailure = { problem: { status: 403, code: "TOOL_GRANT_OUT_OF_BOUNDS" } };

        await wrapper
            .get('[data-testid="session-agent-grant-mode-mcpServers-none"]')
            .trigger("click");
        await wrapper.get('[data-testid="session-agent-grant-save"]').trigger("click");
        await flushPromises();

        expect(wrapper.get('[data-testid="session-agent-grant-save-error"]').text()).toContain(
            "outside the workspace allowance",
        );
        expect(
            wrapper
                .get('[data-testid="session-agent-grant-mode-mcpServers-none"]')
                .attributes("aria-pressed"),
        ).toBe("true");
        expect(
            wrapper.find('[data-testid="session-agent-grant-select-mcpServers-slack"]').exists(),
        ).toBe(false);
    });

    it("keeps a stale draft and exposes a re-read action", async () => {
        const wrapper = mountPanel();
        await flushPromises();
        putFailure = { problem: { status: 409, code: "SESSION_GRANT_STALE" } };

        await wrapper
            .get('[data-testid="session-agent-grant-mode-mcpServers-none"]')
            .trigger("click");
        await wrapper.get('[data-testid="session-agent-grant-save"]').trigger("click");
        await flushPromises();

        expect(wrapper.get('[data-testid="session-agent-grant-save-error"]').text()).toContain(
            "changed in another request",
        );
        expect(wrapper.find('[data-testid="session-agent-grant-reload"]').exists()).toBe(true);
        expect(
            wrapper
                .get('[data-testid="session-agent-grant-mode-mcpServers-none"]')
                .attributes("aria-pressed"),
        ).toBe("true");
    });

    it("disables every non-inherit choice on a workspace-less session", async () => {
        const view = grantView({
            mcpServers: [],
            toolNames: null,
            skillIds: [],
            credentialIds: null,
            sources: {
                mcpServers: "workspace",
                toolNames: "workspace",
                skillIds: "binding",
                credentialIds: "permission",
            },
            available: { mcpServers: [], skillIds: [], credentialIds: [] },
            fileRoot: { rootId: "", source: "workspace_default" },
            toolMode: "none",
        });
        requestMock.mockReset();
        installRequestMock(view);
        const wrapper = mountPanel("");
        await flushPromises();

        expect(wrapper.find('[data-testid="session-agent-grant-workspaceless"]').exists()).toBe(
            true,
        );
        for (const field of ["mcpServers", "toolNames", "skillIds", "credentialIds"]) {
            expect(
                wrapper
                    .get(`[data-testid="session-agent-grant-mode-${field}-none"]`)
                    .attributes("disabled"),
            ).toBeDefined();
        }
        expect(
            wrapper
                .get('[data-testid="session-agent-grant-mode-mcpServers-inherit"]')
                .attributes("disabled"),
        ).toBeUndefined();
    });
});
