import { beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import type { Pinia } from "pinia";
import { createPinia, setActivePinia } from "pinia";
import { defineComponent, h, onMounted, onUnmounted } from "vue";
import { createMemoryHistory, createRouter, RouterView } from "vue-router";
import { i18n } from "../../i18n";
import { api } from "../../composables/api";
import type * as apiModule from "../../composables/api";
import {
    __resetSseSubscriberLimitForTests,
    reportSseSubscriberLimit,
    useSseSubscriberLimit,
    workspaceSseChannel,
} from "../../features/workspace/composables/sseSubscriberLimit";
import { useAuthStore } from "../../stores/auth";
import { useSessionParticipantsStore } from "../../features/workspace/stores/sessionParticipants";
import { useWorkspaceConnectionStore } from "../../stores/workspaceConnection";
import type {
    SessionParticipantCapabilities,
    SessionParticipantListResponse,
} from "../../types/participant";
import type { UserQuestionListResponse } from "../../types/userQuestion";
import AppLayout from "../AppLayout.vue";
import ChatRunStatusBanners from "../../features/workspace/chat/components/ChatRunStatusBanners.vue";
import { useSecurityNotices } from "../../features/notifications/useSecurityNotices";

/**
 * PLAN-0660 T5.6 —— user-channel 的**生产接线点**（`AppLayout.vue`）行为证据。
 *
 * 这组用例存在的理由：hook 与 store action 各自早有单测，但"生产 caller = 0"正是 T5.6 要修的病。
 * 所以这里不测 hook 的内部逻辑（`useUserChannelSSE.spec.ts` 已覆盖），只测三件**接线**事实：
 * 1. 登录后的壳挂载时真的发出 `GET /api/v1/user-events`（带 Bearer，不是匿名轮询）；
 * 2. 帧真的流进 `sessionParticipants.onUserChannelHint`（能驱动名单重读，不是接了但丢在半路）；
 * 3. 壳卸载时连接真的被 abort（挂载/卸载成对，不留重连循环）。
 */

vi.mock("../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            getPendingApprovals: vi.fn<typeof apiModule.api.getPendingApprovals>(),
            getWorkspace: vi.fn<typeof apiModule.api.getWorkspace>(),
            getSessionParticipants: vi.fn<() => Promise<SessionParticipantListResponse>>(),
            listUserQuestions: vi.fn<() => Promise<UserQuestionListResponse>>(),
        },
    };
});

const getParticipants = vi.mocked(api.getSessionParticipants);
const listQuestions = vi.mocked(api.listUserQuestions);

const CAPS: SessionParticipantCapabilities = {
    view: true,
    manage: false,
    mention: false,
    speakAs: false,
};

const routeLifecycle = { mounts: 0, unmounts: 0 };

function createRouteProbe(name: string) {
    return defineComponent({
        name,
        setup() {
            onMounted(() => {
                routeLifecycle.mounts += 1;
            });
            onUnmounted(() => {
                routeLifecycle.unmounts += 1;
            });
            return () => h("div", { "data-testid": "route-view" });
        },
    });
}

function createTestRouter(withRouteProbes = false) {
    const page = (name: string) =>
        withRouteProbes ? createRouteProbe(name) : { template: '<div data-testid="route-view" />' };
    return createRouter({
        history: createMemoryHistory(),
        routes: [
            {
                path: "/workbench/:workspaceId/session/:sessionId",
                component: page("SessionRoute"),
            },
            { path: "/workspace", component: page("WorkspacePickerRoute") },
            {
                path: "/workbench/:workspaceId",
                component: page("WorkspaceOverviewRoute"),
            },
            {
                path: "/workbench/:workspaceId/tasks",
                component: page("WorkspaceTasksRoute"),
            },
            {
                path: "/workbench/:workspaceId/decisions",
                component: page("WorkspaceDecisionsRoute"),
            },
            {
                path: "/workbench/:workspaceId/members",
                component: page("WorkspaceMembersRoute"),
            },
            {
                path: "/workbench/:workspaceId/resources",
                component: page("WorkspaceResourcesRoute"),
            },
            {
                path: "/workbench/:workspaceId/scheduled-tasks",
                component: page("WorkspaceScheduledTasksRoute"),
            },
            {
                path: "/workbench/:workspaceId/environment",
                component: page("WorkspaceEnvironmentRoute"),
            },
            {
                path: "/workbench/:workspaceId/settings",
                component: page("WorkspaceSettingsRoute"),
            },
        ],
    });
}

