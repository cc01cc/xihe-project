import { settingsDomainPath, type SettingsNavItem } from "./settingsIa";

export interface SettingsNavGroup {
    id: string;
    labelKey: string;
    items: SettingsNavItem[];
}

/**
 * 实例层运维与安全两组（不属于配置域，路由是 `/settings/<name>`）。
 * 可见性在组件里按 capability/atom 过滤——本函数只给"结构"，不给"权限"。
 */
export function instanceOpsGroups(): SettingsNavGroup[] {
    return [
        {
            id: "ops",
            labelKey: "settings.ia.groupOps",
            items: [
                {
                    id: "monitoring",
                    labelKey: "settings.ia.navMonitoring",
                    pageTitleKey: "settings.monitoringTitle",
                    path: "/settings/monitoring",
                },
                {
                    id: "data",
                    labelKey: "settings.ia.navData",
                    pageTitleKey: "settings.dataControls",
                    path: "/settings/data",
                },
            ],
        },
        {
            id: "security",
            labelKey: "settings.ia.groupSecurity",
            items: [
                {
                    id: "browser-tools",
                    labelKey: "settings.ia.navBrowserTools",
                    pageTitleKey: "settings.ia.browserToolsTitle",
                    path: "/settings/browser-tools",
                },
                {
                    id: "file-storage",
                    labelKey: "files.storage.title",
                    pageTitleKey: "files.storage.title",
                    path: "/settings/file-storage",
                },
                {
                    id: "network-proxy",
                    labelKey: "settings.ia.navNetworkProxy",
                    pageTitleKey: "settings.proxy.pageTitle",
                    path: "/settings/network-proxy",
                },
                {
                    id: "provider-egress",
                    labelKey: "settings.domainProviderEgress",
                    pageTitleKey: "settings.domainProviderEgress",
                    path: settingsDomainPath("instance", "provider-egress"),
                },
                {
                    id: "config-locks",
                    labelKey: "settings.ia.navConfigLocks",
                    pageTitleKey: "settings.configLockTitle",
                    path: "/settings/config-locks",
                },
                {
                    id: "presets",
                    labelKey: "settings.ia.navPresets",
                    pageTitleKey: "settings.presetsTitle",
                    path: "/settings/presets",
                },
                {
                    id: "audit",
                    labelKey: "settings.ia.navAudit",
                    pageTitleKey: "settings.auditTitle",
                    path: "/settings/audit",
                },
                /**
                 * task-8（DSD-1516 收窄后）：授权总览 = 已登录者视角，**人人可见**（和 audit
                 * 一样恒显）——它读的是 `/me/permissions` 与自我 explain，不含别人的数据。
                 *
                 * <p>放安全组末尾而不是另起一组：它是「安全与权限」的读面补充，不是新域；
                 * `router/index.ts` 里同一条路由显式写 `meta.settingsLayer: "instance"`。</p>
                 */
                {
                    id: "authorization-overview",
                    // task-63：入口名与页标题本来就该同值，不另造第二个键（原
                    // `settings.ia.navAuthorizationOverview` 与页标题键重复，已删）。
                    labelKey: "settings.authorizationOverview.title",
                    pageTitleKey: "settings.authorizationOverview.title",
                    path: "/settings/authorization-overview",
                },
            ],
        },
    ];
}

/**
 * task-63：按路径取「目的页页标题键」（面包屑末段用）。
 *
 * <p>为什么从 `instanceOpsGroups()` 反查而不是另写一张 path→key 表：运维/安全页的路由
 * 与左栏条目本来就是同一份定义，第二张表一定漂移（本卡修的四处过期读数就是这么来的）。</p>
 */
export function settingsPageTitleKey(path: string): string | undefined {
    for (const group of instanceOpsGroups()) {
        const hit = group.items.find((item) => item.path === path);
        if (hit?.pageTitleKey) return hit.pageTitleKey;
    }
    return undefined;
}
