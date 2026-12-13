/**
 * RBAC 读面的查询键与取数函数（唯一出处）。
 *
 * <p>`GET /bindings/instance` 目前被三处独立拉取：成员写护栏（`useOrgMemberGuards`）、
 * 成员抽屉的权限包段（`OrgMemberAccessSection`）、授权总览（`AuthorizationOverviewView`）。
 * 同一份数据拉三遍，写后面板之间还会各自过期 —— 这一个模块就是那条"同一资源只有一个键"的
 * 说法：谁先打开谁填缓存，后面的直接复用；写路径 `invalidateQueries({ queryKey: rbacQueryKeys.all })`
 * 一次失效全族。</p>
 */
import { api } from "../api";
import type { ApiBindingSet, ApiPreset } from "../api/preset";

export const rbacQueryKeys = {
    all: ["rbac"] as const,
    /** 实例级角色绑定（含 subjectId → roleId，成员护栏据此认出 SUPER_ADMIN）。 */
    instanceBindings: () => [...rbacQueryKeys.all, "instanceBindings"] as const,
    /** 实例作用域的角色预设目录（绑定行的 roleId → 预设名/原子）。 */
    presets: () => [...rbacQueryKeys.all, "presets"] as const,
    /** 工作区作用域的预设目录：键里带 workspaceId，两个工作区不会互相顶掉。 */
    presetsFor: (workspaceId: string) =>
        [...rbacQueryKeys.all, "presets", "workspace", workspaceId] as const,
};

export function fetchInstanceBindings(): Promise<ApiBindingSet> {
    return api.getBindings("instance");
}

export function fetchPresets(): Promise<ApiPreset[]> {
    return api.listPresets();
}

export function fetchPresetsFor(workspaceId: string): Promise<ApiPreset[]> {
    return api.listPresets(workspaceId);
}
