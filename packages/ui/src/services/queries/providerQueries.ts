/**
 * 模型服务目录的查询键与取数函数（唯一出处）。
 *
 * <p>`GET /provider-catalog`（提供方定义）与 `GET /api-input-types` 是**部署内静态目录**：
 * 一次会话里不该变，却被四个组件各自拉一遍（`AgentModelBindingFields`、
 * `useConfigLayerPanelsReads`、`useProviderConnections` 各一份，首个进入引导流程的还拉一次），
 * 面板一开就重复请求。静态目录用查询缓存而不是时间猜，写路径不涉及它们，所以按
 * `PROVIDER_CATALOG_STALE_MS` 长时间新鲜即可。</p>
 */
import { listApiInputTypes, listProviderCatalog } from "../providerConnectionService";
import type { ApiInputType, ProviderDefinition } from "../../types/providerConnection";

export const providerCatalogQueryKeys = {
    all: ["providerCatalog"] as const,
    /** 提供方定义（名称、支持的 apiType、默认基址等）。 */
    definitions: () => [...providerCatalogQueryKeys.all, "definitions"] as const,
    /** api-input-types 元数据（表单的 operation/字段声明）。 */
    apiInputTypes: () => [...providerCatalogQueryKeys.all, "apiInputTypes"] as const,
};

/** 静态目录的新鲜期：一次会话内不重取，刷新页面才重拉。 */
export const PROVIDER_CATALOG_STALE_MS = 5 * 60_000;

export async function fetchProviderDefinitions(): Promise<ProviderDefinition[]> {
    const response = await listProviderCatalog();
    return response.providers ?? [];
}

export async function fetchApiInputTypes(): Promise<ApiInputType[]> {
    const response = await listApiInputTypes();
    return response.types ?? [];
}
