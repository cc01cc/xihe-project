import { afterEach, beforeAll, beforeEach, describe, expect, it, vi } from "vitest";
import { defineComponent, h, nextTick } from "vue";
import { flushPromises, mount } from "@vue/test-utils";
import { createPinia, setActivePinia } from "pinia";
import { i18n } from "../../../i18n";
import {
    useWorkspaceConnectionStore,
    WORKSPACE_EVENT_CONNECT_FAILED_CODE,
    WORKSPACE_EVENT_CONNECT_TIMEOUT_CODE,
    WORKSPACE_EVENT_CONNECT_TIMEOUT_MS,
    WORKSPACE_EVENT_FIRST_READY_TIMEOUT_MS,
    WORKSPACE_EVENT_HEARTBEAT_INTERVAL_MS,
} from "../../../stores/workspaceConnection";
import { readFileSync } from "node:fs";
import { resolve } from "node:path";

/**
 * 服务端首心跳常量的唯一事实源是 CP 源码，不是 UI 自洽常量。测试直接读
 * `WorkspaceEventManager.java`，这样服务端调大/调小窗口时这里会立刻暴露，
 * 而不是继续比较两个 UI 常量。
 */
function serverHeartbeatIntervalMs(): number {
    const source = readFileSync(
        resolve(
            __dirname,
            "../../../../../control-plane/src/main/java/com/cc01cc/p/xihe/cp/event/WorkspaceEventManager.java",
        ),
        "utf8",
    );
    const match = source.match(/HEARTBEAT_INTERVAL_MS\s*=\s*([0-9_]+)L?/);
    if (!match) throw new Error("WorkspaceEventManager.HEARTBEAT_INTERVAL_MS not found");
    return Number(match[1]!.replaceAll("_", ""));
}
import { useWorkspaceEventStatus } from "../composables/useWorkspaceEventStatus";
import WorkspaceStatusBar from "../components/WorkspaceStatusBar.vue";

const WORKSPACE_ID = "55555555-5555-4555-8555-555555555555";
const routeState = vi.hoisted(() => ({ routeName: "workspace-environment" }));

vi.mock("vue-router", () => ({
    createRouter: () => ({
        push: vi.fn<() => Promise<void>>(),
        replace: vi.fn<() => Promise<void>>(),
        beforeEach: vi.fn<() => void>(),
        afterEach: vi.fn<() => void>(),
        isReady: () => Promise.resolve(),
        currentRoute: { value: {} },
    }),
    createWebHistory: () => ({}),
    RouterLink: { template: "<a><slot /></a>" },
    useRoute: () => ({
        name: routeState.routeName,
        path: `/workbench/${WORKSPACE_ID}/environment`,
        params: { workspaceId: WORKSPACE_ID },
        query: {},
    }),
    useRouter: () => ({
        push: vi.fn<(to: string) => Promise<void>>(() => Promise.resolve()),
        resolve: (to: { name?: string; params?: Record<string, string> }) => ({
            href:
                to.name === "workbench-workspace"
                    ? `/workbench/${String(to.params?.workspaceId ?? "")}`
                    : `/workbench/${String(to.params?.workspaceId ?? "")}/${String(to.name)}`,
            name: to.name,
        }),
        getRoutes: () => [],
    }),
}));

beforeAll(() => {
    if (!globalThis.ResizeObserver) {
        globalThis.ResizeObserver = class {
            observe(): void {}
            unobserve(): void {}
            disconnect(): void {}
        };
    }
});

beforeEach(() => {
    vi.useRealTimers();
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
    document.body.innerHTML = "";
});

afterEach(() => {
    vi.clearAllTimers();
    vi.useRealTimers();
    document.body.innerHTML = "";
});

function mountStatusBar() {
    return mount(WorkspaceStatusBar, {
        attachTo: document.body,
        global: {
            plugins: [i18n],
            stubs: { RouterLink: { template: "<a><slot /></a>" } },
        },
    });
}

