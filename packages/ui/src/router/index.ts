import { createRouter, createWebHistory } from "vue-router";

import {
    clearTabWorkspace,
    readTabWorkspaceId,
    writeActiveRouteWorkspaceId,
    writeTabWorkspaceId,
} from "../lib/workspaceContext";
import { isUuid } from "../lib/uuid";
import { workspacePath } from "../lib/routes";
import {
    forgetLastLocationForWorkspace,
    isColdEntryNavigation,
    isExplicitPickerEntry,
    lastLocationForRoute,
    readLastLocation,
    resolveLastLocationTarget,
    writeLastLocation,
} from "../lib/lastLocation";
import { resolveEntryGuardRedirect } from "./entryGuard";

import { consumeRouteFocus } from "./focusTarget";
import { routes } from "./routes";
// 资源页宿主映射（搬到 `lib/resourceViews.ts`
// —— 工作区资源页要复用同一批视图组件，映射只能有一份，否则新增资源时两处必然漂）。

const router = createRouter({
    history: createWebHistory(),
    routes,
});

router.beforeEach(async (to, from) => {
    const token = localStorage.getItem("xihe-token"),
        requiresAuth = to.matched.some((r) => r.meta?.requiresAuth);

    const entryRedirect = await resolveEntryGuardRedirect({ to, token, requiresAuth });
    if (entryRedirect) return entryRedirect;

    if (token) {
        const routeWorkspaceId =
            typeof to.params.workspaceId === "string" ? to.params.workspaceId : "";
        if (routeWorkspaceId && !isUuid(routeWorkspaceId)) {
            // **先验形状再写上下文**。非 UUID 直接写进 tab 上下文会
            // 孩子们的首个请求就带着它出去，CP 400（`X-Workspace-Id must be a UUID`），
            // 页面只剩左栏空态 —— 把「错」伪装成「空」。这里清掉上下文并回工作区列表，
            // 由列表页给出明确文案（
            // `?invalidWorkspace=1`），所以既不发明知会失败的请求，也不进死路。
            clearTabWorkspace();
            return { name: "workbench-home", query: { invalidWorkspace: "1" } };
        }
        if (routeWorkspaceId) {
            // Set the tab workspace before child components issue their first
            // request; WorkspaceView then validates access with CP.
            writeTabWorkspaceId(routeWorkspaceId);
        } else if (to.name === "workbench-home") {
            // **显式去 picker 的意图优先于任何 tab 上下文**。
            // `/workspace` 是旧模块入口 → 路由表 redirect → `workbench-home`；只要这次导航
            // 来自该入口，用户要的就是选择面。先读 tab 上下文会把它送进 `/workbench/<id>`，
            // picker 根本不可达 —— 这不是恢复策略的差异，而是判据被消费得太晚。
            // 判据唯一来源见 `lib/lastLocation.ts#isExplicitPickerEntry`；这里不再写路径字面量。
            if (isExplicitPickerEntry(to)) return true;
            const tabWorkspaceId = readTabWorkspaceId();
            // tab 上下文负责「本 tab 属于哪个工作区」，上一跳负责
            // 「停在哪一页」。两条同时成立才合成页级落点：
            //  - 上一跳**同工作区** ⇒ 按它恢复页级（会话页/环境/定时任务/资源/成员/设置）；
            //  - 上一跳**属于别的工作区** ⇒ 上下文优先，落本工作区的会话列表页
            //    —— 上一跳是跨 tab 的，拿它定位会把本 tab 拖进另一个工作区。
            const last = readLastLocation();
            if (tabWorkspaceId) {
                if (last && last.kind === "workspace" && last.workspaceId === tabWorkspaceId) {
                    const restored = resolveLastLocationTarget(last);
                    if (restored) return { path: restored, query: to.query };
                }
                return { path: workspacePath(tabWorkspaceId), query: to.query };
            }
            // **站内到达 `workbench-home` 一律不恢复**。
            // 上一跳的用途只有「冷启回到停下的地方」；站内主动去 picker 的都是显式意图 —— 删工作区
            // （`WorkspaceSettingsView.vue:322-326`）、工作区不可访问（`:231`）、上下文冲突回弹
            // （`WorkspaceView.vue:368`）。判据 = `from.matched.length > 0`（非 START_LOCATION），
            // 理由与「一种入口冒充全集」的教训见 `lib/lastLocation.ts#isColdEntryNavigation`。
            if (!isColdEntryNavigation(from)) {
                // 站内**从某个工作区**回弹到这里 ⇒ 那个工作区刚被判不可用（已删/无权/
                // 上下文冲突）。指向它的上一跳已失效，顺手忘掉，否则下一次冷启还会被送过去。
                // 只清命中项：上一跳是跨 tab 的，别的 tab 可能正健康地停着另一个工作区。
                // 显式 picker 导航（站内 `/workspace`，带 `redirectedFrom`）不算「判死」——
                // 用户只是要选择面，不该顺手抹掉刚停下的落点记忆。
                const fromWorkspaceId =
                    typeof from.params.workspaceId === "string" ? from.params.workspaceId : "";
                if (fromWorkspaceId && !isExplicitPickerEntry(to)) {
                    forgetLastLocationForWorkspace(fromWorkspaceId);
                }
                return true;
            }
            // **tab 上下文（sessionStorage，逐 tab）优先** —— 只有本 tab
            // 没有上下文时才读跨 tab 的上一跳（localStorage）。两个 tab 各停一处时，
            // 本 tab 重载必须回本 tab 的落点，不能被另一 tab 的最后写点拖走。
            // `resolveLastLocationTarget` 对坏值 fail-closed（非 UUID 不恢复），不会把
            // 守卫弹进 invalid-workspace 反弹。
            const restored = resolveLastLocationTarget(last);
            if (restored) {
                return { path: restored, query: to.query };
            }
        }
    }

    return true;
});

/** 上一跳唯一写点必须在 afterEach，只记录真正落地的导航。 */
router.afterEach((to, _from, failure) => {
    // 取消/重复（duplicated）的导航没有「到达」新位置，不写。
    if (failure) return;
    const workspaceId = typeof to.params.workspaceId === "string" ? to.params.workspaceId : null;
    writeActiveRouteWorkspaceId(workspaceId && isUuid(workspaceId) ? workspaceId : null);
    const entry = lastLocationForRoute(to);
    if (entry) writeLastLocation(entry);
    void consumeRouteFocus(to);
});

export default router;
