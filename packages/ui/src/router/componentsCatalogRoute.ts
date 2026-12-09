import { CATALOG_COMPONENTS_PATH, CATALOG_COMPONENTS_ROUTE } from "../lib/globalModules";

/**
 * Read-only UI component catalog route (`/components`).
 *
 * It has no workspace context and no data loading; the page reuses the generated inventory
 * and only adds product chrome + i18n. Kept as its own record so the main route table does
 * not grow past the file-size baseline for a one-entry page.
 */
export const componentsCatalogRoute = {
    path: CATALOG_COMPONENTS_PATH,
    name: CATALOG_COMPONENTS_ROUTE,
    component: () => import("../views/components/ComponentsCatalogView.vue"),
    meta: { requiresAuth: true },
} as const;
