import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { ApiError, request } from "../../../composables/api";
import type * as apiModule from "../../../composables/api";
import { useAuthStore } from "../../../stores/auth";
import type { SecurityAccessNotice, SecurityAccessNoticePage } from "../useSecurityNotices";
import { useSecurityNotices } from "../useSecurityNotices";

vi.mock("../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof request>(),
    };
});

const requestMock = vi.mocked(request);
const ACTOR = "11111111-1111-4111-8111-111111111111";

function notice(overrides: Partial<SecurityAccessNotice> = {}): SecurityAccessNotice {
    return {
        id: "22222222-2222-4222-8222-222222222222",
        notificationType: "agent_owner_access",
        actorUserId: ACTOR,
        agentPrincipalId: "33333333-3333-4333-8333-333333333333",
        resourceType: "memory",
        resourceId: "memory-1",
        reason: "review request",
        result: "allowed",
        accessedAt: "2026-12-06T04:00:00Z",
        readAt: null,
        ...overrides,
    };
}

function page(
    items: SecurityAccessNotice[],
    unreadCount: number,
    nextCursor: string | null = null,
): SecurityAccessNoticePage {
    return { items, unreadCount, nextCursor };
}

function resetSharedState(): void {
    useSecurityNotices().dispose();
}

beforeEach(() => {
    vi.clearAllMocks();
    setActivePinia(createPinia());
    useAuthStore().$patch({ user: { id: "user-a" } as never });
    resetSharedState();
});

