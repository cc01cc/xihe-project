import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import { createMemoryHistory, createRouter } from "vue-router";
import ConfigDomainPanel, {
    type DomainField,
} from "../../../../components/settings/ConfigDomainPanel.vue";
import {
    api,
    type ApiWorkspaceMember,
    type WorkspaceAgentBinding,
} from "../../../../composables/api";
import { messages as productMessages } from "../../../../i18n";
import { clearTabWorkspace, writeTabWorkspace } from "../../../../lib/workspaceContext";

const WORKSPACE_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const AGENT_ID = "11111111-1111-4111-8111-111111111111";
const HUMAN_ID = "22222222-2222-4222-8222-222222222222";
const EDITOR = "config-participants-agent-config-defaultParticipants";

const i18n = createI18n({
    legacy: false,
    locale: "zh-Hans",
    fallbackLocale: "en",
    messages: productMessages,
});

function router() {
    return createRouter({
        history: createMemoryHistory(),
        routes: [
            { path: "/settings/workspace/agent-config", component: { template: "<div />" } },
            { path: "/settings/instance/agent-config", component: { template: "<div />" } },
            { path: "/settings/user/agent-config", component: { template: "<div />" } },
        ],
    });
}

function agent(): WorkspaceAgentBinding {
    return {
        principalId: AGENT_ID,
        name: "Alpha",
        origin: "USER",
        bound: true,
        disabled: false,
        templateId: null,
        templateName: null,
        createdAt: "2026-12-11T00:00:00Z",
        permissionsSnapshot: [],
    };
}

function member(): ApiWorkspaceMember {
    return {
        userId: HUMAN_ID,
        username: "beta",
        email: "beta@example.com",
        name: "Beta",
        role: "EDITOR",
        createdAt: "2026-12-11T00:00:00Z",
    };
}

const schema: DomainField[] = [{ key: "runMaxTurns", label: "Run max turns", type: "number" }];

function mountPanel(entries: Record<string, string>) {
    return mount(ConfigDomainPanel, {
        props: {
            domain: "agent-config",
            title: "Agent config",
            layer: "workspace",
            entries,
            schema,
        },
        global: { plugins: [i18n, router()] },
    });
}

async function save(wrapper: ReturnType<typeof mountPanel>) {
    const button = wrapper
        .findAll("button")
        .find((item) => item.text() === i18n.global.t("common.save"));
    expect(button, "save button must be rendered").toBeTruthy();
    await button!.trigger("click");
    return wrapper.emitted("save")?.at(-1)?.[0] as Record<string, string>;
}

beforeEach(() => {
    clearTabWorkspace();
    writeTabWorkspace({ id: WORKSPACE_ID });
    vi.spyOn(api, "getWorkspaceAgents").mockResolvedValue([agent()]);
    vi.spyOn(api, "listWorkspaceMembers").mockResolvedValue([member()]);
});

afterEach(() => {
    clearTabWorkspace();
    vi.restoreAllMocks();
});

describe("defaultParticipants friendly editor", () => {
    it("injects the workspace-only field and shows names, business roles and delivery choices", async () => {
        const wrapper = mountPanel({
            defaultParticipants: JSON.stringify([
                {
                    principalKind: "AGENT",
                    principalId: AGENT_ID,
                    role: "MEMBER",
                    wakePolicy: "MENTION",
                    deliveryDefaults: ["to"],
                },
            ]),
        });
        await flushPromises();

        const editor = wrapper.get(`[data-testid="${EDITOR}"]`);
        expect(editor.text()).toContain("Alpha");
        expect(editor.text()).toContain("智能体");
        expect(editor.text()).toContain("接收人");
        expect(editor.text()).toContain("已有会话");
        expect(editor.text()).toContain("覆盖");
        expect(editor.text()).toContain("继承");
        expect(editor.text()).not.toContain("MEMBER");
        expect(wrapper.find('[data-testid="' + EDITOR + '-cc-0"]').exists()).toBe(true);
        expect(wrapper.find(`[data-testid="${EDITOR}-mention_only-0"]`).exists()).toBe(true);
    });

    it("writes delivery token changes back without dropping unrelated payload fields", async () => {
        const wrapper = mountPanel({
            defaultParticipants: JSON.stringify([
                {
                    principalKind: "AGENT",
                    principalId: AGENT_ID,
                    role: "MEMBER",
                    wakePolicy: "MENTION",
                    deliveryDefaults: ["to"],
                    customNote: "keep-me",
                },
            ]),
        });
        await flushPromises();

        await wrapper.get(`[data-testid="${EDITOR}-cc-0"]`).setValue(true);
        const body = await save(wrapper);
        const saved = JSON.parse(body.defaultParticipants) as Array<Record<string, unknown>>;

        expect(saved).toHaveLength(1);
        expect(saved[0]).toMatchObject({
            principalKind: "AGENT",
            principalId: AGENT_ID,
            role: "MEMBER",
            wakePolicy: "MENTION",
            deliveryDefaults: ["to", "cc"],
            customNote: "keep-me",
        });
    });

    it("adds a human participant with a conservative mention-only default", async () => {
        const wrapper = mountPanel({ defaultParticipants: "[]" });
        await flushPromises();

        await wrapper.get(`[data-testid="${EDITOR}-add-HUMAN:${HUMAN_ID}"]`).trigger("click");
        const body = await save(wrapper);
        const saved = JSON.parse(body.defaultParticipants) as Array<Record<string, unknown>>;

        expect(saved).toEqual([
            {
                principalKind: "HUMAN",
                principalId: HUMAN_ID,
                role: "MEMBER",
                deliveryDefaults: ["mention_only"],
            },
        ]);
        expect(wrapper.get(`[data-testid="${EDITOR}-row-0"]`).text()).toContain("Beta");
        expect(wrapper.get(`[data-testid="${EDITOR}-row-0"]`).text()).toContain("成员");
    });

    it("preserves invalid raw JSON for repair instead of silently replacing it", async () => {
        const wrapper = mountPanel({ defaultParticipants: "{not-json" });
        await flushPromises();

        expect(wrapper.text()).toContain("不是参与者数组");
        expect(
            (wrapper.get(`[data-testid="${EDITOR}-raw"]`).element as HTMLTextAreaElement).value,
        ).toBe("{not-json");
        expect(wrapper.findAll(`[data-testid^="${EDITOR}-row-"]`)).toHaveLength(0);
    });
});
