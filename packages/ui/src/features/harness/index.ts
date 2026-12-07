import type { RouteRecordRaw } from "vue-router";

/**
 * task-1840: the feature owns its route record; the shared router/resource IA
 * is intentionally outside this card's write scope. A later integration step
 * mounts this record (or a workspace resource entry) without copying the view.
 */
export const harnessHistoryRoute: RouteRecordRaw = {
    path: "/harness/history",
    name: "harness-history",
    component: () => import("./pages/HarnessHistoryView.vue"),
    meta: { requiresAuth: true },
};

export { default as HarnessHistoryView } from "./pages/HarnessHistoryView.vue";
