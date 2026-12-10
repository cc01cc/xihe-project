import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import SkillsResourceView from "../SkillsResourceView.vue";
import { i18n } from "../../../i18n";

/**
 * task-2224: USER, WORKSPACE and INSTANCE share one list. The filter pills narrow
 * that list; no page-level layer tabs are involved.
 */
const mocks = vi.hoisted(() => ({
    query: {} as Record<string, unknown>,
    workspaceId: "ws-1" as string | null,
    instanceSkills: [] as Array<Record<string, unknown>>,
    personalSkills: [] as Array<Record<string, unknown>>,
    workspaceSkills: [] as Array<Record<string, unknown>>,
    instanceFails: false,
    personalFails: false,
    workspaceFails: false,
    hasAtom: vi.fn<(atom: string) => boolean>(),
    listWorkspaceSkillDefinitions: vi.fn<(workspaceId: string) => Promise<unknown[]>>(),
}));

vi.mock("vue-router", () => ({
    useRoute: () => ({ query: mocks.query }),
    RouterLink: { template: "<a><slot /></a>" },
}));

vi.mock("../../../lib/workspaceContext", () => ({
    readTabWorkspaceId: () => mocks.workspaceId,
    tabWorkspaceRevisionRef: () => ({ value: 0 }),
}));

vi.mock("../../../composables/api", () => ({
    api: {
        listSkillDefinitions: async () => {
            if (mocks.instanceFails) throw new Error("instance failed");
            return mocks.instanceSkills;
        },
        listPersonalSkills: async () => {
            if (mocks.personalFails) throw new Error("personal failed");
            return mocks.personalSkills;
        },
        listWorkspaceSkillDefinitions: mocks.listWorkspaceSkillDefinitions,
        getSkillDefinition: async () => ({ body: "body" }),
        importSkillDefinitions: vi.fn<() => Promise<unknown>>(),
    },
}));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        ensureSelfPermissions: vi.fn<() => Promise<void>>(),
        hasInstanceAtom: mocks.hasAtom,
    }),
}));

function skill(
    skillId: string,
    name: string,
    scope: "instance" | "user" | "workspace",
): Record<string, unknown> {
    return {
        skillId,
        name,
        version: 1,
        definitionScope: {
            type: scope,
            workspaceId: scope === "workspace" ? "ws-1" : null,
        },
        description: `${name} description`,
        bodyTokensEst: 10,
        updatedAt: "2026-12-09T00:00:00Z",
        sourcePath: `${name}.md`,
        attachments: [],
        oversize: false,
        trusted: scope === "instance",
    };
}

function mountView(props: Record<string, unknown> = {}) {
    return mount(SkillsResourceView, {
        props,
        global: {
            plugins: [i18n],
            stubs: {
                PersonalSkillCreateDialog: {
                    props: ["open", "scope"],
                    template: '<div data-testid="stub-create" :data-scope="scope" />',
                },
                SkillsImportDialog: {
                    props: ["open", "scope"],
                    template: '<div data-testid="stub-import" :data-scope="scope" />',
                },
                RouterLink: { template: "<a><slot /></a>" },
            },
        },
    });
}

beforeEach(() => {
    mocks.query = {};
    mocks.workspaceId = "ws-1";
    mocks.instanceSkills = [skill("i1", "Platform skill", "instance")];
    mocks.personalSkills = [skill("u1", "Mine", "user")];
    mocks.workspaceSkills = [skill("w1", "Team skill", "workspace")];
    mocks.instanceFails = false;
    mocks.personalFails = false;
    mocks.workspaceFails = false;
    mocks.hasAtom.mockReturnValue(true);
    mocks.listWorkspaceSkillDefinitions.mockReset();
    mocks.listWorkspaceSkillDefinitions.mockImplementation(async () => {
        if (mocks.workspaceFails) throw new Error("workspace failed");
        return mocks.workspaceSkills;
    });
});

