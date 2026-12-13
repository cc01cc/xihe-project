/**
 * 应用**路由表**的拼接入口（分段见同目录 `routes*` 模块；守卫与 `createRouter` 在 `index.ts`）。
 */
import type { RouteRecordRaw } from "vue-router";
import { globalRoutes } from "./routesGlobal";
import { settingsRoutes } from "./routesSettings";
import { workbenchRoutes } from "./routesWorkbench";

export const routes: RouteRecordRaw[] = [...workbenchRoutes, ...settingsRoutes, ...globalRoutes];
