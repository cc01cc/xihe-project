import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type * as apiModule from "../../../composables/api";
import { api, ApiError } from "../../../composables/api";
import { i18n } from "../../../i18n";
import AgentTemplateDetailDrawer from "../AgentTemplateDetailDrawer.vue";

/**
 * task-2074: the template detail drawer consumes the three CP read faces directly.
 *
 * <p>The central negative assertion is the sync section: CP has no template-to-principal
 * apply route, so loading a target snapshot may render a diff but must never dispatch a write.
 * Empty, 403 and 404 are separate states; none may collapse into “no versions/references”.</p>
 */
vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getAgentTemplate: vi.fn<typeof apiModule.api.getAgentTemplate>(),
            getAgentTemplateVersions: vi.fn<typeof apiModule.api.getAgentTemplateVersions>(),
            getAgentTemplateReferences: vi.fn<typeof apiModule.api.getAgentTemplateReferences>(),
            createAgentPrincipal: vi.fn<typeof apiModule.api.createAgentPrincipal>(),
            getAgentPrincipal: vi.fn<typeof apiModule.api.getAgentPrincipal>(),
            updateAgentPrincipal: vi.fn<typeof apiModule.api.updateAgentPrincipal>(),
        },
    };
});

const mockedApi = vi.mocked(api, true);

const TEMPLATE_ID = "template-1";
const PRINCIPAL_ID = "principal-1";

function template(overrides: Record<string, unknown> = {}) {
    return {
        id: TEMPLATE_ID,
        name: "Workspace Reader",
        description: "Reads project sources",
        systemPrompt: "Answer from project files.",
        toolMode: "workspace",
        version: 2,
        status: "active",
        modelIntent: { provider: "openai", model: "gpt-example" },
        allowedTools: ["read_file"],
        allowedSkills: ["skill-a"],
        scope: "workspace",
        createdFrom: "save-as-template",
        sourcePrincipalId: PRINCIPAL_ID,
        presetId: "preset-1",
        category: "chat",
        templateKind: "persona",
        createdAt: "2026-12-01T00:00:00Z",
        updatedAt: "2026-12-02T00:00:00Z",
        ...overrides,
    } as unknown as apiModule.AgentTemplateSummary;
}

function version(id: string, number: number, status = "active") {
    return {
        id,
        name: "Workspace Reader",
        version: number,
        status,
        updatedAt: "2026-12-02T00:00:00Z",
    };
}

function mountDrawer(templateId: string | null = TEMPLATE_ID, readonly = false) {
    return mount(AgentTemplateDetailDrawer, {
        props: { open: true, templateId, readonly },
        global: { plugins: [i18n] },
        attachTo: document.body,
    });
}

function setApiSuccess() {
    mockedApi.getAgentTemplate.mockResolvedValue(template());
    mockedApi.getAgentTemplateVersions.mockResolvedValue([
        version("v2", 2, "active"),
        version("v1", 1, "archived"),
    ]);
    mockedApi.getAgentTemplateReferences.mockResolvedValue({
        templateId: TEMPLATE_ID,
        count: 2,
        principalIds: ["p-1", "p-2"],
    });
}

beforeEach(() => {
    vi.clearAllMocks();
    document.body.innerHTML = "";
    setApiSuccess();
});

describe("AgentTemplateDetailDrawer — read faces", () => {
    it("renders identity, versions and references from the real API helpers", async () => {
        const wrapper = mountDrawer();
        await flushPromises();

        expect(mockedApi.getAgentTemplate).toHaveBeenCalledWith(TEMPLATE_ID);
        expect(mockedApi.getAgentTemplateVersions).toHaveBeenCalledWith(TEMPLATE_ID);
        expect(mockedApi.getAgentTemplateReferences).toHaveBeenCalledWith(TEMPLATE_ID);

        expect(wrapper.get('[data-testid="agent-template-detail-identity"]').text()).toContain(
            "Workspace Reader",
        );
        expect(wrapper.get('[data-testid="agent-template-detail-system-prompt"]').text()).toContain(
            "Answer from project files.",
        );
        expect(wrapper.get('[data-testid="agent-template-detail-versions-list"]').text()).toContain(
            "第 2 版",
        );
        expect(wrapper.get('[data-testid="agent-template-detail-versions-list"]').text()).toContain(
            "第 1 版",
        );
        expect(wrapper.find('[data-testid="agent-template-detail-reference-p-1"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="agent-template-detail-reference-p-2"]').exists()).toBe(
            true,
        );
        expect(
            wrapper.get('[data-testid="agent-template-detail-references-count"]').text(),
        ).toContain("2");
        wrapper.unmount();
    });

    it("keeps empty versions and empty references as distinct readable states", async () => {
        mockedApi.getAgentTemplateVersions.mockResolvedValue([]);
        mockedApi.getAgentTemplateReferences.mockResolvedValue({
            templateId: TEMPLATE_ID,
            count: 0,
            principalIds: [],
        });

        const wrapper = mountDrawer();
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-template-detail-versions-empty"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="agent-template-detail-versions-list"]').exists()).toBe(
            false,
        );
        expect(
            wrapper.find('[data-testid="agent-template-detail-references-empty"]').exists(),
        ).toBe(true);
        expect(
            wrapper.find('[data-testid="agent-template-detail-references-error"]').exists(),
        ).toBe(false);
        wrapper.unmount();
    });

    it("shows the loading state before the detail read resolves", async () => {
        let resolveDetail!: (value: apiModule.AgentTemplateSummary) => void;
        mockedApi.getAgentTemplate.mockReturnValue(
            new Promise((resolve) => {
                resolveDetail = resolve;
            }),
        );
        const wrapper = mountDrawer();
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-template-detail-loading"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="agent-template-detail-identity"]').exists()).toBe(false);

        resolveDetail(template());
        await flushPromises();
        expect(wrapper.find('[data-testid="agent-template-detail-identity"]').exists()).toBe(true);
        wrapper.unmount();
    });
});

