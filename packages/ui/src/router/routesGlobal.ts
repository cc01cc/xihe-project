/**
 * 路由表的**登录 / 注册 / 引导 / 独立会话 / 404**分段。
 *
 * <p>从 `router/routes.ts` 按用途再拆一段；`routes.ts` 只做拼接，导出名不变。</p>
 */

import type { RouteRecordRaw } from "vue-router";
import { defaultResourcePath, RESOURCES_ENTRY_PATH, RESOURCE_DEFS } from "../lib/settingsIa";
import {
    normalizeResourceLayerQuery,
    resourceDetailRouteName,
    resourceDetailRoutePath,
} from "./resourceDetailRoutes";
import { RESOURCE_VIEWS } from "../lib/resourceViews";
import { componentsCatalogRoute } from "./componentsCatalogRoute";
import {
    agentResourceLocation,
    RESOURCE_TOOL_DESCRIPTORS_ROUTE,
    RESOURCE_TOOL_FACES_ROUTE,
} from "./routeHelpers";

export const globalRoutes: RouteRecordRaw[] = [
    {
        /**
         * 资源面独立顶层入口；旧 /settings 资源路径一次性删除、不留 redirect。
         * 已删除路径清单唯一单源是 lib/legacyRoutes.ts；层走 ?layer=，knowledge 单独缺口落点。
         */
        path: RESOURCES_ENTRY_PATH,
        component: () => import("../layouts/ResourcesLayout.vue"),
        meta: { requiresAuth: true },
        children: [
            {
                path: "",
                meta: { entryFromHome: "resources" as const },
                redirect: () => defaultResourcePath(),
            },
            {
                /**
                 * 资源区「工具 > 内置工具」主入口。
                 *
                 * <p>schema-driven descriptors：instance sets defaults/hard bounds, workspace
                 * narrows, session sets actual values. `ToolFacesView` remains a secondary
                 * classification surface; it is not folded into this page.</p>
                 */
                path: "tool-descriptors",
                name: RESOURCE_TOOL_DESCRIPTORS_ROUTE,
                component: RESOURCE_VIEWS["tool-descriptors"],
                meta: { resourceId: "tool-descriptors" },
            },
            {
                path: "tool-faces",
                name: RESOURCE_TOOL_FACES_ROUTE,
                component: RESOURCE_VIEWS["tool-faces"],
                props: {
                    embedded: true,
                    scopeLock: "instance" as const,
                    titleKey: "settings.builtInToolsClassificationTitle",
                    descriptionKey: "settings.builtInToolsClassificationDescription",
                    readOnlyKey: "settings.builtInToolsClassificationReadOnly",
                },
                meta: { resourceId: "tool-faces" },
            },
            {
                path: "model-templates",
                name: "resources-model-templates",
                component: RESOURCE_VIEWS["model-templates"],
                meta: { resourceId: "model-templates" },
            },
            {
                path: "agent-templates",
                name: "resources-agent-templates",
                component: RESOURCE_VIEWS["agent-templates"],
                meta: { resourceId: "agent-templates" },
            },
            ...RESOURCE_DEFS.filter((def) => (def.gaps ?? []).length === 0).map((def) => ({
                path: def.id,
                name: `resources-${def.id}`,
                component: RESOURCE_VIEWS[def.id],
                meta: { resourceId: def.id },
            })),
            /** 按资源静态展开详情路由，保证 meta.resourceId 可查、层 tab 不回落。 */
            ...RESOURCE_DEFS.filter((def) => (def.gaps ?? []).length === 0).map((def) => ({
                path: resourceDetailRoutePath(def.id),
                name: resourceDetailRouteName(def.id),
                component: () => import("../views/resources/ResourceDetailView.vue"),
                meta: { resourceId: def.id },
                beforeEnter: normalizeResourceLayerQuery(def.id),
            })),
            {
                // 缺口资源（G3）的可读落点：不伪装成可管理页面，只解释缺口并给出口。
                path: "knowledge",
                name: "resources-knowledge",
                component: RESOURCE_VIEWS.knowledge,
                meta: { resourceId: "knowledge" },
            },
            {
                /** 知识库无实体（G3）；仍注册详情落点以呈现「没有详情面」诚实态，而非 404。 */
                path: resourceDetailRoutePath("knowledge"),
                name: resourceDetailRouteName("knowledge"),
                component: () => import("../views/resources/ResourceDetailView.vue"),
                meta: { resourceId: "knowledge" },
                beforeEnter: normalizeResourceLayerQuery("knowledge"),
            },
            /** 智能体资源页已摘除，列表与详情旧 URL 都 302 到成员页。 */
            {
                path: "agents",
                redirect: (to) => agentResourceLocation(to),
            },
            {
                path: "agents/:pk",
                redirect: (to) => agentResourceLocation(to),
            },
            {
                // 资源模块的 404（`/resources/<不存在>`）：不写 meta.resourceId，避免布局拿不到
                // 资源时崩掉；兜底视图与设置区共用（同一句「这条路由不存在」）。
                path: ":pathMatch(.*)*",
                name: "resources-not-found",
                component: () => import("../views/settings/SettingsNotFoundView.vue"),
            },
        ],
    },
    {
        path: "/login",
        name: "login",
        component: () => import("../views/auth/LoginView.vue"),
    },
    {
        path: "/register",
        name: "register",
        component: () => import("../views/auth/RegisterView.vue"),
    },
    {
        // First-run bootstrap when the instance has no account yet.
        path: "/onboarding",
        name: "onboarding",
        component: () => import("../views/auth/OnboardingView.vue"),
    },
    {
        // 独立会话（无工作区）的聊天页。
        // **不是**工作区路由的复活：没有 workspaceId 段、不写 tab 工作区上下文、
        // 不带工作区 chrome（页签栏/文件树/dock 都属于工作区）。`ChatPanel` 只吃
        // sessionId，所以这里复用它，toolMode 保持默认 none（无工作区 ⇒ 无文件上下文）。
        path: "/chat/:sessionId",
        component: () => import("../layouts/AppLayout.vue"),
        meta: { requiresAuth: true },
        children: [
            {
                path: "",
                name: "standalone-chat",
                component: () => import("../views/chat/StandaloneChatView.vue"),
            },
        ],
    },
    componentsCatalogRoute,
    {
        // 真正未匹配的路径必须显示 404，不能静默回到上一会话。
        // 这里不带 workspaceId，因此不会进入下方守卫的 last-location 恢复分支；
        // `/workspace`、`/chat/:sessionId` 等显式入口仍在上方各自处理。
        path: "/:pathMatch(.*)*",
        name: "not-found",
        component: () => import("../views/NotFoundView.vue"),
        meta: { requiresAuth: true },
    },
];
