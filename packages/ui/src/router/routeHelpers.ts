/**
 * 路由表的**共用助手**：工具分类旧 URL 的 302 目标 + 智能体资源旧 URL 的落地层。
 *
 * <p>从 `router/index.ts` 随路由表一起外移；分段路由表（`routesSettings` / `routesGlobal`）共用这一份，
 * 避免常量与 302 语义各写一套。</p>
 */
import type { RouteLocationNormalized, RouteLocationRaw } from "vue-router";
import { readActiveWorkspaceId } from "../lib/workspaceContext";
import { workspaceMembersPath } from "../lib/routes";

const RESOURCE_TOOL_DESCRIPTORS_ROUTE = "resources-tool-descriptors";
const RESOURCE_TOOL_FACES_ROUTE = "resources-tool-faces";

/**
 * 工具分类的唯一编辑入口搬到「资源 > 内置工具」。
 *
 * <p>旧书签有两种形态：顶级 `/settings/tool-faces`（下方 redirect）与
 * `/settings/{instance,workspace-default}/approval-policy?tab=tool-faces`（本守卫）。
 * 两者都 302 到资源区的分类页，**不保留双活页签**；否则同一张工具表仍会从审批策略进入。</p>
 */
function redirectLegacyToolFacesTab(to: RouteLocationNormalized): RouteLocationRaw | true {
    return to.query.tab === "tool-faces" ? { name: RESOURCE_TOOL_FACES_ROUTE } : true;
}

/**
 * 智能体资源旧 URL 302 到成员页（INSTANCE → 组织成员，WORKSPACE → 工作区成员）。
 * 不返回 404；302 语义留在本文件，legacyRoutes 仍只负责「已删除路径必须 404」。
 */
function agentResourceLocation(to: { query: Record<string, unknown> }): RouteLocationRaw {
    const raw = typeof to.query.layer === "string" ? to.query.layer.toUpperCase() : "";
    // 旧 query **必须显式清空**：vue-router 4 的
    // `handleRedirectRecord` 是 `assign({ query: to.query, hash: to.hash }, newTargetLocation)`
    // （`node_modules/vue-router/dist/vue-router.js`，`[源码]`）⇒ 返回值**不带 query 键时旧 query 会被继承**。
    // 不带的结果是 `/members?layer=USER`、`/workbench/<id>/members?workspaceId=<id>` 这类过期参数：
    // 既误导读者，落地页也可能自行解读 `?layer`（那就是另一条路径了）。所以三条出口都带 `query: {}`。
    if (raw === "INSTANCE") return { name: "org-members", query: {} };
    if (raw === "WORKSPACE") {
        const fromQuery = typeof to.query.workspaceId === "string" ? to.query.workspaceId : null;
        const workspaceId = fromQuery ?? readActiveWorkspaceId();
        return workspaceId
            ? { path: workspaceMembersPath(workspaceId), query: {} }
            : { name: "org-members", query: {} };
    }
    return { name: "org-members", query: {} };
}

export {
    RESOURCE_TOOL_DESCRIPTORS_ROUTE,
    RESOURCE_TOOL_FACES_ROUTE,
    agentResourceLocation,
    redirectLegacyToolFacesTab,
};
