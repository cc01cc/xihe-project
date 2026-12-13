import { afterEach, beforeEach, vi } from "vitest";
import { resetActiveRouteWorkspaceId } from "../../lib/workspaceContext";

/** 所有 `api.*` spec 共用的 fetch 替身。
 *
 *  <p>导出必须是**不可变绑定**（模块级可写导出会破坏 ESM 的语义），同时替身必须真的顶掉
 *  当前 `globalThis.fetch`：MSW 在 setup 里晚于本模块安装自己的 fetch 包装，导入期抓一次
 *  spy 会让相对 URL 绕过替身进到 MSW（结果是一条 Invalid URL）。所以每轮 `beforeEach`
 *  都重新劫持当前实现，并把 `fetchSpy` 的记录与排队实现清空。每轮结束再 `mockRestore` 把
 *  `globalThis.fetch` 换回原实现，避免劫持泄漏到同文件的其它用例（MSW 依赖原实现）。</p> */
export const fetchSpy = vi.fn<typeof fetch>();
let installedFetch: { mockRestore(): unknown } | undefined;
export const TEST_PASSWORD = `ui-test-${globalThis.crypto.randomUUID()}`,
    INVALID_PASSWORD = `ui-invalid-${globalThis.crypto.randomUUID()}`,
    APPROVAL_ID = "11111111-1111-4111-8111-111111111111",
    APPROVAL_ID_2 = "22222222-2222-4222-8222-222222222222",
    RUN_ID = "33333333-3333-4333-8333-333333333333",
    RUN_ID_2 = "44444444-4444-4444-8444-444444444444",
    SESSION_ID = "55555555-5555-4555-8555-555555555555",
    WORKSPACE_ID = "66666666-6666-4666-8666-666666666666";
export function setupApiTests(): void {
    beforeEach(() => {
        localStorage.clear();
        sessionStorage.clear();
        resetActiveRouteWorkspaceId();
        fetchSpy.mockReset();
        installedFetch = vi
            .spyOn(globalThis, "fetch")
            .mockImplementation((...args) => fetchSpy(...args));
    });
    afterEach(() => {
        installedFetch?.mockRestore();
        installedFetch = undefined;
    });
}