interface SseFetchHarness {
    /** 每次 fetch 的 url/header/signal —— 用来断言"真的订阅了、真的用 Bearer、真的 abort 了"。 */
    requests: Array<{
        url: string;
        headers: Record<string, string>;
        signal: AbortSignal | null;
    }>;
    /** 推一帧（`text/event-stream` 原文）进连接。 */
    push: (chunk: string) => void;
}

/**
 * 用一条**手动驱动**的 `ReadableStream` 冒充 SSE 响应：推送时机由用例控制，不靠 sleep。
 */
function installSseFetch(): SseFetchHarness {
    const encoder = new TextEncoder();
    const requests: SseFetchHarness["requests"] = [];
    let streamController: ReadableStreamDefaultController<Uint8Array> | null = null;
    const body = new ReadableStream<Uint8Array>({
        start(controller) {
            streamController = controller;
        },
    });
    vi.stubGlobal(
        "fetch",
        vi.fn<typeof fetch>(async (input, init) => {
            if (String(input) !== "/api/v1/user-events") {
                return new Response("{}", {
                    status: 200,
                    headers: { "content-type": "application/json" },
                });
            }
            requests.push({
                url: String(input),
                headers: { ...((init?.headers as Record<string, string> | undefined) ?? {}) },
                signal: init?.signal ?? null,
            });
            return new Response(body, {
                status: 200,
                headers: { "Content-Type": "text/event-stream" },
            });
        }),
    );
    return {
        requests,
        push(chunk: string) {
            streamController?.enqueue(encoder.encode(chunk));
        },
    };
}

function installSseFetchFirstLimitThenOpen(): SseFetchHarness {
    const encoder = new TextEncoder();
    const requests: SseFetchHarness["requests"] = [];
    let streamController: ReadableStreamDefaultController<Uint8Array> | null = null;
    let calls = 0;
    vi.stubGlobal(
        "fetch",
        vi.fn<typeof fetch>(async (input, init) => {
            if (String(input) !== "/api/v1/user-events") {
                return new Response("{}", {
                    status: 200,
                    headers: { "content-type": "application/json" },
                });
            }
            calls += 1;
            requests.push({
                url: String(input),
                headers: { ...((init?.headers as Record<string, string> | undefined) ?? {}) },
                signal: init?.signal ?? null,
            });
            if (calls === 1) {
                return new Response(
                    JSON.stringify({ code: "USER_CHANNEL_FULL", detail: "too many tabs" }),
                    {
                        status: 429,
                        headers: { "content-type": "application/problem+json" },
                    },
                );
            }
            const body = new ReadableStream<Uint8Array>({
                start(controller) {
                    streamController = controller;
                },
            });
            return new Response(body, {
                status: 200,
                headers: { "Content-Type": "text/event-stream" },
            });
        }),
    );
    return {
        requests,
        push(chunk: string) {
            streamController?.enqueue(encoder.encode(chunk));
        },
    };
}

