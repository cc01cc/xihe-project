import type { RouteRecordRaw } from "vue-router";

/**
 * Settings IA contract: non-domain instance operations/security pages live at the
 * flat `/settings/<name>` path. Configuration domains keep the layered
 * `/settings/<layer>/<domain>` scheme. The old `/settings/instance/<name>` URLs are
 * redirect records only; they must never mount a second copy of the page.
 */
export const SETTINGS_LEGACY_INSTANCE_OPS_REDIRECTS = [
    { from: "/settings/instance/audit", to: "settings-audit" },
    { from: "/settings/instance/browser-tools", to: "settings-browser-tools" },
    { from: "/settings/instance/file-storage", to: "settings-file-storage" },
    { from: "/settings/instance/config-lock", to: "settings-config-locks" },
    { from: "/settings/instance/authorization-presets", to: "settings-presets" },
    { from: "/settings/instance/audit-log", to: "settings-audit" },
    { from: "/settings/instance/authorization-overview", to: "settings-authorization-overview" },
    { from: "/settings/instance/network-proxy", to: "settings-network-proxy" },
] as const;

export const SETTINGS_LEGACY_INSTANCE_OPS_ROUTES: RouteRecordRaw[] =
    SETTINGS_LEGACY_INSTANCE_OPS_REDIRECTS.map(({ from, to }) => ({
        path: from.slice("/settings/".length),
        redirect: { name: to },
    }));
