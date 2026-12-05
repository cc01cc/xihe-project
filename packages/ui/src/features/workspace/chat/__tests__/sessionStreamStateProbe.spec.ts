import { beforeEach, describe, expect, it, vi } from "vitest";
import { defineComponent, onMounted } from "vue";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { chatTransport } from "@/services/chatTransport";
import type { ChatTransportState } from "@/services/chatTransport";
import { useSSE } from "../composables/useSSE";

const SESSION_ID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa";

vi.mock("@/services/chatTransport", () => ({
    chatTransport: {
        sendMessages: vi.fn<typeof chatTransport.sendMessages>().mockResolvedValue(undefined),
        stop: vi.fn<typeof chatTransport.stop>(),
        getState: vi
            .fn<typeof chatTransport.getState>()
            .mockReturnValue({ isConnected: false, isConnecting: false } as ChatTransportState),
    },
}));

function createTransportController() {
    let onopen: ((response: Response) => void | Promise<void>) | undefined,
        onerror: ((error: Error) => void | Promise<void>) | undefined,
        onclose: (() => void | Promise<void>) | undefined;

    vi.mocked(chatTransport.sendMessages).mockImplementation(
        (
            _sessionId: string,
            options: {
                onopen?: typeof onopen;
                onerror?: typeof onerror;
                onclose?: typeof onclose;
            },
        ) => {
            onopen = options.onopen;
            onerror = options.onerror;
            onclose = options.onclose;
            return Promise.resolve();
        },
    );

    return {
        simulateOpen(response = new Response(null, { status: 200 })) {
            return onopen?.(response);
        },
        simulateError(message: string) {
            return onerror?.(new Error(message));
        },
        simulateClose() {
            return onclose?.();
        },
    };
}

function mountProbe() {
    let stream!: ReturnType<typeof useSSE>;
    const Probe = defineComponent({
        setup() {
            stream = useSSE(SESSION_ID);
            onMounted(() => stream.connect());
            return {
                connectionState: stream.connectionState,
                reconnect: stream.reconnect,
            };
        },
        template: `
            <div data-testid="session-stream" :data-state="connectionState">
                <span>{{ connectionState }}</span>
                <button
                    v-if="connectionState === 'disconnected'"
                    data-testid="session-stream-reconnect"
                    type="button"
                    @click="reconnect"
                >
                    reconnect
                </button>
            </div>
        `,
    });
    return { wrapper: mount(Probe), stream };
}

beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
});

describe("session stream state probe", () => {
    it("renders connected/reconnecting/disconnected and reconnects only the session stream", async () => {
        const transport = createTransportController();
        const { wrapper, stream } = mountProbe();
        await flushPromises();

        expect(wrapper.get("[data-testid='session-stream']").attributes("data-state")).toBe(
            "reconnecting",
        );

        await transport.simulateOpen();
        await flushPromises();
        expect(wrapper.get("[data-testid='session-stream']").attributes("data-state")).toBe(
            "connected",
        );

        await transport.simulateError("network failure");
        await flushPromises();
        expect(wrapper.get("[data-testid='session-stream']").attributes("data-state")).toBe(
            "reconnecting",
        );

        await transport.simulateClose();
        await flushPromises();
        expect(wrapper.get("[data-testid='session-stream']").attributes("data-state")).toBe(
            "reconnecting",
        );

        stream.disconnect();
        await flushPromises();
        expect(wrapper.get("[data-testid='session-stream']").attributes("data-state")).toBe(
            "disconnected",
        );
        expect(wrapper.find("[data-testid='session-stream-reconnect']").exists()).toBe(true);

        await wrapper.get("[data-testid='session-stream-reconnect']").trigger("click");
        await flushPromises();
        expect(wrapper.get("[data-testid='session-stream']").attributes("data-state")).toBe(
            "reconnecting",
        );
        expect(chatTransport.sendMessages).toHaveBeenCalledTimes(2);

        await transport.simulateOpen();
        await flushPromises();
        expect(wrapper.get("[data-testid='session-stream']").attributes("data-state")).toBe(
            "connected",
        );
        wrapper.unmount();
    });
});
