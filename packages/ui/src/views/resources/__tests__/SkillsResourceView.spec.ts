import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import SkillsResourceView from "../SkillsResourceView.vue";
import { i18n } from "../../../i18n";

/**
 * task-2199 / WUI-019: one list + scope filter. The two scopes are the same collection
 * filtered by `definitionScope.type`; the page must not render two full-page modes.
 */
const mocks = vi.hoisted(() => ({
    query: {} as Record<string, unknown>,
    instanceSkills: [] as Array<Record<string, unknown>>,
    personalSkills: [] as Array<Record<string, unknown>>,
    hasAtom: vi.fn<(atom: string) => boolean>(),
}));

vi.mock("vue-router", () => ({
    useRoute: () => ({ query: mocks.query }),
    RouterLink: { template: "<a><slot /></a>" },
}));

vi.mock("../../../composables/api", () => ({
    api: {
        listSkillDefinitions: async () => mocks.instanceSkills,
        listPersonalSkills: async () => mocks.personalSkills,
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

function skill(skillId: string, name: string, scope: "instance" | "user"): Record<string, unknown> {
    return {
        skillId,
        name,
        version: 1,
        definitionScope: { type: scope },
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
                PersonalSkillCreateDialog: true,
                SkillsImportDialog: true,
                RouterLink: { template: "<a><slot /></a>" },
            },
        },
    });
}

beforeEach(() => {
    mocks.query = {};
    mocks.instanceSkills = [skill("i1", "Platform skill", "instance")];
    mocks.personalSkills = [skill("u1", "Mine", "user")];
    mocks.hasAtom.mockReturnValue(true);
});

describe("SkillsResourceView — one list with scope filter", () => {
    it("renders both scopes in one list", async () => {
        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="skills-unified-list"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-i1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-u1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="stub-skills-instance"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="stub-skills-personal"]').exists()).toBe(false);
    });

    it("filters within the same list instead of switching pages", async () => {
        const wrapper = mountView();
        await flushPromises();

        await wrapper.get('[data-testid="skills-scope-filter-user"]').trigger("click");
        expect(wrapper.find('[data-testid="skill-item-u1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-i1"]').exists()).toBe(false);

        await wrapper.get('[data-testid="skills-scope-filter-instance"]').trigger("click");
        expect(wrapper.find('[data-testid="skill-item-i1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-u1"]').exists()).toBe(false);
    });

    it("pins the filter from ?layer=INSTANCE", async () => {
        mocks.query = { layer: "INSTANCE" };
        const wrapper = mountView();
        await flushPromises();

        expect(wrapper.find('[data-testid="skill-item-i1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-u1"]').exists()).toBe(false);
    });

    it("prop layer wins over the query", async () => {
        mocks.query = { layer: "USER" };
        const wrapper = mountView({ layer: "INSTANCE" });
        await flushPromises();

        expect(wrapper.find('[data-testid="skill-item-i1"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="skill-item-u1"]').exists()).toBe(false);
    });
});
