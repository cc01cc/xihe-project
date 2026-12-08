import { flushPromises, mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import { defineComponent, h } from "vue";
import { createPinia, getActivePinia, setActivePinia } from "pinia";
import { useWorkspaceConnectionStore } from "../../../stores/workspaceConnection";
import {
    __resetSseSubscriberLimitForTests,
    reportSseSubscriberLimit,
    useSseSubscriberLimit,
} from "../composables/sseSubscriberLimit";
import { chatTransport } from "@/services/chatTransport";
import {
    PLUGIN_BINDING_EVENT_KIND,
    __resetWorkspaceSseHubsForTests,
    __setWorkspaceSseReleaseGraceMsForTests,
    useWorkspaceSSE,
    type WorkspaceSSEOptions,
} from "../composables/useWorkspaceSSE";
import type { SharedLeaderDeps } from "../../../../composables/useSharedEventLeader";

vi.mock("@/services/chatTransport", () => ({
    chatTransport: {
        sendMessages: vi.fn<typeof chatTransport.sendMessages>().mockResolvedValue(undefined),
        stop: vi.fn<typeof chatTransport.stop>(),
    },
}));

/**
 * 测试用的"立刻授权"锁：PLAN-0676 之后上游连接只在 leader 上建立，所以单页测试必须让
 * 选举成功，否则 `sendMessages` 永远不会被调用。`channelFactory: () => null` 让这一页直接
 * 成为唯一 leader（无 peer 通道），`storage: null` 避免碰真实 localStorage。
 */
function leaderDeps(): SharedLeaderDeps {
    return {
        locks: {
            request: (
                _name: string,
                _options: { mode: "exclusive" },
                callback: () => Promise<void>,
            ) => callback().then(() => undefined),
        },
        storage: null,
        channelFactory: () => null,
    };
}

function options(extra: Partial<WorkspaceSSEOptions> = {}): WorkspaceSSEOptions {
    return { leaderDeps: leaderDeps(), ...extra };
}

function mountSseProbe(workspaceId: string, extra: Partial<WorkspaceSSEOptions> = {}) {
    let sse!: ReturnType<typeof useWorkspaceSSE>;
    const Probe = defineComponent({
        setup() {
            sse = useWorkspaceSSE(workspaceId, options(extra));
            return () => h("div");
        },
    });
    const wrapper = mount(Probe, {
        global: { plugins: getActivePinia() ? [getActivePinia()!] : [] },
    });
    return {
        wrapper,
        get sse() {
            return sse;
        },
    };
}

describe("useWorkspaceSSE", () => {
    beforeEach(() => {
        vi.clearAllMocks();
        __setWorkspaceSseReleaseGraceMsForTests(0);
        __resetSseSubscriberLimitForTests();
        __resetWorkspaceSseHubsForTests();
        setActivePinia(createPinia());
    });

    it("BL-335: reconnecting one workspace must not clear another channel's subscriber limit", async () => {
        // 模拟"另一个工作区通道"已撞上订阅上限；同一 code 由壳级横幅聚合展示。
        reportSseSubscriberLimit("WORKSPACE_EVENT_SUBSCRIBERS_LIMIT", "workspace:ws-2");
        reportSseSubscriberLimit("WORKSPACE_EVENT_SUBSCRIBERS_LIMIT", "workspace:ws-1");
        useWorkspaceSSE("ws-1", options());
        await flushPromises();
        const sent = vi.mocked(chatTransport.sendMessages).mock.calls[0]![1];
        await sent.onopen?.({ ok: true } as unknown as Response);

        // 本通道 open 成功只能清掉它自己的上限，别的通道仍应继续显示横幅。
        expect(useSseSubscriberLimit("workspace:ws-2").isActive.value).toBe(true);
        expect(useSseSubscriberLimit("workspace:ws-1").isActive.value).toBe(false);
        expect(useSseSubscriberLimit().isActive.value).toBe(true);
    });

    it("subscribes with an isolated workspace key and forwards valid events", async () => {
        const onEvent = vi.fn<NonNullable<WorkspaceSSEOptions["onEvent"]>>();
        useWorkspaceSSE("ws-1", options({ onEvent }));
        await flushPromises();

        expect(chatTransport.sendMessages).toHaveBeenCalledWith(
            "workspace:ws-1",
            expect.objectContaining({
                url: "/api/v1/workspaces/ws-1/events",
            }),
        );
        const sent = vi.mocked(chatTransport.sendMessages).mock.calls[0]![1];
        await sent.onmessage?.({
            id: "1",
            event: "file_changed",
            data: JSON.stringify({
                workspaceId: "ws-1",
                sequence: 1,
                kind: "file_changed",
                path: "src/main.ts",
                changeType: "modified",
                source: "runtime",
            }),
        });

        expect(onEvent).toHaveBeenCalledWith(
            expect.objectContaining({
                sequence: 1,
                path: "src/main.ts",
            }),
        );
    });

    it("requests a snapshot when a local sequence gap is observed", async () => {
        const onEvent = vi.fn<NonNullable<WorkspaceSSEOptions["onEvent"]>>();
        useWorkspaceSSE("ws-1", options({ onEvent }));
        await flushPromises();
        const sent = vi.mocked(chatTransport.sendMessages).mock.calls[0]![1];
        const event = (sequence: number) =>
            sent.onmessage?.({
                id: String(sequence),
                event: "file_changed",
                data: JSON.stringify({
                    workspaceId: "ws-1",
                    sequence,
                    kind: "file_changed",
                    path: "src/main.ts",
                    changeType: "modified",
                    source: "runtime",
                }),
            });

        await event(1);
        await event(3);

        expect(onEvent).toHaveBeenCalledWith(
            expect.objectContaining({
                kind: "snapshot_required",
                source: "ui-sequence-gap",
            }),
        );
    });

    it("treats the server's snapshot_required as a full refresh, not a normal append", async () => {
        const onEvent = vi.fn<NonNullable<WorkspaceSSEOptions["onEvent"]>>();
        useWorkspaceSSE("ws-1", options({ onEvent }));
        await flushPromises();
        const sent = vi.mocked(chatTransport.sendMessages).mock.calls[0]![1];

        await sent.onmessage?.({
            id: "7",
            event: "snapshot_required",
            data: JSON.stringify({
                workspaceId: "ws-1",
                sequence: 7,
                kind: "snapshot_required",
                source: "control-plane",
                reason: "sequence_gap",
            }),
        });

        // 原样转发给上层：`stores/workspace.ts` 与 `stores/scheduledTasks.ts` 对
        // `kind === "snapshot_required"` 的消费就是"拉全量"，绝不能当普通增量吞掉。
        expect(onEvent).toHaveBeenCalledWith(
            expect.objectContaining({ kind: "snapshot_required", sequence: 7 }),
        );
    });

    /**
     * PLAN-0691 T1.6-C1：`plugin_binding` 必须被 normalize 收下（否则事件在 `api.ts` 的
     * 白名单处就被丢弃，症状与 CP 侧漏白名单一样：数据变了、界面不刷新），并推进
     * `pluginBindingRevision` 这个单调事实源。
     */
    it("forwards plugin_binding and records its sequence as the plugin revision", async () => {
        const onEvent = vi.fn<NonNullable<WorkspaceSSEOptions["onEvent"]>>();
        const sse = useWorkspaceSSE("ws-1", options({ onEvent }));
        await flushPromises();
        const sent = vi.mocked(chatTransport.sendMessages).mock.calls[0]![1];

        expect(sse.pluginBindingRevision.value).toBeNull();

        await sent.onmessage?.({
            id: "1",
            event: PLUGIN_BINDING_EVENT_KIND,
            data: JSON.stringify({
                workspaceId: "ws-1",
                sequence: 1,
                kind: PLUGIN_BINDING_EVENT_KIND,
                source: "control-plane",
            }),
        });

        // 跨 lane 契约：字面量就是 `plugin_binding`（CP 侧有对称的钉死断言），改名即红。
        expect(PLUGIN_BINDING_EVENT_KIND).toBe("plugin_binding");
        expect(sse.pluginBindingRevision.value).toBe(1);
        expect(onEvent).toHaveBeenCalledWith(
            expect.objectContaining({ kind: "plugin_binding", sequence: 1 }),
        );
    });

    it("drops a look-alike plugin kind instead of treating the whitelist as a wildcard", async () => {
        const onEvent = vi.fn<NonNullable<WorkspaceSSEOptions["onEvent"]>>();
        const sse = useWorkspaceSSE("ws-1", options({ onEvent }));
        await flushPromises();
        const sent = vi.mocked(chatTransport.sendMessages).mock.calls[0]![1];

        await sent.onmessage?.({
            id: "1",
            event: "plugin_bindings",
            data: JSON.stringify({
                workspaceId: "ws-1",
                sequence: 1,
                kind: "plugin_bindings",
                source: "control-plane",
            }),
        });

        expect(onEvent).not.toHaveBeenCalled();
        expect(sse.pluginBindingRevision.value).toBeNull();
    });

    it("two tabs of the same workspace open exactly one upstream connection", async () => {
        const storage = (() => {
            const entries = new Map<string, string>();
            return {
                getItem: (key: string) => entries.get(key) ?? null,
                setItem: (key: string, value: string) => void entries.set(key, value),
                removeItem: (key: string) => void entries.delete(key),
            };
        })();
        const channelBus: { handler?: (event: { data: unknown }) => void } = {};
        const deps: SharedLeaderDeps = {
            // 强制 storage 选举路径：T2 的判据是"多标签页共享一条连接"，与 locks 无关。
            locks: null,
            storage,
            channelFactory: () => ({
                onmessage: null,
                postMessage: () => undefined,
                close: () => undefined,
            }),
            delay: () => Promise.resolve(),
        };
        void channelBus;

        const first = useWorkspaceSSE("ws-2", { leaderDeps: deps });
        const second = useWorkspaceSSE("ws-2", { leaderDeps: deps });
        await flushPromises();
        await flushPromises();

        const leaders = [first.role.value, second.role.value].filter(
            (role) => role === "storage-leader",
        );
        expect(leaders).toHaveLength(1);
        expect(vi.mocked(chatTransport.sendMessages)).toHaveBeenCalledTimes(1);
    });

    it("does not send the optional client tag header unless asked", async () => {
        useWorkspaceSSE("ws-3", options());
        await flushPromises();
        const withoutTag = vi.mocked(chatTransport.sendMessages).mock.calls[0]![1];
        expect(withoutTag.headers).not.toHaveProperty("X-Workspace-SSE-Client");

        vi.clearAllMocks();
        useWorkspaceSSE("ws-4", options({ clientTag: "cli" }));
        await flushPromises();
        const withTag = vi.mocked(chatTransport.sendMessages).mock.calls[0]![1];
        expect(withTag.headers).toMatchObject({ "X-Workspace-SSE-Client": "cli" });
    });

    it("keeps one upstream while same-workspace pages overlap, then aborts on last unmount", async () => {
        const first = mountSseProbe("ws-shared");
        const second = mountSseProbe("ws-shared");
        await flushPromises();
        await flushPromises();

        expect(chatTransport.sendMessages).toHaveBeenCalledTimes(1);
        expect(useWorkspaceConnectionStore().subscribed).toBe(true);
        expect(chatTransport.sendMessages).toHaveBeenCalledWith(
            "workspace:ws-shared",
            expect.objectContaining({ url: "/api/v1/workspaces/ws-shared/events" }),
        );

        first.wrapper.unmount();
        await flushPromises();
        expect(chatTransport.stop).not.toHaveBeenCalled();

        second.wrapper.unmount();
        await flushPromises();
        expect(chatTransport.stop).toHaveBeenCalledWith("workspace:ws-shared");
        expect(useWorkspaceConnectionStore().subscribed).toBe(false);
    });

    it("stops the old upstream during grace and drops its late events after the next page starts", async () => {
        __setWorkspaceSseReleaseGraceMsForTests(20_000);
        const onEvent = vi.fn<NonNullable<WorkspaceSSEOptions["onEvent"]>>();
        const first = mountSseProbe("ws-grace", { onEvent });
        await flushPromises();
        await flushPromises();
        expect(chatTransport.sendMessages).toHaveBeenCalledTimes(1);
        const oldStream = vi.mocked(chatTransport.sendMessages).mock.calls[0]![1];

        first.wrapper.unmount();
        await flushPromises();
        expect(chatTransport.stop).toHaveBeenCalledWith("workspace:ws-grace");

        const second = mountSseProbe("ws-grace", { onEvent });
        await flushPromises();
        await flushPromises();
        expect(chatTransport.sendMessages).toHaveBeenCalledTimes(2);

        // 真实定时器下让旧连接有充分机会迟到；generation 闸门必须把它挡在 hub 之外。
        await oldStream.onmessage?.({
            id: "late-1",
            event: "file_changed",
            data: JSON.stringify({
                workspaceId: "ws-grace",
                sequence: 1,
                kind: "file_changed",
                path: "late.ts",
                changeType: "modified",
                source: "runtime",
            }),
        });
        await new Promise((resolve) => setTimeout(resolve, 25));
        expect(onEvent).not.toHaveBeenCalled();
        expect(chatTransport.sendMessages).toHaveBeenCalledTimes(2);

        second.wrapper.unmount();
        await flushPromises();
        expect(chatTransport.stop).toHaveBeenCalledTimes(2);
    });

    it("reuses the same-workspace hub for an immediate handoff with a fresh upstream", async () => {
        const first = mountSseProbe("ws-handoff");
        await flushPromises();

        first.wrapper.unmount();
        const second = mountSseProbe("ws-handoff");
        await flushPromises();
        await flushPromises();

        expect(chatTransport.sendMessages).toHaveBeenCalledTimes(2);
        expect(chatTransport.stop).toHaveBeenCalledWith("workspace:ws-handoff");

        second.wrapper.unmount();
        await flushPromises();
        expect(chatTransport.stop).toHaveBeenCalledTimes(2);
    });

    it("aborts the outgoing workspace immediately when the route moves to another workspace", async () => {
        const first = mountSseProbe("ws-route-a");
        await flushPromises();
        const second = mountSseProbe("ws-route-b");
        await flushPromises();

        expect(chatTransport.sendMessages).toHaveBeenCalledWith(
            "workspace:ws-route-a",
            expect.anything(),
        );
        expect(chatTransport.sendMessages).toHaveBeenCalledWith(
            "workspace:ws-route-b",
            expect.anything(),
        );

        first.wrapper.unmount();
        await flushPromises();
        expect(chatTransport.stop).toHaveBeenCalledWith("workspace:ws-route-a");
        expect(chatTransport.stop).not.toHaveBeenCalledWith("workspace:ws-route-b");

        second.wrapper.unmount();
        await flushPromises();
    });

    it("does not open an upstream when a pending leader grant lands after unmount", async () => {
        let grant!: () => Promise<void>;
        const pendingLocks: SharedLeaderDeps["locks"] = {
            request: (
                _name: string,
                _options: { mode: "exclusive" },
                callback: () => Promise<void>,
            ) => {
                grant = callback;
                return new Promise(() => undefined);
            },
        };
        const probe = mountSseProbe("ws-late-grant", {
            leaderDeps: {
                ...leaderDeps(),
                locks: pendingLocks,
            },
        });
        await flushPromises();
        probe.wrapper.unmount();
        await flushPromises();

        void grant();
        await flushPromises();

        expect(chatTransport.sendMessages).not.toHaveBeenCalled();
    });

    it("clears the workspace limit state when the last subscriber leaves", async () => {
        reportSseSubscriberLimit("WORKSPACE_EVENT_SUBSCRIBERS_LIMIT", "workspace:ws-leaving");
        const probe = mountSseProbe("ws-leaving");
        await flushPromises();
        probe.wrapper.unmount();
        await flushPromises();

        expect(useSseSubscriberLimit("workspace:ws-leaving").isActive.value).toBe(false);
    });
});