describe("AgentTemplateDetailDrawer — error states", () => {
    it("renders a 403 as a permission conclusion, not as empty history", async () => {
        mockedApi.getAgentTemplate.mockRejectedValue(
            new ApiError({
                status: 403,
                code: "FORBIDDEN",
                detail: "forbidden",
                requestId: "req-403",
            }),
        );

        const wrapper = mountDrawer();
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-template-detail-forbidden"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="agent-template-detail-versions-empty"]').exists()).toBe(
            false,
        );
        expect(
            wrapper.find('[data-testid="agent-template-detail-references-empty"]').exists(),
        ).toBe(false);
        wrapper.unmount();
    });

    it("renders a 404 as AGENT_TEMPLATE_NOT_FOUND, not as an empty template", async () => {
        mockedApi.getAgentTemplate.mockRejectedValue(
            new ApiError({
                status: 404,
                code: "AGENT_TEMPLATE_NOT_FOUND",
                detail: "not found",
                requestId: "req-404",
            }),
        );

        const wrapper = mountDrawer();
        await flushPromises();

        expect(wrapper.get('[data-testid="agent-template-detail-not-found"]').text()).toContain(
            "AGENT_TEMPLATE_NOT_FOUND",
        );
        expect(wrapper.find('[data-testid="agent-template-detail-empty"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("keeps a versions read failure separate from an empty version list", async () => {
        mockedApi.getAgentTemplateVersions.mockRejectedValue(
            new ApiError({
                status: 500,
                code: "API_ERROR",
                detail: "version read failed",
                requestId: "req-500",
            }),
        );

        const wrapper = mountDrawer();
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-template-detail-versions-error"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="agent-template-detail-versions-empty"]').exists()).toBe(
            false,
        );
        expect(wrapper.find('[data-testid="agent-template-detail-identity"]').exists()).toBe(true);
        wrapper.unmount();
    });
});

describe("AgentTemplateDetailDrawer — explicit actions", () => {
    it("keeps a read-only layer to read and diff without the create action", async () => {
        const wrapper = mountDrawer(TEMPLATE_ID, true);
        await flushPromises();

        expect(wrapper.find('[data-testid="agent-template-detail-create"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="agent-template-detail-sync"]').exists()).toBe(true);
        wrapper.unmount();
    });

    it("creates from the loaded template through createAgentPrincipal with templateId", async () => {
        mockedApi.createAgentPrincipal.mockResolvedValue({
            principalId: "created-1",
            templateId: TEMPLATE_ID,
            templateName: "Workspace Reader",
            createdAt: "2026-12-03T00:00:00Z",
            origin: "USER",
        });
        const wrapper = mountDrawer();
        await flushPromises();

        await wrapper.get('[data-testid="agent-template-detail-create"]').trigger("click");
        await wrapper.get('[data-testid="agent-template-create-name"]').setValue("Reader Agent");
        await wrapper.get('[data-testid="agent-template-create-confirm"]').trigger("click");
        await flushPromises();

        expect(mockedApi.createAgentPrincipal).toHaveBeenCalledTimes(1);
        expect(mockedApi.createAgentPrincipal).toHaveBeenCalledWith({
            name: "Reader Agent",
            templateId: TEMPLATE_ID,
        });
        expect(wrapper.emitted("created")?.[0]).toEqual(["created-1"]);
        wrapper.unmount();
    });

    it("loads a target snapshot for the sync diff but makes no write request", async () => {
        mockedApi.getAgentPrincipal.mockResolvedValue({
            principalId: PRINCIPAL_ID,
            name: "Reader Agent",
            templateId: TEMPLATE_ID,
            templateName: "Workspace Reader",
            createdAt: "2026-12-03T00:00:00Z",
            disabled: false,
            origin: "USER",
            defaultModelProvider: "openai",
            defaultModelName: "gpt-example",
            systemPrompt: "Old persona",
        });
        const wrapper = mountDrawer();
        await flushPromises();

        await wrapper.get('[data-testid="agent-template-detail-sync"]').trigger("click");
        await wrapper.get('[data-testid="agent-template-sync-target"]').setValue(PRINCIPAL_ID);
        await wrapper.get('[data-testid="agent-template-sync-target"]').trigger("change");
        await flushPromises();

        expect(mockedApi.getAgentPrincipal).toHaveBeenCalledWith(PRINCIPAL_ID);
        expect(wrapper.find('[data-testid="agent-template-sync-diff-body"]').exists()).toBe(true);
        expect(
            wrapper.get('[data-testid="agent-template-sync-row-systemPrompt"]').text(),
        ).toContain("Old persona");
        expect(
            wrapper.get('[data-testid="agent-template-sync-row-systemPrompt"]').text(),
        ).toContain("changed");
        expect(
            wrapper
                .get('[data-testid="agent-template-sync-gap"]')
                .findAll("p")
                .map((node) => node.text()),
        ).toContain("PATCH /agent-principals/{principalId}/apply-template");
        expect(wrapper.find('[data-testid="agent-template-sync-confirm"]').exists()).toBe(false);
        expect(mockedApi.createAgentPrincipal).not.toHaveBeenCalled();
        expect(mockedApi.updateAgentPrincipal).not.toHaveBeenCalled();
        wrapper.unmount();
    });
});
