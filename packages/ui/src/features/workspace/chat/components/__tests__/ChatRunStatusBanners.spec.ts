import { afterEach, describe, expect, it } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { applyLocale } from "../../../../../i18n/locale.ts";
import { i18n } from "../../../../../i18n/index.ts";
import ChatRunStatusBanners from "../ChatRunStatusBanners.vue";

function mountBanners(
    sessionStreamState: "connected" | "reconnecting" | "disconnected",
    sessionStreamDetail: string | null = null,
) {
    return mount(ChatRunStatusBanners, {
        props: {
            recovery: null,
            recoveryClass: "",
            recoveryRole: "status",
            sessionStreamState,
            sessionStreamDetail,
        },
        global: { plugins: [i18n] },
    });
}

afterEach(() => {
    applyLocale("zh-Hans");
});

describe("task-1956 session stream banner", () => {
    it("stays silent while the session stream is connected", () => {
        const wrapper = mountBanners("connected");
        expect(wrapper.find('[data-testid="session-stream-banner"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("announces reconnecting without adding a competing action", () => {
        const wrapper = mountBanners("reconnecting");
        const banner = wrapper.get('[data-testid="session-stream-banner"]');
        expect(banner.attributes("role")).toBe("status");
        expect(banner.text()).toContain(i18n.global.t("chat.sessionStreamReconnecting"));
        expect(wrapper.find('[data-testid="session-stream-reconnect"]').exists()).toBe(false);
        wrapper.unmount();
    });

    it("shows the disconnect reason and emits one reconnect request", async () => {
        const wrapper = mountBanners("disconnected", "Access denied");
        const banner = wrapper.get('[data-testid="session-stream-banner"]');
        expect(banner.attributes("role")).toBe("alert");
        expect(banner.text()).toContain(i18n.global.t("chat.sessionStreamDisconnected"));
        expect(banner.text()).toContain("Access denied");

        await wrapper.get('[data-testid="session-stream-reconnect"]').trigger("click");
        await flushPromises();
        expect(wrapper.emitted("reconnectSessionStream")).toHaveLength(1);
        wrapper.unmount();
    });

    it("keeps the English copy complete", () => {
        applyLocale("en");
        const wrapper = mountBanners("disconnected");
        expect(wrapper.text()).toContain(i18n.global.t("chat.sessionStreamDisconnected"));
        expect(wrapper.text()).toContain(i18n.global.t("chat.sessionStreamReconnect"));
        wrapper.unmount();
    });
});
