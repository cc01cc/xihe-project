/**
 * 提供方静态目录：**并发去重 + 会话内复用 + 失效后重取**。
 *
 * `GET /provider-catalog` 原先被四个组件各自拉一遍（智能体模型绑定、层×域面板读面、provider
 * hub 连接面板、首次引导），面板一开就重复请求，且没有任何缓存。判据只看请求计数 ——
 * 这是缓存类改动唯一能证明「真的没有多发请求」的口径。
 */
import { beforeEach, describe, expect, it, vi } from "vitest";
import { createQueryClient } from "../../lib/queryClient";
import {
    PROVIDER_CATALOG_STALE_MS,
    fetchApiInputTypes,
    fetchProviderDefinitions,
    providerCatalogQueryKeys,
} from "../queries/providerQueries";

const CATALOG_PATH = "/api/v1/provider-catalog";
const API_INPUT_TYPES_PATH = "/api/v1/api-input-types";

let calls: string[] = [];

function mockFetch() {
    calls = [];
    vi.spyOn(globalThis, "fetch").mockImplementation((input) => {
        const raw =
            typeof input === "string" ? input : input instanceof URL ? input.href : input.url;
        const url = new URL(raw, "http://localhost");
        calls.push(url.pathname);
        const body =
            url.pathname === API_INPUT_TYPES_PATH
                ? { types: [{ id: "openai", operation: "chat" }] }
                : { providers: [{ id: "openai", name: "OpenAI" }] };
        return Promise.resolve(
            new Response(JSON.stringify(body), {
                status: 200,
                headers: { "content-type": "application/json" },
            }),
        );
    });
}

describe("提供方静态目录：共享查询键", () => {
    let client: ReturnType<typeof createQueryClient>;

    beforeEach(() => {
        mockFetch();
        client = createQueryClient();
    });

    it("两个面板并发取目录只发 1 个请求", async () => {
        const options = {
            queryKey: providerCatalogQueryKeys.definitions(),
            queryFn: fetchProviderDefinitions,
            staleTime: PROVIDER_CATALOG_STALE_MS,
        };
        const [first, second] = await Promise.all([client.query(options), client.query(options)]);

        expect(calls.filter((path) => path === CATALOG_PATH)).toHaveLength(1);
        expect(first).toEqual(second);
    });

    it("新鲜期内再取不发请求；失效之后重取一次", async () => {
        const options = {
            queryKey: providerCatalogQueryKeys.definitions(),
            queryFn: fetchProviderDefinitions,
            staleTime: PROVIDER_CATALOG_STALE_MS,
        };
        await client.query(options);
        const afterFirst = calls.filter((path) => path === CATALOG_PATH).length;

        await client.query(options);
        expect(calls.filter((path) => path === CATALOG_PATH)).toHaveLength(afterFirst);

        await client.invalidateQueries({ queryKey: providerCatalogQueryKeys.all });
        await client.query(options);
        expect(calls.filter((path) => path === CATALOG_PATH)).toHaveLength(afterFirst + 1);
    });

    it("api-input-types 走同族键，与目录互不串键", async () => {
        await Promise.all([
            client.query({
                queryKey: providerCatalogQueryKeys.definitions(),
                queryFn: fetchProviderDefinitions,
                staleTime: PROVIDER_CATALOG_STALE_MS,
            }),
            client.query({
                queryKey: providerCatalogQueryKeys.apiInputTypes(),
                queryFn: fetchApiInputTypes,
                staleTime: PROVIDER_CATALOG_STALE_MS,
            }),
        ]);

        expect(calls).toEqual([CATALOG_PATH, API_INPUT_TYPES_PATH]);
    });
});
