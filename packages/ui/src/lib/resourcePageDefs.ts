import type { ResourceDef } from "./settingsIa";

/**
 * task-1686：内置工具不是资源实体，但它是资源区「工具」组里的一个**可编辑面**。
 *
 * <p>单独定义、不塞进 `RESOURCE_DEFS`：后者回答「有资源实体的资源」，被
 * `resourceGroups()`、资源详情路由与工作区资源页共同消费；把工具分类塞进去会让
 * 「四个资源 × 层」的实体矩阵凭空多出一格，也会给一个没有 `:pk` 详情面的 id 注册详情路由。
 * 本定义只供资源模块的**导航与页面宿主**使用（`resourceNavGroups()` / `resourceDef()`）。</p>
 *
 * <p>descriptor 详情有三层配置：实例定义默认值与硬边界，工作区只能收紧，会话只写
 * 实际值。资源页本身承载 INSTANCE / WORKSPACE 两层入口；会话入口由会话配置面板
 * 复用同一组件。`tool-faces` 只是分类/审批形状的次级页，不承载运行参数。</p>
 */
export const BUILTIN_TOOLS_RESOURCE_DEF = {
    id: "tool-descriptors",
    labelKey: "settings.builtInTools",
    navGroup: "tools",
    // task-2199 / WUI-021: the resource area is the platform-level entry. Workspace
    // editing has its own explicit entry in WorkspaceResourcesView; do not infer a
    // workspace from whichever tab happens to be open here.
    layerRules: [{ layer: "INSTANCE" }],
    defaultLayer: "INSTANCE",
} satisfies ResourceDef;

/**
 * task-1857: tool classification stays reachable as a secondary page. It is not a second
 * descriptor surface and does not own runtime parameter values.
 */
export const TOOL_FACES_RESOURCE_DEF = {
    id: "tool-faces",
    labelKey: "settings.builtInToolsClassification",
    navGroup: "tools",
    layerRules: [{ layer: "INSTANCE" }],
    defaultLayer: "INSTANCE",
} satisfies ResourceDef;

/**
 * task-2085: model request templates are config-backed, not a new entity table.
 * The page is a resource-area host for discovery and projection only.
 */
export const MODEL_TEMPLATES_RESOURCE_DEF = {
    id: "model-templates",
    labelKey: "resources.modelTemplates.navLabel",
    navGroup: "resources",
    layerRules: [{ layer: "USER" }],
    defaultLayer: "USER",
} satisfies ResourceDef;

/**
 * task-2199 / WUI-033: agent templates are reusable versioned resources, not instance
 * runtime parameters. They live in the resource area; the settings page keeps only the
 * runtime thresholds and default-principal form.
 */
export const AGENT_TEMPLATES_RESOURCE_DEF = {
    id: "agent-templates",
    labelKey: "resources.agentTemplates.navLabel",
    navGroup: "resources",
    layerRules: [{ layer: "USER" }, { layer: "INSTANCE" }],
    defaultLayer: "USER",
} satisfies ResourceDef;
