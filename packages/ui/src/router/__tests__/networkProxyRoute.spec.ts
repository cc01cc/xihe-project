import { describe, expect, it } from "vitest";
import router from "../index";
import { instanceOpsGroups } from "../../lib/settingsIa";
import { LAYER_DOMAINS } from "../../stores/config";
import { i18n } from "../../i18n";

/**
 * WUI-006（方案 A）：网络代理是实例层运维/安全页，**不是配置域**。
 *
 * 判据与 authorizationOverviewRoute 同形：路由记录必须自己写 settingsLayer，
 * 左侧入口必须指向它，且路径不得混进层×域矩阵。
 */
describe("networkProxyRoute（WUI-006：网络代理显式写层，不靠兜底）", () => {
    const NAME = "settings-network-proxy";
    const PATH = "/settings/network-proxy";

    it("路由存在，name/path 精确，meta.settingsLayer 显式是 instance", () => {
        const route = router.getRoutes().find((item) => item.name === NAME);
        expect(route, `路由表里必须有 ${NAME}`).toBeTruthy();
        expect(route!.path).toBe(PATH);
        expect(route!.meta.settingsLayer).toBe("instance");
        expect(route!.meta.settingsDomain).toBeUndefined();
    });

    it("左侧安全组有且只有一条网络代理入口，路径可解析到真实命名路由", () => {
        const security = instanceOpsGroups().find((group) => group.id === "security");
        const entries = security?.items.filter((item) => item.id === "network-proxy") ?? [];
        expect(entries).toHaveLength(1);
        expect(entries[0]!.path).toBe(PATH);
        expect(router.resolve(PATH).name).toBe(NAME);
    });

    it("路径不进 LAYER_DOMAINS：一进就等于把非域页塞进配置矩阵", () => {
        const last = PATH.slice("/settings/".length);
        for (const layer of ["instance", "user", "workspace-default"] as const) {
            expect(LAYER_DOMAINS[layer]).not.toContain(last);
        }
    });

    it("页标题键在 zh-Hans/en 双侧都可解析，且英文不残留汉字", () => {
        const key = "settings.proxy.pageTitle";
        for (const locale of ["zh-Hans", "en"] as const) {
            const copy = i18n.global.t(key, {}, { locale });
            expect(copy, `${key} missing in ${locale}`).not.toBe(key);
            if (locale === "en") expect(copy).not.toMatch(/\p{Script=Han}/u);
        }
    });
});
