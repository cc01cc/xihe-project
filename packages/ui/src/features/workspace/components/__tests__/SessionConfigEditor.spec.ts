import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { createI18n } from "vue-i18n";
import SessionConfigEditor from "../SessionConfigEditor.vue";
import { messages as realMessages } from "@/i18n";
import type { SessionConfigSnapshotView } from "@/lib/sessionConfigEditor";
import type * as apiModule from "@/composables/api";

const { requestMock } = vi.hoisted(() => ({
    requestMock: vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
}));

vi.mock("@/composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return { ...actual, request: requestMock };
});

const i18n = createI18n({
    legacy: false,
    locale: "en",
    fallbackLocale: "en",
    messages: { en: realMessages.en },
});

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";

const SNAPSHOT: SessionConfigSnapshotView = {
    digest: "sha256:fixture",
    capturedAt: "2026-12-04T00:00:00Z",
    boundsRevision: "bounds-v1",
    values: {
        "agent-config.runMaxTurns": {
            v: "12",
            desired: "12",
            src: "session",
            clamped: false,
            boundsRevision: "b1",
            bounds: {
                min: 1,
                max: 50,
                mode: "reject",
                overridable: true,
                sources: ["declaration"],
            },
        },
        "agent-config.runMaxTurnsCeiling": {
            v: "50",
            desired: "50",
            src: "instance",
            clamped: false,
            boundsRevision: "b2",
            bounds: { min: 1, max: 50, mode: "reject", overridable: false, instanceOnly: true },
        },
        "agent-config.loopWindowSize": {
            v: "20",
            desired: "20",
            src: "workspace",
            clamped: false,
        },
    },
};

const CLAMPED_SNAPSHOT: SessionConfigSnapshotView = {
    ...SNAPSHOT,
    digest: "sha256:clamped",
    values: {
        ...SNAPSHOT.values,
        "agent-config.runMaxTurns": {
            v: "50",
            desired: "100",
            src: "session",
            clamped: true,
            clampedFrom: "100",
            clampedBy: "agent-config.runMaxTurnsCeiling",
            boundsRevision: "b1",
            bounds: { min: 1, max: 50, mode: "reject", overridable: true },
        },
    },
};

const SNAPSHOT_WITH_FAKE_CONFIG: SessionConfigSnapshotView = {
    ...SNAPSHOT,
    digest: "sha256:with-fake-config",
    values: {
        ...SNAPSHOT.values,
        "mcp.toolAllowlist": {
            v: "read_file",
            desired: "read_file",
            src: "instance",
            clamped: false,
        },
        "approval-policy.mode": {
            v: "auto",
            desired: "auto",
            src: "session",
            clamped: false,
        },
        "agent-config.defaultParticipants": {
            v: "[]",
            desired: "[]",
            src: "session",
            clamped: false,
        },
        "model-config.connectionDefaultTemplates": {
            v: "{}",
            desired: "{}",
            src: "session",
            clamped: false,
        },
    },
};

function metaBody() {
    return {
        keys: [
            {
                key: "agent-config.runMaxTurns",
                overridable: true,
                bounds: [{ key: "agent-config.runMaxTurns", leaf: "runMaxTurns", min: 1, max: 50 }],
            },
            {
                key: "agent-config.runMaxTurnsCeiling",
                overridable: false,
                reason: "INSTANCE_ONLY",
            },
            { key: "agent-config.loopWindowSize", overridable: true },
        ],
    };
}

function mountEditor() {
    return mount(SessionConfigEditor, {
        props: { sessionId: SESSION_ID, snapshot: SNAPSHOT },
        global: { plugins: [i18n] },
    });
}

function mountClampedEditor() {
    return mount(SessionConfigEditor, {
        props: { sessionId: SESSION_ID, snapshot: CLAMPED_SNAPSHOT },
        global: { plugins: [i18n] },
    });
}

beforeEach(() => {
    requestMock.mockReset();
    requestMock.mockImplementation((path: string) => {
        if (path.includes("/meta")) return Promise.resolve(metaBody());
        return Promise.resolve(SNAPSHOT);
    });
});

