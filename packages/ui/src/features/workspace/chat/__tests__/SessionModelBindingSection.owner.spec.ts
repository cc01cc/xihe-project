import { beforeEach, describe, expect, it, vi } from "vitest";
import { mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import SessionModelBindingSection from "../components/SessionModelBindingSection.vue";
import { i18n } from "../../../../i18n";
import { useAuthStore } from "../../../../stores/auth";
import { useConfigStore } from "../../../../stores/config";
import { useSessionStore } from "../../../../stores/session";
import type { Session } from "../../../../types";

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";
const OWNER_ID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
const OTHER_ID = "cccccccc-cccc-4ccc-8ccc-cccccccccccc";

function sessionRow(ownerUserId: string): Session {
    return {
        id: SESSION_ID,
        title: "owner projection",
        createdAt: "2026-12-10T00:00:00Z",
        updatedAt: "2026-12-10T00:00:00Z",
        ownerUserId,
        modelProvider: "openai",
        modelName: "gpt-test",
        providerConnectionId: "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
        connectionRevision: 3,
    };
}

function mountSection(userId: string, ownerUserId: string) {
    const auth = useAuthStore();
    auth.user = { id: userId } as never;
    useSessionStore().sessions = [sessionRow(ownerUserId)];
    const config = useConfigStore();
    vi.spyOn(config, "ensureChatModelSource").mockResolvedValue(undefined);
    vi.spyOn(config, "setSessionModel").mockImplementation(() => undefined);
    return mount(SessionModelBindingSection, {
        props: { sessionId: SESSION_ID },
        global: { plugins: [i18n] },
    });
}

beforeEach(() => {
    setActivePinia(createPinia());
    vi.restoreAllMocks();
});

describe("SessionModelBindingSection owner authority", () => {
    it("lets the session owner edit the model binding", () => {
        const wrapper = mountSection(OWNER_ID, OWNER_ID);
        expect(
            wrapper.get('[data-testid="session-model-editor"]').attributes("data-editable"),
        ).toBe("true");
        expect(
            wrapper.get('[data-testid="session-model-clear"]').attributes("disabled"),
        ).toBeUndefined();
    });

    it("keeps a non-owner read-only", () => {
        const wrapper = mountSection(OTHER_ID, OWNER_ID);
        expect(
            wrapper.get('[data-testid="session-model-editor"]').attributes("data-editable"),
        ).toBe("false");
        expect(
            wrapper.get('[data-testid="session-model-clear"]').attributes("disabled"),
        ).toBeDefined();
    });
});