describe("SkillsResourceView — one list for all definition layers", () => {
    it("merges USER, WORKSPACE and INSTANCE rows and labels each layer", async () => {
        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="skills-unified-list"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-u1"]').attributes("data-skill-scope")).toBe(
            "USER",
        );
        expect(wrapper.find('[data-testid="skill-item-w1"]').attributes("data-skill-scope")).toBe(
            "WORKSPACE",
        );
        expect(wrapper.find('[data-testid="skill-item-i1"]').attributes("data-skill-scope")).toBe(
            "INSTANCE",
        );
        expect(wrapper.text()).toContain("我的");
        expect(wrapper.text()).toContain("本工作区");
        expect(wrapper.text()).toContain("全平台");
    });

    it("filters all three layers without switching pages", async () => {
        const wrapper = mountView();
        await flushPromises();

        await wrapper.get('[data-testid="skills-scope-filter-user"]').trigger("click");
        expect(wrapper.find('[data-testid="skill-item-u1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-w1"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="skill-item-i1"]').exists()).toBe(false);

        await wrapper.get('[data-testid="skills-scope-filter-workspace"]').trigger("click");
        expect(wrapper.find('[data-testid="skill-item-u1"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="skill-item-w1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-i1"]').exists()).toBe(false);

        await wrapper.get('[data-testid="skills-scope-filter-instance"]').trigger("click");
        expect(wrapper.find('[data-testid="skill-item-u1"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="skill-item-w1"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="skill-item-i1"]').exists()).toBe(true);

        await wrapper.get('[data-testid="skills-scope-filter-all"]').trigger("click");
        expect(wrapper.findAll('[data-testid^="skill-item-"]')).toHaveLength(3);
    });

    it("keeps workspace as a filter and starts from ?layer=WORKSPACE", async () => {
        mocks.query = { layer: "WORKSPACE" };
        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="skill-item-u1"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="skill-item-w1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-i1"]').exists()).toBe(false);
    });

    it("prop layer wins over the query", async () => {
        mocks.query = { layer: "WORKSPACE" };
        const wrapper = mountView({ layer: "INSTANCE" });
        await flushPromises();

        expect(wrapper.find('[data-testid="skill-item-i1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-w1"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="skill-item-u1"]').exists()).toBe(false);
    });
});

describe("SkillsResourceView — write entries follow the selected definition layer", () => {
    it("hides create/import while browsing All", async () => {
        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="skills-create"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="skills-import"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="skills-choose-write-layer"]').exists()).toBe(true);
    });

    it("routes personal writes to USER and instance writes to INSTANCE", async () => {
        const wrapper = mountView();
        await flushPromises();

        await wrapper.get('[data-testid="skills-scope-filter-user"]').trigger("click");
        expect(wrapper.find('[data-testid="skills-create"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skills-import"]').exists()).toBe(true);
        expect(wrapper.get('[data-testid="stub-create"]').attributes("data-scope")).toBe("user");
        expect(wrapper.get('[data-testid="stub-import"]').attributes("data-scope")).toBe("user");

        await wrapper.get('[data-testid="skills-scope-filter-instance"]').trigger("click");
        expect(wrapper.get('[data-testid="stub-create"]').attributes("data-scope")).toBe(
            "instance",
        );
        expect(wrapper.get('[data-testid="stub-import"]').attributes("data-scope")).toBe(
            "instance",
        );
    });

    it("does not lend the instance permission to the personal filter", async () => {
        mocks.hasAtom.mockImplementation((atom) => atom === "MANAGE_SKILL_LIBRARY");
        const wrapper = mountView();
        await flushPromises();

        await wrapper.get('[data-testid="skills-scope-filter-user"]').trigger("click");
        expect(wrapper.get('[data-testid="skills-create"]').attributes("disabled")).toBeDefined();
        expect(wrapper.get('[data-testid="skills-import"]').attributes("disabled")).toBeDefined();

        await wrapper.get('[data-testid="skills-scope-filter-instance"]').trigger("click");
        expect(wrapper.get('[data-testid="skills-create"]').attributes("disabled")).toBeUndefined();
        expect(wrapper.get('[data-testid="skills-import"]').attributes("disabled")).toBeUndefined();
    });

    it("keeps workspace writes unavailable and explains the missing workspace context", async () => {
        const wrapper = mountView();
        await flushPromises();

        await wrapper.get('[data-testid="skills-scope-filter-workspace"]').trigger("click");
        expect(wrapper.find('[data-testid="skills-create"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="skills-import"]').exists()).toBe(false);

        mocks.workspaceId = null;
        mocks.query = { layer: "WORKSPACE" };
        mocks.listWorkspaceSkillDefinitions.mockClear();
        const withoutWorkspace = mountView();
        await flushPromises();

        expect(withoutWorkspace.find('[data-testid="skills-workspace-unavailable"]').exists()).toBe(
            true,
        );
        expect(mocks.listWorkspaceSkillDefinitions).not.toHaveBeenCalled();
    });
});

describe("SkillsResourceView — readable states", () => {
    it("marks a partial read without pretending the list is complete", async () => {
        mocks.workspaceFails = true;
        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="skills-partial"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-u1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-i1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-w1"]').exists()).toBe(false);
    });

    it("shows a localized error and retry when every scope fails", async () => {
        mocks.instanceFails = true;
        mocks.personalFails = true;
        mocks.workspaceFails = true;
        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="skills-load-error"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skills-retry"]').exists()).toBe(true);
    });

    it("does not turn an empty API result into an error", async () => {
        mocks.instanceSkills = [];
        mocks.personalSkills = [];
        mocks.workspaceSkills = [];
        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="skills-load-error"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="skills-empty"]').exists()).toBe(true);
    });
});
