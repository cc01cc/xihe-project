import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { nextTick } from "vue";

import { i18n } from "../../../i18n";
import InstanceAgentSkillsDialog from "../../resources/InstanceAgentSkillsDialog.vue";
import SkillsPanel from "../SkillsPanel.vue";
import type {
    AgentSkillSummary,
    SkillDefinitionSummary,
    SkillImportResultPayload,
} from "../../../composables/api";
import type * as apiModule from "../../../composables/api";

const listSkillDefinitions = vi.fn<() => Promise<SkillDefinitionSummary[]>>();
const importSkillDefinitions = vi.fn<(payload: unknown) => Promise<SkillImportResultPayload>>();
const getSkillDefinition = vi.fn<(id: string, includeBody?: boolean) => Promise<null>>(
    async () => null,
);
const ensureSelfPermissions = vi.fn<() => Promise<void>>(async () => {});
const getAgentSkills = vi.fn<
    (workspaceId: string | null | undefined, principalId: string) => Promise<unknown[]>
>(async () => []);
const getSkills = vi.fn<() => Promise<AgentSkillSummary[]>>(async () => []);

const authState = vi.hoisted(() => ({ atoms: new Set<string>() }));

vi.mock("../../../stores/auth", () => ({
    useAuthStore: () => ({
        hasInstanceAtom: (atom: string) => authState.atoms.has(atom),
        ensureSelfPermissions,
    }),
}));

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            listSkillDefinitions: () => listSkillDefinitions(),
            importSkillDefinitions: (payload: unknown) => importSkillDefinitions(payload),
            getSkillDefinition: (id: string, includeBody?: boolean) =>
                getSkillDefinition(id, includeBody),
            getAgentSkills: (workspaceId: string | null | undefined, principalId: string) =>
                getAgentSkills(workspaceId, principalId),
            getSkills: () => getSkills(),
        },
    };
});

function skill(overrides: Partial<SkillDefinitionSummary> = {}): SkillDefinitionSummary {
    return {
        skillId: "skill-a",
        name: "commit-msg-review",
        definitionScope: { type: "instance", workspaceId: null },
        description: "按仓库规范检查 commit message。",
        bodyTokensEst: 412,
        oversize: false,
        trusted: false,
        sourcePath: "skills/commit-msg-review/SKILL.md",
        contentHash: "a".repeat(64),
        version: 3,
        attachments: [],
        updatedAt: "2026-12-01T00:00:00Z",
        ...overrides,
    };
}

function createdResult(): SkillImportResultPayload {
    return {
        results: [
            {
                skillId: "skill-new",
                name: "meeting-notes",
                action: "created",
                version: 1,
                bodyTokensEst: 10,
                oversize: false,
            },
        ],
        rejected: [],
        summary: { created: 1, updated: 0, unchanged: 0, rejected: 0, oversize: 0 },
    };
}

function q<T extends Element = HTMLElement>(selector: string): T {
    const node = document.body.querySelector<T>(selector);
    if (!node) throw new Error("missing node: " + selector);
    return node;
}

async function fillCreateForm(): Promise<void> {
    const values: Array<[string, string]> = [
        ["personal-skill-create-name", "meeting-notes"],
        ["personal-skill-create-description", "整理会议纪要"],
        ["personal-skill-create-body", "## 步骤\n\n1. 提炼结论"],
    ];
    for (const [testId, value] of values) {
        const input = q<HTMLInputElement | HTMLTextAreaElement>(`[data-testid="${testId}"]`);
        input.value = value;
        input.dispatchEvent(new Event("input"));
    }
    await nextTick();
}

beforeEach(() => {
    vi.clearAllMocks();
    document.body.innerHTML = "";
    authState.atoms.clear();
    listSkillDefinitions.mockResolvedValue([skill()]);
    importSkillDefinitions.mockResolvedValue(createdResult());
    getSkills.mockResolvedValue([]);
});

describe("SkillsPanel · instance create（task-1696）", () => {
    it("创建 instance Skill 后刷新同一列表，payload 不含 trusted", async () => {
        authState.atoms.add("MANAGE_SKILL_LIBRARY");
        listSkillDefinitions.mockResolvedValueOnce([skill()]).mockResolvedValueOnce([
            skill(),
            skill({
                skillId: "skill-new",
                name: "meeting-notes",
                description: "整理会议纪要",
                sourcePath: "manual/meeting-notes/SKILL.md",
                version: 1,
            }),
        ]);
        const wrapper = mount(SkillsPanel, {
            global: { plugins: [i18n], stubs: { RouterLink: true } },
            attachTo: document.body,
        });
        await flushPromises();

        q('[data-testid="settings-skills-create"]').click();
        await flushPromises();

        const dialog = q('[data-testid="personal-skill-create-dialog"]');
        expect(dialog.getAttribute("data-scope")).toBe("instance");
        expect(q('[data-testid="skill-create-scope"]').textContent).toContain("实例");

        await fillCreateForm();
        q('[data-testid="personal-skill-create-submit"]').click();
        await flushPromises();
        await nextTick();

        expect(importSkillDefinitions).toHaveBeenCalledTimes(1);
        const payload = importSkillDefinitions.mock.calls[0]![0] as {
            definitionScope: Record<string, unknown>;
            skills: Array<Record<string, unknown>>;
        };
        expect(payload.definitionScope).toEqual({ type: "instance" });
        expect("trusted" in payload.skills[0]!).toBe(false);

        expect(listSkillDefinitions).toHaveBeenCalledTimes(2);
        await flushPromises();
        expect(document.body.querySelector('[data-testid="skill-item-skill-new"]')).not.toBeNull();
        wrapper.unmount();
    });

    it("无 MANAGE_SKILL_LIBRARY 时入口置灰，不打开创建框", async () => {
        const wrapper = mount(SkillsPanel, {
            global: { plugins: [i18n], stubs: { RouterLink: true } },
            attachTo: document.body,
        });
        await flushPromises();

        const entry = q<HTMLButtonElement>('[data-testid="settings-skills-create"]');
        expect(entry.disabled).toBe(true);
        entry.click();
        await flushPromises();
        expect(
            document.body.querySelector('[data-testid="personal-skill-create-dialog"]'),
        ).toBeNull();
        wrapper.unmount();
    });

    it("新建的 instance Skill 出现在 Agent 技能绑定候选里", async () => {
        getSkills.mockResolvedValue([
            {
                skillId: "skill-new",
                name: "meeting-notes",
                definitionScope: { type: "instance" },
            },
        ]);
        const wrapper = mount(InstanceAgentSkillsDialog, {
            props: { open: true, principal: { id: "agent-1", name: "Lead" } },
            global: { plugins: [i18n] },
            attachTo: document.body,
        });
        await flushPromises();

        expect(getSkills).toHaveBeenCalledTimes(1);
        expect(
            document.body.querySelector('[data-testid="instance-agent-skills-no-candidates"]'),
        ).toBeNull();
        const trigger = q('[data-testid="instance-agent-skills-select"]');
        expect(trigger.hasAttribute("disabled")).toBe(false);
        wrapper.unmount();
    });
});