/** 每次握手都返回一条独立流，并在 `connected` 帧后立即结束 —— 用来驱动真实重连路径。 */
function installSseFetchHandshakeThenClose(): SseFetchHarness {
    const encoder = new TextEncoder();
    const requests: SseFetchHarness["requests"] = [];
    vi.stubGlobal(
        "fetch",
        vi.fn<typeof fetch>(async (input, init) => {
            if (String(input) !== "/api/v1/user-events") {
                return new Response("{}", {
                    status: 200,
                    headers: { "content-type": "application/json" },
                });
            }
            requests.push({
                url: String(input),
                headers: { ...((init?.headers as Record<string, string> | undefined) ?? {}) },
                signal: init?.signal ?? null,
            });
            return new Response(
                new ReadableStream<Uint8Array>({
                    start(controller) {
                        controller.enqueue(
                            encoder.encode('event: connected\ndata: {"serverTime":"t"}\n\n'),
                        );
                        controller.close();
                    },
                }),
                { status: 200, headers: { "Content-Type": "text/event-stream" } },
            );
        }),
    );
    return { requests, push: () => undefined };
}

let pinia: Pinia;

async function mountLayout(options: { withRouteProbes?: boolean } = {}) {
    const router = createTestRouter(options.withRouteProbes);
    await router.push("/workbench/workspace-1/session/current");
    await router.isReady();
    const wrapper = mount(AppLayout, {
        global: {
            plugins: [router, i18n, pinia],
            stubs: {
                Sidebar: { template: '<aside data-testid="sidebar-stub" />' },
                WorkspaceTabBar: { template: '<div data-testid="workspace-tab-bar-stub" />' },
                "router-view": options.withRouteProbes
                    ? RouterView
                    : { template: '<div data-testid="route-view" />' },
            },
        },
    });
    await flushPromises();
    return { wrapper, router };
}

beforeEach(async () => {
    pinia = createPinia();
    setActivePinia(pinia);
    localStorage.clear();
    vi.unstubAllGlobals();
    vi.clearAllMocks();
    routeLifecycle.mounts = 0;
    routeLifecycle.unmounts = 0;
    __resetSseSubscriberLimitForTests();
    const { writeTabWorkspaceId } = await import("../../lib/workspaceContext");
    writeTabWorkspaceId("workspace-1");
    vi.mocked(api.getPendingApprovals).mockResolvedValue([]);
    vi.mocked(api.getWorkspace).mockResolvedValue({ id: "workspace-1", name: "Workspace" });
    getParticipants.mockResolvedValue({ participants: [], capabilities: CAPS });
    listQuestions.mockResolvedValue({ items: [], pendingCount: 0 });
    useAuthStore().$patch({
        token: "token-1",
        user: { id: "user-1", email: "test@xihe.local" },
        workspace: { id: "workspace-1", name: "Workspace" },
    });
});