describe("task-1816 文件事件连接状态机", () => {
    it("首连窗口覆盖 CP 15 s 首心跳，不能在第 5 秒误报断线", () => {
        // 来源：服务端源码中的 HEARTBEAT_INTERVAL_MS。UI 看门狗必须大于该窗口，
        // 否则 HTTP 200 的正常连接会在首心跳前被伪造成断线。
        expect(WORKSPACE_EVENT_HEARTBEAT_INTERVAL_MS).toBe(serverHeartbeatIntervalMs());
        expect(WORKSPACE_EVENT_FIRST_READY_TIMEOUT_MS).toBeGreaterThan(
            serverHeartbeatIntervalMs(),
        );
        expect(WORKSPACE_EVENT_CONNECT_TIMEOUT_MS).toBe(WORKSPACE_EVENT_FIRST_READY_TIMEOUT_MS);
    });

    it("HTTP 已 open（connected）后旧看门狗立即作废，20 s 内不误报", () => {
        vi.useFakeTimers();
        const store = useWorkspaceConnectionStore();
        store.publishConnection({ connected: false, connecting: true, error: null });
        vi.advanceTimersByTime(5_000);
        store.publishConnection({ connected: true, connecting: false, error: null });

        expect(store.connected).toBe(true);
        expect(store.error).toBeNull();
        vi.advanceTimersByTime(WORKSPACE_EVENT_FIRST_READY_TIMEOUT_MS - 5_000);
        expect(store.connected).toBe(true);
        expect(store.error).toBeNull();
        store.reset();
    });

    it("connecting 超过时限 ⇒ error，不能永久停在连接中", () => {
        vi.useFakeTimers();
        const store = useWorkspaceConnectionStore();
        store.publishConnection({ connected: false, connecting: true, error: null });

        vi.advanceTimersByTime(WORKSPACE_EVENT_CONNECT_TIMEOUT_MS - 1);
        expect(store.connecting).toBe(true);
        expect(store.error).toBeNull();

        vi.advanceTimersByTime(1);
        expect(store.connecting).toBe(false);
        expect(store.connected).toBe(false);
        expect(store.error).toBe(WORKSPACE_EVENT_CONNECT_TIMEOUT_CODE);
        store.reset();
    });

    it("connected 抢先完成 ⇒ 取消旧看门狗", () => {
        vi.useFakeTimers();
        const store = useWorkspaceConnectionStore();
        store.publishConnection({ connected: false, connecting: true, error: null });
        vi.advanceTimersByTime(WORKSPACE_EVENT_CONNECT_TIMEOUT_MS - 1);
        store.publishConnection({ connected: true, connecting: false, error: null });

        vi.advanceTimersByTime(WORKSPACE_EVENT_CONNECT_TIMEOUT_MS * 2);
        expect(store.connected).toBe(true);
        expect(store.error).toBeNull();
        store.reset();
    });

    it("底层已报 error ⇒ 保留真实错误（可视态由 error 优先生成）", () => {
        const store = useWorkspaceConnectionStore();
        store.publishConnection({
            connected: false,
            connecting: true,
            error: "WORKSPACE_EVENT_SUBSCRIBERS_LIMIT",
        });
        expect(store.error).toBe("WORKSPACE_EVENT_SUBSCRIBERS_LIMIT");
        store.reset();
    });

    it("旧 connected 快照不能掩盖当前连接错误", () => {
        const store = useWorkspaceConnectionStore();
        store.publishConnection({
            connected: true,
            connecting: false,
            error: "WORKSPACE_EVENT_SUBSCRIBERS_LIMIT",
        });
        const probe = defineComponent({
            setup() {
                const status = useWorkspaceEventStatus();
                return () => h("i", status.state.value);
            },
        });
        const wrapper = mount(probe, { global: { plugins: [i18n] } });
        expect(wrapper.text()).toBe("error");
        wrapper.unmount();
        store.reset();
    });

    it("底层错误消息为空 ⇒ 归一化为稳定失败码，不能被当成无错误", () => {
        const store = useWorkspaceConnectionStore();
        store.publishConnection({
            connected: false,
            connecting: true,
            error: "",
        });
        expect(store.error).toBe(WORKSPACE_EVENT_CONNECT_FAILED_CODE);
        store.reset();
    });

    it("requestRetry ⇒ 清错、重新进入 connecting，并调用页面登记的 owner", () => {
        vi.useFakeTimers();
        const store = useWorkspaceConnectionStore();
        const retry = vi.fn<() => void>();
        store.registerRetry(retry);
        store.publishConnection({ connected: false, connecting: false, error: "SSE_FAILED" });

        store.requestRetry();
        expect(retry).toHaveBeenCalledOnce();
        expect(store.connecting).toBe(true);
        expect(store.error).toBeNull();

        vi.advanceTimersByTime(WORKSPACE_EVENT_CONNECT_TIMEOUT_MS);
        expect(store.error).toBe(WORKSPACE_EVENT_CONNECT_TIMEOUT_CODE);
        store.reset();
    });

    it("composable 将非空 error 派生为 error 态，而不是未连接态", () => {
        const pinia = createPinia();
        setActivePinia(pinia);
        const store = useWorkspaceConnectionStore();
        store.publishConnection({
            connected: false,
            connecting: true,
            error: WORKSPACE_EVENT_CONNECT_TIMEOUT_CODE,
        });
        const snapshot = { state: "", label: "" };
        const Probe = defineComponent({
            setup() {
                const status = useWorkspaceEventStatus();
                return () => {
                    snapshot.state = status.state.value;
                    snapshot.label = status.label.value;
                    return h("i");
                };
            },
        });
        mount(Probe, { global: { plugins: [pinia, i18n] } });

        expect(snapshot.state).toBe("error");
        expect(snapshot.label).toBe(i18n.global.t("workspace.eventsDisconnected"));
        store.reset();
    });

    it("状态栏 error 态给出重试与技术详情", async () => {
        localStorage.setItem("xihe-token", "test-token");
        localStorage.setItem("xihe-user", JSON.stringify({ id: "u1" }));
        const store = useWorkspaceConnectionStore();
        const retry = vi.fn<() => void>();
        store.registerRetry(retry);
        const wrapper = mountStatusBar();
        store.publishConnection({
            connected: false,
            connecting: false,
            error: WORKSPACE_EVENT_CONNECT_TIMEOUT_CODE,
        });
        await flushPromises();

        const status = wrapper.get('[data-testid="workspace-status-connection"]');
        expect(status.attributes("data-connection-state")).toBe("error");
        expect(status.attributes("data-connection-error")).toBe(
            WORKSPACE_EVENT_CONNECT_TIMEOUT_CODE,
        );
        await wrapper.get('[data-testid="workspace-status-connection-retry"]').trigger("click");
        expect(retry).toHaveBeenCalledOnce();
        expect(store.connecting).toBe(true);

        store.publishConnection({
            connected: false,
            connecting: false,
            error: WORKSPACE_EVENT_CONNECT_TIMEOUT_CODE,
        });
        await flushPromises();
        await wrapper.get('[data-testid="workspace-status-connection-details"]').trigger("click");
        await flushPromises();
        await nextTick();
        const code = document.body.querySelector(
            '[data-testid="workspace-status-connection-error-code"]',
        );
        expect(code?.textContent).toContain(WORKSPACE_EVENT_CONNECT_TIMEOUT_CODE);
        wrapper.unmount();
        store.reset();
    });
});
