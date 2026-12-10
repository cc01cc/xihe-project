import { describe, expect, it } from "vitest";
import { mount } from "@vue/test-utils";
import { nextTick } from "vue";
import { i18n } from "../../../../i18n";
import { presentError } from "../../../../lib/errorMessages";
import ChatFailedSendNotice from "../components/ChatFailedSendNotice.vue";

function mountNotice(code: string, detail = "backend detail") {
    const t = (key: string) => i18n.global.t(key) as string;
    return mount(ChatFailedSendNotice, {
        props: {
            notice: {
                id: "failed-1",
                sessionId: "session-1",
                role: "user",
                content: "original question",
                timestamp: "2026-12-11T00:00:00Z",
                runStatus: "failed",
                errorCode: code,
                error: detail,
            },
            presentation: presentError(t, { code, detail }),
            agentName: "Agent One",
            target: { connection: "conn-1", model: "model-one" },
        },
        global: { plugins: [i18n] },
    });
}

describe("ChatFailedSendNotice error recovery (task-2284)", () => {
    it("keeps the error code out of the first screen and folds it with diagnostics", async () => {
        const wrapper = mountNotice("LLM_NOT_CONFIGURED");

        expect(wrapper.get('[data-testid="chat-failed-send"]').text()).toContain(
            i18n.global.t("errors.recoveryLlmNotConfigured"),
        );
        expect(wrapper.text()).not.toContain("LLM_NOT_CONFIGURED");
        expect(wrapper.find('[data-testid="chat-failed-send-code"]').exists()).toBe(false);

        await wrapper.get('[data-testid="chat-failed-send-detail-toggle"]').trigger("click");
        await nextTick();

        expect(wrapper.get('[data-testid="chat-failed-send-code"]').text()).toBe(
            "LLM_NOT_CONFIGURED",
        );
        expect(wrapper.get('[data-testid="chat-failed-send-detail-body"]').text()).toContain(
            "backend detail",
        );
        expect(wrapper.get('[data-testid="chat-failed-send-context"]').text()).toContain("conn-1");
        wrapper.unmount();
    });

    it("offers repair first and retry only as the post-fix replay", async () => {
        const wrapper = mountNotice("PROVIDER_REQUIRED");

        expect(wrapper.get('[data-testid="chat-failed-send-action-repair"]').text()).toBe(
            i18n.global.t("errors.recoveryProviderAction"),
        );
        expect(wrapper.get('[data-testid="chat-failed-send-action-retry"]').text()).toBe(
            i18n.global.t("errors.recoveryRetry"),
        );
        expect(wrapper.get('[data-testid="chat-failed-send-alternative"]').text()).toContain(
            "原消息会保留",
        );
        wrapper.unmount();
    });

    it("routes a grant denial to a new Session instead of a dead retry", async () => {
        const wrapper = mountNotice("TOOL_GRANT_DENIED");

        expect(wrapper.find('[data-testid="chat-failed-send-action-repair"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="chat-failed-send-action-new-session"]').exists()).toBe(
            true,
        );
        expect(wrapper.find('[data-testid="chat-failed-send-action-retry"]').exists()).toBe(false);
        wrapper.unmount();
    });
});
