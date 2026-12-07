import type { Component } from "vue";
import { RESOURCE_DEFS, type ResourceId } from "./settingsIa";

/**
 * 资源 id → 页面宿主组件的**唯一**映射（PLAN-0773 M4-2 / task-210 从 `router/index.ts` 搬出）。
 *
 * <p>为什么搬家：工作区资源页（`/workspace/:id/resources`）要复用同一批视图组件，而
 * 「哪个 id 对应哪个组件」如果各写一份，新增资源时两处必然漂（一处漏了就是运行时 404 或
 * 空白页）。现在路由与工作区资源页**都从这里读**，映射只有一份。</p>
 *
 * <p>写成 `satisfies Record<ResourceId, ...>` 而不是 `Record<string, ...>`：漏一个资源
 * id 会在这里**类型报错**，而不是运行时才掉进 404 兜底。</p>
 *
 * <p>动态 `import()` 用显式表而不是拼路径：Vite 对变量形式的 `import()` 只有
 * 「前缀 + 后缀」的受限支持，拼错就是运行时 404；显式映射让 typecheck 能抓到漏项。</p>
 */
export type ResourceViewLoader = () => Promise<{ default: Component }>;

/**
 * Resources that own a stable `/:pk` detail route. This is intentionally
 * derived from the resource definitions rather than maintained as a second
 * handwritten list.
 */
export const RESOURCE_DETAIL_IDS: readonly ResourceId[] = RESOURCE_DEFS.filter(
    (def) => (def.gaps ?? []).length === 0,
).map((def) => def.id);

export function hasResourceDetail(id: ResourceId): boolean {
    return (RESOURCE_DETAIL_IDS as readonly string[]).includes(id);
}

export const RESOURCE_VIEWS = {
    credentials: () => import("../views/resources/CredentialsResourceView.vue"),
    mcp: () => import("../views/resources/McpResourceView.vue"),
    skills: () => import("../views/resources/SkillsResourceView.vue"),
    scratchpad: () => import("../features/scratchpad/pages/ScratchpadView.vue"),
    knowledge: () => import("../views/resources/KnowledgeResourceView.vue"),
    // task-1857 / D-2003: the primary built-in-tool surface is the schema-driven descriptor page.
    "tool-descriptors": () => import("../views/resources/ToolDescriptorsView.vue"),
    // Classification/approval shape remains a separate secondary surface.
    "tool-faces": () => import("../views/settings/ToolFacesView.vue"),
    // task-2085: config-backed request-template discovery; no entity detail route.
    "model-templates": () =>
        import("../features/resources/model-templates/ModelRequestTemplatesView.vue"),
    // task-2086: context-template discovery; the service remains the resolver.
    "context-templates": () =>
        import("../features/resources/context-templates/ContextTemplatesView.vue"),
} satisfies Record<ResourceId, ResourceViewLoader>;
