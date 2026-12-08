import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { api, request } from "../../composables/api";
import type * as apiModule from "../../composables/api";
import type { User } from "../../types";
import { useAuthStore } from "../auth";

vi.mock("../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        request: vi.fn<typeof actual.request>(),
        api: {
            ...actual.api,
            login: vi.fn<typeof actual.api.login>(),
            register: vi.fn<typeof actual.api.register>(),
            listWorkspaces: vi.fn<typeof actual.api.listWorkspaces>(),
            getWorkspace: vi.fn<typeof actual.api.getWorkspace>(),
        },
    };
});

const mockUser: User = { id: "u1", email: "test@test.com", name: "Test" };
const workspace = {
    id: "44444444-4444-4444-8444-444444444444",
    name: "Default workspace",
};

beforeEach(() => {
    setActivePinia(createPinia());
    localStorage.clear();
    sessionStorage.clear();
    vi.mocked(api.login).mockReset().mockResolvedValue({
        accessToken: "login-token",
        refreshToken: "login-refresh",
        user: mockUser,
    });
    vi.mocked(api.register).mockReset();
    vi.mocked(api.listWorkspaces).mockReset().mockResolvedValue([workspace]);
    vi.mocked(api.getWorkspace).mockReset().mockResolvedValue(workspace);
    vi.mocked(request).mockReset();
});

afterEach(() => {
    vi.useRealTimers();
});

describe("auth login workspace readiness", () => {
    it("waits for a delayed first-run workspace and selects it", async () => {
        vi.useFakeTimers();
        vi.mocked(api.listWorkspaces).mockResolvedValueOnce([]).mockResolvedValueOnce([workspace]);
        vi.mocked(request).mockResolvedValue({
            pending: true,
            groups: { workspace: { status: "pending" } },
        });
        const store = useAuthStore();

        const login = store.login("test@test.com", "pass");
        for (let i = 0; i < 10; i += 1) await Promise.resolve();
        expect(request).toHaveBeenCalledTimes(1);
        await vi.advanceTimersByTimeAsync(401);

        expect(await login).toBe(true);
        expect(store.workspaceSeedPending).toBe(false);
        expect(store.workspaceSeedError).toBeNull();
        expect(store.workspace?.id).toBe(workspace.id);
        expect(JSON.parse(sessionStorage.getItem("xihe-workspace") ?? "{}").id).toBe(workspace.id);
    });

    it("lands immediately when the workspace list already has one item", async () => {
        const store = useAuthStore();

        expect(await store.login("test@test.com", "pass")).toBe(true);

        expect(api.listWorkspaces).toHaveBeenCalledTimes(1);
        expect(request).not.toHaveBeenCalled();
        expect(store.workspaceSeedPending).toBe(false);
        expect(store.workspace?.id).toBe(workspace.id);
    });

    it("lands without a workspace when the instance seed is already terminal", async () => {
        vi.mocked(api.listWorkspaces).mockResolvedValue([]);
        vi.mocked(request).mockResolvedValue({
            pending: false,
            groups: { workspace: { status: "complete" } },
        });
        const store = useAuthStore();

        expect(await store.login("test@test.com", "pass")).toBe(true);
        expect(store.workspaceSeedPending).toBe(false);
        expect(store.workspaceSeedError).toBeNull();
        expect(store.workspace).toBeNull();
        expect(store.lastError).toBeNull();
    });

    it("surfaces a seed failure and retries the same readiness chain", async () => {
        vi.mocked(api.listWorkspaces).mockResolvedValueOnce([]).mockResolvedValueOnce([workspace]);
        vi.mocked(request).mockResolvedValue({
            pending: false,
            groups: { workspace: { status: "failed" } },
        });
        const store = useAuthStore();

        expect(await store.login("test@test.com", "pass")).toBe(false);
        expect(store.workspaceSeedPending).toBe(false);
        expect(store.workspaceSeedError).not.toBeNull();
        expect(store.error).toBe(store.workspaceSeedError);
        expect(store.lastError).toEqual({ code: "WORKSPACE_SEED_FAILED" });

        expect(await store.retryFirstRunWorkspace()).toBe(true);
        expect(store.workspaceSeedError).toBeNull();
        expect(store.error).toBeNull();
        expect(store.lastError).toBeNull();
        expect(store.workspace?.id).toBe(workspace.id);
    });

    it("shares one seed-status wait across concurrent login calls", async () => {
        vi.useFakeTimers();
        vi.mocked(api.listWorkspaces).mockResolvedValueOnce([]).mockResolvedValueOnce([workspace]);
        vi.mocked(request).mockResolvedValue({
            pending: true,
            groups: { workspace: { status: "pending" } },
        });
        const store = useAuthStore();

        const first = store.login("test@test.com", "pass");
        const second = store.login("test@test.com", "pass");
        for (let i = 0; i < 10; i += 1) await Promise.resolve();
        expect(request).toHaveBeenCalledTimes(1);
        await vi.advanceTimersByTimeAsync(401);

        expect(await Promise.all([first, second])).toEqual([true, true]);
        expect(request).toHaveBeenCalledTimes(1);
        expect(store.workspace?.id).toBe(workspace.id);
    });
});
