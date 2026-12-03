import { getActivePinia } from "pinia";
import { defaultSettingsPath, defaultLayerPath } from "../lib/settingsIa";

/**
 * `/settings` 的默认落点解析。
 *
 * <p>这里刻意不在模块顶层导入 auth store：`stores/auth.ts` 静态依赖 router 做登出跳转，
 * router 再静态反向依赖 auth 会形成初始化环。动态导入把依赖放到真正导航时，既保留单例状态，
 * 也让这个解析函数可以通过参数注入做单测。</p>
 */
export interface SettingsEntryAuth {
    canReadInstanceContent: boolean;
    ensureSelfPermissions: () => Promise<boolean>;
}

async function loadActiveAuth(): Promise<SettingsEntryAuth> {
    if (!getActivePinia()) {
        return {
            canReadInstanceContent: false,
            ensureSelfPermissions: async () => false,
        };
    }
    const { useAuthStore } = await import("../stores/auth");
    return useAuthStore();
}

/**
 * 等权限投影落定后再决定全局设置入口落点。
 *
 * <p>失败或未登录时退到个人层：这是当前主体一定能读的合法设置页，不把确定性 403 当首屏。</p>
 */
export async function resolveSettingsEntryRedirect(
    loadAuth: () => Promise<SettingsEntryAuth> = loadActiveAuth,
): Promise<string> {
    try {
        const auth = await loadAuth();
        await auth.ensureSelfPermissions();
        return defaultSettingsPath({
            canReadInstanceContent: auth.canReadInstanceContent,
        });
    } catch {
        return defaultLayerPath("user");
    }
}
