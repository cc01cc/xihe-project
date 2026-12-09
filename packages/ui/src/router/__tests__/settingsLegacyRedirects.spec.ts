import { beforeEach, describe, expect, it } from "vitest";
import router from "../index";
import {
    SETTINGS_LEGACY_INSTANCE_OPS_REDIRECTS,
    SETTINGS_LEGACY_INSTANCE_OPS_ROUTES,
} from "../settingsLegacyRedirects";

const EXPECTED = [
    ["/settings/instance/audit", "settings-audit", "/settings/audit"],
    ["/settings/instance/browser-tools", "settings-browser-tools", "/settings/browser-tools"],
    ["/settings/instance/file-storage", "settings-file-storage", "/settings/file-storage"],
    ["/settings/instance/config-lock", "settings-config-locks", "/settings/config-locks"],
    ["/settings/instance/authorization-presets", "settings-presets", "/settings/presets"],
    ["/settings/instance/audit-log", "settings-audit", "/settings/audit"],
    [
        "/settings/instance/authorization-overview",
        "settings-authorization-overview",
        "/settings/authorization-overview",
    ],
    ["/settings/instance/network-proxy", "settings-network-proxy", "/settings/network-proxy"],
] as const;

beforeEach(() => {
    localStorage.clear();
    sessionStorage.clear();
    localStorage.setItem("xihe-token", "token");
});

describe("settings legacy instance operation links", () => {
    it.each(EXPECTED)("%s redirects client-side to %s (%s)", (from, name, path) => {
        const record = router.resolve(from).matched.at(-1);
        expect(record?.redirect).toEqual({ name });
        expect(record?.component).toBeUndefined();
        expect(record?.components).toBeUndefined();

        const target = router.resolve({ name });
        expect(target.name).toBe(name);
        expect(target.path).toBe(path);
        expect(target.meta.settingsLayer).toBe("instance");
        expect(target.meta.settingsDomain).toBeUndefined();
    });

    it("keeps the redirect table as the single eight-entry legacy map", () => {
        expect(SETTINGS_LEGACY_INSTANCE_OPS_REDIRECTS).toHaveLength(8);
        expect(SETTINGS_LEGACY_INSTANCE_OPS_ROUTES).toHaveLength(8);
        expect(new Set(SETTINGS_LEGACY_INSTANCE_OPS_REDIRECTS.map((item) => item.from)).size).toBe(
            8,
        );
    });

    it.each(EXPECTED)("%s lands on %s after navigation", async (from, _name, path) => {
        await router.push(from);
        expect(router.currentRoute.value.path).toBe(path);
        expect(router.currentRoute.value.name).not.toBe("settings-not-found");
    });
});
