import type { ComputedRef, InjectionKey } from "vue";

/**
 * 工作台当前页签作用域（workspace + session）。
 *
 * 主栏与右栏是两棵很深的组件树；把 scope 放进 provide 后，右栏 `WorkspaceDock` 内部的
 * `WorkspaceContainerTabs` 不需要再加第二套 prop 透传链。单元测试可以直接 provide 一个
 * computed，产品路径由 `WorkspaceWorkbench` 提供。
 */
export const WORKBENCH_SCOPE_KEY: InjectionKey<ComputedRef<string>> = Symbol("xh-workbench-scope");