describe("useSecurityNotices（task-2070 读模型）", () => {
    it("默认 limit=20，不带 recipient；unreadCount 取服务端值", async () => {
        requestMock.mockResolvedValueOnce(page([notice()], 3));

        const store = useSecurityNotices();
        await store.reload();

        expect(requestMock).toHaveBeenCalledTimes(1);
        expect(requestMock.mock.calls[0]?.[0]).toBe("/user-notifications/security-access?limit=20");
        expect(store.items.value).toEqual([notice()]);
        expect(store.unreadCount.value).toBe(3);
        expect(store.error.value).toBe("");
    });

    it("ensureLoaded 在分享单例上只发一次请求（页面与 rail 合流）", async () => {
        requestMock.mockResolvedValueOnce(page([notice()], 1));
        const store = useSecurityNotices();

        await Promise.all([store.ensureLoaded(), store.ensureLoaded()]);

        expect(requestMock).toHaveBeenCalledTimes(1);
        await store.ensureLoaded();
        expect(requestMock).toHaveBeenCalledTimes(1);
    });

    it("按 nextCursor 追加下一页；两页 unreadCount 仍取服务端，不本地相加", async () => {
        const first = notice({ id: "aaa" });
        const second = notice({ id: "bbb", accessedAt: "2026-12-06T03:00:00Z" });
        requestMock.mockResolvedValueOnce(page([first], 2, "cursor-page-2"));
        requestMock.mockResolvedValueOnce(page([second], 1, null));

        const store = useSecurityNotices();
        await store.reload();
        await store.loadMore();

        expect(requestMock.mock.calls[1]?.[0]).toBe(
            "/user-notifications/security-access?limit=20&cursor=cursor-page-2",
        );
        expect(store.items.value?.map((row) => row.id)).toEqual(["aaa", "bbb"]);
        expect(store.unreadCount.value).toBe(1);
        expect(store.nextCursor.value).toBeNull();
    });

    it("PUT 204 幂等标记已读，失败不回滚列表、不阻塞", async () => {
        requestMock.mockResolvedValueOnce(page([notice({ id: "read-1" })], 2));
        requestMock.mockResolvedValueOnce(undefined);
        const store = useSecurityNotices();
        await store.reload();
        await store.markRead("read-1");

        expect(requestMock.mock.calls[1]?.[0]).toBe(
            "/user-notifications/security-access/read-1/read",
        );
        expect(requestMock.mock.calls[1]?.[1]).toEqual({ method: "PUT" });
        expect(store.items.value?.[0]?.readAt).not.toBeNull();
        expect(store.unreadCount.value).toBe(1);

        // 第二次标记不再发请求。
        requestMock.mockClear();
        await store.markRead("read-1");
        expect(requestMock).not.toHaveBeenCalled();
    });

    it("标记已读失败保持行与未读数不变", async () => {
        requestMock.mockResolvedValueOnce(page([notice({ id: "read-2" })], 1));
        requestMock.mockRejectedValueOnce(
            new ApiError({
                status: 404,
                code: "NOTIFICATION_NOT_FOUND",
                requestId: "test-request",
            }),
        );
        const store = useSecurityNotices();
        await store.reload();
        await store.markRead("read-2");

        expect(store.items.value).toHaveLength(1);
        expect(store.items.value?.[0]?.readAt).toBeNull();
        expect(store.unreadCount.value).toBe(1);
        expect(store.error.value).toBe("");
    });

    it("403 落 forbidden 不抛错，不把契约错误当作空列表", async () => {
        requestMock.mockRejectedValueOnce(
            new ApiError({
                status: 403,
                code: "FORBIDDEN",
                detail: "denied",
                requestId: "test-request",
            }),
        );
        const store = useSecurityNotices();
        await expect(store.reload()).resolves.toBeUndefined();

        expect(store.forbidden.value).toBe(true);
        expect(store.items.value).toBeNull();
        expect(store.error.value).toBe("");
    });

    it("换认证主体后旧投影不再复活（module 单例按 owner 作废）", async () => {
        requestMock.mockResolvedValueOnce(page([notice({ id: "user-a-notice" })], 1));
        const store = useSecurityNotices();
        await store.reload();

        useAuthStore().$patch({ user: { id: "user-b" } as never });
        requestMock.mockResolvedValueOnce(page([notice({ id: "user-b-notice" })], 1));
        await store.reload();

        expect(store.items.value?.map((row) => row.id)).toEqual(["user-b-notice"]);
    });

    it("security_notice_created hint 合并成一个重拉，重复帧不追加本地行", async () => {
        requestMock.mockResolvedValueOnce(page([notice({ id: "n-1" })], 1));
        requestMock.mockResolvedValueOnce(page([notice({ id: "n-1" })], 1));
        const store = useSecurityNotices();
        await store.reload();
        expect(store.items.value?.map((row) => row.id)).toEqual(["n-1"]);

        store.onUserChannelHint("n-1");
        store.onUserChannelHint("n-1");
        store.onUserChannelHint("n-2");

        await vi.waitFor(() => expect(requestMock).toHaveBeenCalledTimes(2));
        expect(requestMock.mock.calls[1]?.[0]).toBe("/user-notifications/security-access?limit=20");
        expect(store.items.value?.map((row) => row.id)).toEqual(["n-1"]);
    });

    it("hint 在途到达时结算后补拉一次，不丢失这次失效", async () => {
        const settleGate: { resolve?: (value: SecurityAccessNoticePage) => void } = {};
        requestMock.mockImplementationOnce(
            () =>
                new Promise<SecurityAccessNoticePage>((resolve) => {
                    settleGate.resolve = resolve;
                }),
        );
        requestMock.mockResolvedValueOnce(page([notice({ id: "n-late" })], 1));
        const store = useSecurityNotices();

        const first = store.reload();
        store.onUserChannelHint("n-late");
        await vi.waitFor(() => expect(requestMock).toHaveBeenCalledTimes(1));
        settleGate.resolve?.(page([notice({ id: "n-old" })], 1));
        await first;

        await vi.waitFor(() => expect(requestMock).toHaveBeenCalledTimes(2));
        expect(store.items.value?.map((row) => row.id)).toEqual(["n-late"]);
    });

    it("未知/非法 hint 不崩，读模型保持原样", () => {
        const store = useSecurityNotices();
        expect(() => store.onUserChannelHint("")).not.toThrow();
        expect(store.items.value).toBeNull();
    });
});
