/**
 * workspace-agent-management 的隔离库查询/重取候选等夹具。
 *
 * <p>由 `workspace-agent-management.spec.ts` 拆分而来。</p>
 */
import { expect, type Page } from "@playwright/test";
import { LONG_TIMEOUT_MS } from "../timeouts";
import {
    requireUuid as requireUuidShared,
    scalarCount as scalarCountShared,
} from "./isolated-postgres";

export { UUID_PATTERN, queryIsolatedPostgres } from "./isolated-postgres";
export const TEMPLATE_PROMPT = "Answer using only the scoped workspace material.";
export const PROVIDER_SECRET_SENTINEL = "e2e-provider-secret-sentinel-0374";

export function requireUuid(value: string): string {
    return requireUuidShared(value, "Expected a UUID for an isolated database fixture");
}

export function scalarCount(sql: string): number {
    return scalarCountShared(sql, "Expected a scalar count");
}

/**
 * 走**现役 UI 入口**重取候选区（`WorkspaceAgentsPanel.vue:193` 的
 * `workspace-agent-refresh` ⇒ `refreshAgentsAndCandidates()`，`useAgentsPanelList.ts:137-141`
 * 先读列表再读候选——候选去重依赖已绑定集合，绕开 UI 自己打 `?includeBindable=true`
 * 会读到「已绑却仍列为候选」的假状态，那不是产品给用户的读数）。
 */
export async function refreshPanelCandidates(page: Page, workspaceId: string): Promise<void> {
    const candidatesPromise = page.waitForResponse(
        (response) =>
            new URL(response.url()).pathname === `/api/v1/workspaces/${workspaceId}/agents` &&
            new URL(response.url()).searchParams.get("includeBindable") === "true",
        { timeout: LONG_TIMEOUT_MS },
    );
    await page.getByTestId("workspace-agent-refresh").click();
    const response = await candidatesPromise;
    expect(response.status(), await response.text()).toBe(200);
}
