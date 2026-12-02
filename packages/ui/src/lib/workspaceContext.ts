import { ref } from "vue";

export interface TabWorkspace {
    id: string;
    name?: string;
    workspaceRole?: "OWNER" | "EDITOR" | "VIEWER" | null;
    canWrite?: boolean;
}

const STORAGE_KEY = "xihe-workspace";
const LEGACY_KEY = "xihe-workspace";

/**
 * `task-188` / `D-1565`：**失效信号**（不是值的镜像）。
 *
 * <p>为什么不是镜像：镜像会与 storage 分叉 —— 测试、E2E 播种、以及任何直接写
 * `sessionStorage` 的调用方都绕过本模块，镜像读到的就是旧值。所以这里只保留一个
 * 「变过没有」的计数器：**每次求值仍然读 storage**（真值只有一个），计数器只负责让
 * 依赖它的 `computed`/`watch` 失效。</p>
 *
 * <p>背景：`readTabWorkspaceId()` 读 `sessionStorage`，**不是响应式依赖** ⇒ 直接用它的
 * `computed` 只在其它响应式依赖变化时才重算（`workspace.ts` 里表现为「切到 B 后仍拿 A」：
 * 文件树请求带旧头、切工作区不重载、陈旧丢弃守卫自我比较恒等）。</p>
 */
const tabWorkspaceRevision = ref(0);

/** 供 Vue 侧订阅「逐 tab 上下文变过」；读值仍请用 `readTabWorkspaceId()`。 */
export function tabWorkspaceRevisionRef() {
    return tabWorkspaceRevision;
}

/**
 * 已**提交**的路由工作区（router.afterEach 写入）。
 *
 * <p>为什么单独记：导航确认前 `router.push` 只是目标，旧页面在过渡期仍会发请求；
 * 若请求头读 tab 写入点（`openForeignSession` 在 push 前先写 B），就会出现
 * 「头=B ∧ 路由/参数=A」。请求身份必须跟当前已提交路由，而不是导航目标。</p>
 *
 * <p>`undefined` = 尚不知道（还没跑过一次 afterEach）；`null` = 已确认当前不是工作区路由。
 * 只有 `undefined` 才允许回落到 tab id（初始路由 / 深链 / 非工作区页）。</p>
 */
let activeRouteWorkspaceId: string | null | undefined;

/** 路由确认后写入；非工作区路由写 `null`。 */
export function writeActiveRouteWorkspaceId(id: string | null): void {
    activeRouteWorkspaceId = id;
    bumpTabWorkspaceRevision();
}

/** 测试/页面卸载复位：下一次请求重新回落到 tab id。 */
export function resetActiveRouteWorkspaceId(): void {
    activeRouteWorkspaceId = undefined;
    bumpTabWorkspaceRevision();
}

/** 当前已提交路由工作区（`undefined` 表示尚不知道；供断言/诊断）。 */
export function readActiveRouteWorkspaceId(): string | null | undefined {
    return activeRouteWorkspaceId;
}

function bumpTabWorkspaceRevision(): void {
    tabWorkspaceRevision.value += 1;
}

function storage(): Storage | null {
    try {
        return typeof sessionStorage === "undefined" ? null : sessionStorage;
    } catch {
        return null;
    }
}

export function readTabWorkspace(): TabWorkspace | null {
    const store = storage();
    if (!store) return null;
    try {
        const raw = store.getItem(STORAGE_KEY);
        if (!raw) return null;
        const parsed = JSON.parse(raw) as Partial<TabWorkspace> | null;
        return parsed?.id ? (parsed as TabWorkspace) : null;
    } catch {
        store.removeItem(STORAGE_KEY);
        return null;
    }
}

export function readTabWorkspaceId(): string | null {
    return readTabWorkspace()?.id ?? null;
}

/**
 * 请求头应使用的工作区身份：**已提交路由优先**，只有路由状态未知时才回落到 tab id。
 *
 * <p>这样导航过渡期仍然带旧路由的身份（即使目标 tab id 已提前写入），
 * 不会让旧工作区组件发出的请求带上目标头。路由已确认**不是**工作区路由时，
 * 才回落到 tab id（资源区等全局面仍依赖它）；独立会话页会由
 * `enterWorkspaceless()` 主动清空 tab，因此不会带旧头。</p>
 */
export function readActiveWorkspaceId(): string | null {
    if (typeof activeRouteWorkspaceId === "string") return activeRouteWorkspaceId;
    return readTabWorkspaceId();
}

export function writeTabWorkspace(workspace: TabWorkspace | null): void {
    const store = storage();
    if (store) {
        if (workspace?.id) store.setItem(STORAGE_KEY, JSON.stringify(workspace));
        else store.removeItem(STORAGE_KEY);
    }
    bumpTabWorkspaceRevision();
}

/** Update only the id while preserving a cached display name/role, if any. */
export function writeTabWorkspaceId(id: string): void {
    const current = readTabWorkspace();
    writeTabWorkspace({ ...(current ?? {}), id });
}

export function clearTabWorkspace(): void {
    storage()?.removeItem(STORAGE_KEY);
    // 清上下文不是清显示缓存：已提交路由若仍是指向 A，也不得让后续请求继续带 A。
    activeRouteWorkspaceId = null;
    bumpTabWorkspaceRevision();
}

/**
 * PLAN-0559: the old build stored the selected workspace in localStorage, which
 * every tab shares. Seed the per-tab value once, then remove the legacy key so a
 * second tab can never be dragged back to the first tab's workspace.
 */
export function migrateLegacyWorkspace(): void {
    const store = storage();
    if (!store) return;
    try {
        const legacyRaw = localStorage.getItem(LEGACY_KEY);
        if (!legacyRaw) return;
        if (!store.getItem(STORAGE_KEY)) {
            const legacy = JSON.parse(legacyRaw) as Partial<TabWorkspace> | null;
            if (legacy?.id) {
                store.setItem(STORAGE_KEY, JSON.stringify({ id: legacy.id, name: legacy.name }));
                bumpTabWorkspaceRevision();
            }
        }
        localStorage.removeItem(LEGACY_KEY);
    } catch {
        localStorage.removeItem(LEGACY_KEY);
    }
}