describe("AppLayout user-channel subscription (PLAN-0660 T5.6)", () => {
    it("opens the user channel with the Bearer token once the shell mounts", async () => {
        const harness = installSseFetch();

        const { wrapper } = await mountLayout();

        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));
        const request = harness.requests[0]!;
        expect(request.url).toBe("/api/v1/user-events");
        expect(request.headers.Authorization).toBe("Bearer token-1");
        expect(request.headers.Accept).toBe("text/event-stream");

        wrapper.unmount();
    });

    it("feeds a participant_notified frame into the participants store (hint ⇒ one roster reload)", async () => {
        const store = useSessionParticipantsStore();
        await store.load("session-1");
        expect(getParticipants).toHaveBeenCalledTimes(1);

        const harness = installSseFetch();
        const { wrapper } = await mountLayout();
        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));

        harness.push(
            'event: connected\ndata: {"serverTime":"2026-11-05T00:00:00Z"}\n\n' +
                'event: participant_notified\ndata: {"sessionId":"session-1","participantId":"p-1"}\n\n',
        );

        // 合并窗口（既有 300ms）之后应恰好重读一次名单 —— 走的是真 store action，不是桩。
        await vi.waitFor(() => expect(getParticipants).toHaveBeenCalledTimes(2));
        wrapper.unmount();
    });

    it("refetches the question projection on every handshake (T5.18: no replay, so reconnect ⇒ reload)", async () => {
        const harness = installSseFetch();
        const { wrapper } = await mountLayout();
        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));

        // 通道不 replay：握手本身（首连与重连同一条路径）就是"现在把投影对齐"的信号。
        harness.push('event: connected\ndata: {"serverTime":"t"}\n\n');
        await vi.waitFor(() => expect(listQuestions).toHaveBeenCalledTimes(1));

        wrapper.unmount();
    });

    it("feeds a user_question frame into the questions store (hint ⇒ one projection refetch)", async () => {
        const harness = installSseFetch();
        const { wrapper } = await mountLayout();
        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));

        harness.push('event: connected\ndata: {"serverTime":"t"}\n\n');
        await vi.waitFor(() => expect(listQuestions).toHaveBeenCalledTimes(1));

        harness.push(
            'event: user_question\ndata: {"questionId":"q-1","sessionId":"s-1","state":"pending"}\n\n',
        );

        // T5.19：hint 只标脏，投影在 300ms 合并窗后**整体重拉**（不是本地追加条目）。
        await vi.waitFor(() => expect(listQuestions).toHaveBeenCalledTimes(2));
        expect(listQuestions).toHaveBeenLastCalledWith({ state: "pending" });

        wrapper.unmount();
    });

    it("feeds a security_notice_created frame into the security notices read model", async () => {
        const harness = installSseFetch();
        const { wrapper } = await mountLayout();
        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));

        harness.push('event: connected\ndata: {"serverTime":"t"}\n\n');
        await flushPromises();

        harness.push('event: security_notice_created\ndata: {"notificationId":"n-1"}\n\n');

        // 读模型在 300ms 合并窗后整体重拉收件箱；hint 不带正文，也不本地追加行。
        await vi.waitFor(() =>
            expect(
                vi
                    .mocked(fetch)
                    .mock.calls.some(([input]) =>
                        String(input).includes("/user-notifications/security-access"),
                    ),
            ).toBe(true),
        );
        expect(useSecurityNotices().items.value).toBeNull();

        wrapper.unmount();
    });

    it("reloads the security inbox on reconnect even after the first handshake loaded it", async () => {
        const harness = installSseFetchHandshakeThenClose();
        const security = useSecurityNotices();
        const { wrapper } = await mountLayout();
        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));

        // 首连：inbox 已经拿到一份空列表；`ensureLoaded` 在此时会短路，而通道不 replay，
        // 断线期间新建的通知只能靠重连后的 reload 补上。
        await vi.waitFor(() =>
            expect(
                vi
                    .mocked(fetch)
                    .mock.calls.filter(([input]) =>
                        String(input).includes("/user-notifications/security-access"),
                    ).length,
            ).toBe(1),
        );
        // 测试替身对收件箱返回的是 `{}`（不是合法信封），读模型按严格信封保持未加载；
        // 这里只关心「首连确实拉过一次」，重连后必须再拉一次。
        expect(security.items.value).toBeNull();

        await vi.waitFor(() => expect(harness.requests.length).toBeGreaterThanOrEqual(2), {
            timeout: 5_000,
        });
        await vi.waitFor(
            () =>
                expect(
                    vi
                        .mocked(fetch)
                        .mock.calls.filter(([input]) =>
                            String(input).includes("/user-notifications/security-access"),
                        ).length,
                ).toBe(2),
            { timeout: 5_000 },
        );

        wrapper.unmount();
    });

    it("aborts the stream when the shell unmounts (mount/unmount stay paired)", async () => {
        const harness = installSseFetch();
        const { wrapper } = await mountLayout();
        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));

        wrapper.unmount();

        expect(harness.requests[0].signal).not.toBeNull();
        expect(harness.requests[0].signal?.aborted).toBe(true);
    });

    it("does not open the channel without a token", async () => {
        const harness = installSseFetch();
        useAuthStore().$patch({ token: null });

        const { wrapper } = await mountLayout();
        await flushPromises();

        expect(harness.requests).toHaveLength(0);
        wrapper.unmount();
    });

    it("keeps the single user-channel stream across route changes", async () => {
        const harness = installSseFetch();
        const { wrapper, router } = await mountLayout();
        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));

        await router.push("/workspace");
        await flushPromises();

        expect(router.currentRoute.value.path).toBe("/workspace");
        expect(harness.requests).toHaveLength(1);
        wrapper.unmount();
    });

    it("keeps one upstream across ten distinct workspace route changes", async () => {
        const harness = installSseFetch();
        const { wrapper, router } = await mountLayout();
        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));

        const paths = [
            "/workbench/workspace-1",
            "/workbench/workspace-1/tasks",
            "/workbench/workspace-1/decisions",
            "/workbench/workspace-1/members",
            "/workbench/workspace-1/resources",
            "/workbench/workspace-1/scheduled-tasks",
            "/workbench/workspace-1/environment",
            "/workbench/workspace-1/settings",
            "/workspace",
            "/workbench/workspace-1/session/current",
            "/workbench/workspace-1",
        ];
        for (const path of paths) {
            await router.push(path);
            await flushPromises();
        }

        expect(harness.requests).toHaveLength(1);
        wrapper.unmount();
    });

    it("keeps the user connection in the shell while route views remount", async () => {
        const harness = installSseFetch();
        const { wrapper, router } = await mountLayout({ withRouteProbes: true });
        await vi.waitFor(() => expect(routeLifecycle.mounts).toBe(1));
        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));

        await router.push("/workbench/workspace-1");
        await vi.waitFor(() => {
            expect(routeLifecycle.mounts).toBe(2);
            expect(routeLifecycle.unmounts).toBe(1);
        });
        await router.push("/workbench/workspace-1/tasks");
        await vi.waitFor(() => {
            expect(routeLifecycle.mounts).toBe(3);
            expect(routeLifecycle.unmounts).toBe(2);
        });

        expect(harness.requests).toHaveLength(1);
        expect(harness.requests[0]?.signal?.aborted).toBe(false);
        wrapper.unmount();
        expect(harness.requests[0]?.signal?.aborted).toBe(true);
    });

    it("retries only the user channel for USER_CHANNEL_FULL", async () => {
        const harness = installSseFetchFirstLimitThenOpen();
        const workspaceConnection = useWorkspaceConnectionStore();
        const workspaceRetry = vi.fn<() => void>();
        workspaceConnection.$patch({
            subscribed: true,
            connected: true,
            connecting: false,
            error: null,
        });
        workspaceConnection.registerRetry(workspaceRetry);
        const requestWorkspaceRetry = vi.spyOn(workspaceConnection, "requestRetry");
        const { wrapper } = await mountLayout();
        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));

        await vi.waitFor(() =>
            expect(useSseSubscriberLimit("user-channel").isActive.value).toBe(true),
        );
        expect(wrapper.get('[data-channel="user"]').text()).toContain("8");
        await wrapper.get('[data-testid="sse-notice-retry"]').trigger("click");

        await vi.waitFor(() => expect(harness.requests).toHaveLength(2));
        expect(useSseSubscriberLimit("user-channel").isActive.value).toBe(false);
        expect(requestWorkspaceRetry).not.toHaveBeenCalled();
        expect(workspaceRetry).not.toHaveBeenCalled();
        await flushPromises();
        expect(harness.requests).toHaveLength(2);
        wrapper.unmount();
    });

    it("retries only the active workspace channel for a workspace subscriber limit", async () => {
        const harness = installSseFetch();
        const { wrapper } = await mountLayout();
        await vi.waitFor(() => expect(harness.requests).toHaveLength(1));

        const workspaceConnection = useWorkspaceConnectionStore();
        const workspaceRetry = vi.fn<() => void>();
        workspaceConnection.registerRetry(workspaceRetry);
        workspaceConnection.$patch({
            subscribed: true,
            connected: false,
            connecting: false,
            error: "WORKSPACE_EVENT_SUBSCRIBERS_LIMIT",
        });
        const requestWorkspaceRetry = vi.spyOn(workspaceConnection, "requestRetry");
        const workspaceChannel = workspaceSseChannel("workspace-1");
        reportSseSubscriberLimit("WORKSPACE_EVENT_SUBSCRIBERS_LIMIT", workspaceChannel);
        await vi.waitFor(() =>
            expect(useSseSubscriberLimit(workspaceChannel).isActive.value).toBe(true),
        );

        expect(wrapper.get('[data-channel="workspace"]').text()).toContain("8");

        await wrapper.get('[data-testid="sse-notice-retry"]').trigger("click");

        expect(useSseSubscriberLimit(workspaceChannel).isActive.value).toBe(false);
        expect(requestWorkspaceRetry).toHaveBeenCalledTimes(1);
        expect(workspaceRetry).toHaveBeenCalledTimes(1);
        expect(harness.requests).toHaveLength(1);
        await flushPromises();
        expect(harness.requests).toHaveLength(1);
        wrapper.unmount();
    });

    it("separates user and workspace limits from a disconnected session stream", async () => {
        installSseFetch();
        const { wrapper } = await mountLayout();
        const connection = useWorkspaceConnectionStore();
        connection.$patch({
            subscribed: true,
            connected: false,
            connecting: false,
            error: "WORKSPACE_EVENT_SUBSCRIBERS_LIMIT",
        });
        reportSseSubscriberLimit("USER_CHANNEL_FULL", "user-channel");
        reportSseSubscriberLimit(
            "WORKSPACE_EVENT_SUBSCRIBERS_LIMIT",
            workspaceSseChannel("workspace-1"),
        );
        await flushPromises();
        const userNotice = wrapper.get('[data-channel="user"]');
        const workspaceNotice = wrapper.get('[data-channel="workspace"]');
        expect(userNotice.text()).toContain(i18n.global.t("workspace.userEventsLimitTitle"));
        expect(workspaceNotice.text()).toContain(
            i18n.global.t("workspace.sseSubscriberLimitTitle"),
        );
        expect(wrapper.find('[data-testid="session-stream-banner"]').exists()).toBe(false);
        const session = mount(ChatRunStatusBanners, {
            props: {
                recovery: null,
                recoveryClass: "",
                recoveryRole: "status",
                sessionStreamState: "disconnected",
                sessionStreamDetail: null,
            },
            global: { plugins: [i18n] },
        });
        const sessionNotice = session.get('[data-testid="session-stream-banner"]');
        expect(sessionNotice.text()).toContain(i18n.global.t("chat.sessionStreamDisconnected"));
        expect(userNotice.text()).not.toContain(i18n.global.t("chat.sessionStreamDisconnected"));
        expect(workspaceNotice.text()).not.toContain(
            i18n.global.t("chat.sessionStreamDisconnected"),
        );
        expect(sessionNotice.text()).not.toContain(i18n.global.t("workspace.userEventsLimitTitle"));
        expect(sessionNotice.text()).not.toContain(
            i18n.global.t("workspace.sseSubscriberLimitTitle"),
        );
        session.unmount();
        wrapper.unmount();
    });

    it("surfaces USER_CHANNEL_FULL instead of silently reconnecting", async () => {
        vi.stubGlobal(
            "fetch",
            vi.fn<typeof fetch>(
                async () =>
                    new Response(
                        JSON.stringify({
                            code: "USER_CHANNEL_FULL",
                            detail: "too many tabs",
                        }),
                        {
                            status: 429,
                            headers: { "content-type": "application/problem+json" },
                        },
                    ),
            ),
        );

        const { wrapper } = await mountLayout();

        await vi.waitFor(() =>
            expect(useSseSubscriberLimit("user-channel").isActive.value).toBe(true),
        );
        wrapper.unmount();
    });
});