describe("task-1861 SessionConfigEditor", () => {
    it.each([
        ["INSTANCE_ONLY", "Only configurable at the instance level"],
        ["ENV_LOCKED", "Locked by an environment variable"],
        ["ADMIN_LOCKED", "Locked by an administrator"],
        ["custom reason", "custom reason"],
    ])("renders the guardrail reason %s", async (reason, expected) => {
        requestMock.mockResolvedValue({
            keys: [{ key: "agent-config.runMaxTurnsCeiling", overridable: false, reason }],
        });
        const wrapper = mountEditor();
        await flushPromises();
        const guardrail = wrapper.get(
            '[data-testid="session-config-editor-guardrail-agent-config.runMaxTurnsCeiling"]',
        );
        expect(guardrail.text()).toContain(expected);
        if (reason !== expected) expect(guardrail.text()).not.toContain(reason);
    });

    it("renders a localized reason when metadata is unavailable", async () => {
        requestMock.mockResolvedValue({ keys: [] });
        const wrapper = mountEditor();
        await flushPromises();
        expect(wrapper.text()).toContain(
            "Server metadata is unavailable; this setting is read-only for now",
        );
        expect(wrapper.text()).not.toContain("meta-unavailable");
    });
    it("renders only Run-consumed rows and never requests meta for a ghost row", async () => {
        const wrapper = mount(SessionConfigEditor, {
            props: { sessionId: SESSION_ID, snapshot: SNAPSHOT_WITH_FAKE_CONFIG },
            global: { plugins: [i18n] },
        });
        await flushPromises();

        const metaPaths = requestMock.mock.calls
            .map(([path]) => path)
            .filter((path) => path.includes("/meta"));
        expect(metaPaths).toEqual(["/config/agent-config/meta?layer=instance"]);
        expect(metaPaths.some((path) => path.includes("/config/mcp/"))).toBe(false);
        for (const key of [
            "mcp.toolAllowlist",
            "approval-policy.mode",
            "agent-config.defaultParticipants",
            "model-config.connectionDefaultTemplates",
        ]) {
            expect(wrapper.find(`[data-testid="session-config-editor-row-${key}"]`).exists()).toBe(
                false,
            );
        }
    });

    it("renders the snapshot values with source, desired, range and bounds revision", async () => {
        const wrapper = mountEditor();
        await flushPromises();

        expect(
            wrapper
                .find('[data-testid="session-config-editor-row-agent-config.runMaxTurns"]')
                .exists(),
        ).toBe(true);
        expect(
            wrapper
                .get('[data-testid="session-config-editor-src-agent-config.runMaxTurns"]')
                .text(),
        ).toBe("Session");
        expect(
            wrapper
                .get('[data-testid="session-config-editor-range-agent-config.runMaxTurns"]')
                .text(),
        ).toContain("Effective range");
        expect(
            wrapper
                .get(
                    '[data-testid="session-config-editor-bounds-revision-agent-config.runMaxTurns"]',
                )
                .text(),
        ).toContain("b1");
        expect(
            wrapper
                .find('[data-testid="session-config-editor-draft-agent-config.runMaxTurns"]')
                .exists(),
        ).toBe(true);
    });

    it("keeps an instance-only guardrail read-only and explains why", async () => {
        const wrapper = mountEditor();
        await flushPromises();

        const row = wrapper.get(
            '[data-testid="session-config-editor-row-agent-config.runMaxTurnsCeiling"]',
        );
        expect(row.attributes("data-overridable")).toBe("false");
        expect(
            wrapper
                .find(
                    '[data-testid="session-config-editor-guardrail-agent-config.runMaxTurnsCeiling"]',
                )
                .exists(),
        ).toBe(true);
        expect(
            wrapper
                .find('[data-testid="session-config-editor-draft-agent-config.runMaxTurnsCeiling"]')
                .exists(),
        ).toBe(false);
        expect(
            wrapper
                .get(
                    '[data-testid="session-config-editor-guardrail-agent-config.runMaxTurnsCeiling"]',
                )
                .text(),
        ).toContain("Only configurable at the instance level");
    });

    it("PATCHes only changed keys with the current digest", async () => {
        const wrapper = mountEditor();
        await flushPromises();

        await wrapper
            .get('[data-testid="session-config-editor-draft-agent-config.runMaxTurns"]')
            .setValue("13");
        await wrapper.get('[data-testid="session-config-editor-save"]').trigger("click");
        await flushPromises();

        const patch = requestMock.mock.calls.find(([, options]) => options?.method === "PATCH");
        expect(patch?.[0]).toBe(`/sessions/${SESSION_ID}/config`);
        const body = JSON.parse(String(patch?.[1]?.body ?? "{}"));
        expect(body.digest).toBe("sha256:fixture");
        expect(body.values).toEqual({ "agent-config.runMaxTurns": 13 });
        expect(wrapper.find('[data-testid="session-config-editor-save-error"]').exists()).toBe(
            false,
        );
    });

    it("keeps the user's draft on 409 and offers a re-read", async () => {
        requestMock.mockImplementation((path: string, options?: RequestInit) => {
            if (path.includes("/meta")) return Promise.resolve(metaBody());
            if (options?.method === "PATCH") {
                return Promise.reject({
                    problem: { status: 409, code: "SESSION_CONFIG_CONFLICT" },
                });
            }
            return Promise.resolve(SNAPSHOT);
        });
        const wrapper = mountEditor();
        await flushPromises();

        await wrapper
            .get('[data-testid="session-config-editor-draft-agent-config.runMaxTurns"]')
            .setValue("13");
        await wrapper.get('[data-testid="session-config-editor-save"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="session-config-editor-conflict"]').exists()).toBe(true);
        expect(
            (
                wrapper.get('[data-testid="session-config-editor-draft-agent-config.runMaxTurns"]')
                    .element as HTMLTextAreaElement
            ).value,
        ).toBe("13");
        expect(wrapper.find('[data-testid="session-config-editor-reload"]').exists()).toBe(true);
    });

    it("restores inheritance with the ONE DELETE face and the current digest", async () => {
        requestMock.mockImplementation((path: string, options?: RequestInit) => {
            if (path.includes("/meta")) return Promise.resolve(metaBody());
            if (options?.method === "DELETE") {
                return Promise.resolve(SNAPSHOT);
            }
            return Promise.resolve(SNAPSHOT);
        });
        const wrapper = mountEditor();
        await flushPromises();

        const reset = wrapper.get(
            '[data-testid="session-config-editor-reset-agent-config.runMaxTurns"]',
        );
        expect(reset.attributes("disabled")).toBeUndefined();
        await reset.trigger("click");
        await flushPromises();

        const call = requestMock.mock.calls.find(([, options]) => options?.method === "DELETE");
        expect(call?.[0]).toBe(`/sessions/${SESSION_ID}/config/agent-config.runMaxTurns`);
        expect((call?.[1]?.headers as Record<string, string>)?.["If-Match"]).toBe("sha256:fixture");
        expect(wrapper.find('[data-testid="session-config-editor-save-error"]').exists()).toBe(
            false,
        );
    });

    it("does not offer reset on a row that is already inherited", async () => {
        const wrapper = mountEditor();
        await flushPromises();

        expect(
            wrapper
                .find('[data-testid="session-config-editor-reset-agent-config.loopWindowSize"]')
                .exists(),
        ).toBe(false);
    });

    it("a dirty inherited row's reset discards only the local draft", async () => {
        const wrapper = mountEditor();
        await flushPromises();

        await wrapper
            .get('[data-testid="session-config-editor-draft-agent-config.loopWindowSize"]')
            .setValue("9");
        expect(
            wrapper
                .get('[data-testid="session-config-editor-reset-agent-config.loopWindowSize"]')
                .text(),
        ).toBe("Discard draft");
        await wrapper
            .get('[data-testid="session-config-editor-reset-agent-config.loopWindowSize"]')
            .trigger("click");

        expect(
            (
                wrapper.get(
                    '[data-testid="session-config-editor-draft-agent-config.loopWindowSize"]',
                ).element as HTMLTextAreaElement
            ).value,
        ).toBe("20");
        expect(requestMock.mock.calls.some(([, options]) => options?.method === "DELETE")).toBe(
            false,
        );
    });

    it("shows only rows matching the selected filter", async () => {
        const wrapper = mountEditor();
        await flushPromises();

        await wrapper
            .get('[data-testid="session-config-editor-filter-inherited"]')
            .trigger("click");
        expect(
            wrapper
                .find('[data-testid="session-config-editor-row-agent-config.runMaxTurns"]')
                .exists(),
        ).toBe(false);
        expect(
            wrapper
                .find('[data-testid="session-config-editor-row-agent-config.loopWindowSize"]')
                .exists(),
        ).toBe(true);
    });

    it("seeds the draft from the effective value, not an out-of-range desired", async () => {
        const wrapper = mountClampedEditor();
        await flushPromises();

        const draft = wrapper.get(
            '[data-testid="session-config-editor-draft-agent-config.runMaxTurns"]',
        );
        expect(draft.attributes("value")).toBe("50");
        expect(
            wrapper
                .get('[data-testid="session-config-editor-desired-agent-config.runMaxTurns"]')
                .text(),
        ).toContain("100");
        expect(
            wrapper
                .get('[data-testid="session-config-editor-clamped-agent-config.runMaxTurns"]')
                .text(),
        ).toContain("100");
    });

    it("explains an out-of-range rejection without discarding the draft", async () => {
        requestMock.mockImplementation((path: string, options?: RequestInit) => {
            if (path.includes("/meta")) return Promise.resolve(metaBody());
            if (options?.method === "PATCH") {
                return Promise.reject({
                    problem: { status: 400, code: "SESSION_CONFIG_OUT_OF_RANGE" },
                });
            }
            return Promise.resolve(SNAPSHOT);
        });
        const wrapper = mountEditor();
        await flushPromises();

        await wrapper
            .get('[data-testid="session-config-editor-draft-agent-config.runMaxTurns"]')
            .setValue("99");
        await wrapper.get('[data-testid="session-config-editor-save"]').trigger("click");
        await flushPromises();

        expect(wrapper.get('[data-testid="session-config-editor-save-error"]').text()).toContain(
            "effective range",
        );
        expect(
            (
                wrapper.get('[data-testid="session-config-editor-draft-agent-config.runMaxTurns"]')
                    .element as HTMLTextAreaElement
            ).value,
        ).toBe("99");
    });
});
