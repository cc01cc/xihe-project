import type { RouteRecordRaw } from "vue-router";

/**
 * The feature owns its route record; the shared router and resource IA
 * stay outside this file. A later integration step
 * mounts this record (or a workspace resource entry) without copying the view.
 */
export const harnessHistoryRoute: RouteRecordRaw = {
    path: "/harness/history",
    name: "harness-history",
    component: () => import("./pages/HarnessHistoryView.vue"),
    meta: { requiresAuth: true },
};

export { default as HarnessHistoryView } from "./pages/HarnessHistoryView.vue";
