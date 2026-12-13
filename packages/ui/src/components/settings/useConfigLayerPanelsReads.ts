/**
 * 配置面板的**读面预取**：user 层覆盖数据、model-config 合并读面、按域生效值、Provider 目录。
 *
 * <p>从 `ConfigLayerPanels.vue` 抽出。三条纪律在原文里就写好了，这里是同一套实现的搬家：
 * ① 按 key/域 inflight 去重；② 结果写回 store 的既有缓存（`mergedConfig`），不引入第二份状态；
 * ③ **失败不画** —— 「不知道」不能渲染成「没有」（覆盖徽标 / 生效值 / 凭据标注都按这条）。</p>
 */
import { ref } from "vue";
import { useQueryClient } from "@tanstack/vue-query";
import { useConfigStore, type ConfigLayer } from "../../stores/config";
import { logger } from "../../lib/logger";
import {
    PROVIDER_CATALOG_STALE_MS,
    fetchProviderDefinitions,
    providerCatalogQueryKeys,
} from "../../services/queries/providerQueries";
import type { ProviderDefinition } from "../../types/providerConnection";
import { flattenEffective } from "./configLayerPanelDerive";
import { CONTEXT_POLICY_DOMAIN } from "./contextPolicyForm";

export interface ReadOptions {
    /** 当前层（getter，保持 props 的响应式）。 */
    layer: () => ConfigLayer;
    /** 当前要渲染的域清单（getter）。 */
    visibleDomains: () => readonly string[];
}

/** 完全走专用面板、没有通用下拉的域：不预取（embedding 由自己的面板负责）。 */
const NO_GENERIC_SELECT_DOMAINS: ReadonlySet<string> = new Set(["embedding"]);

export function useConfigLayerPanelsReads(options: ReadOptions) {
    const configStore = useConfigStore();

    /**
     * 实例层「被个人层覆盖」徽标的数据面：user 层与实例层同域同键都有行 ⇒ 实例默认值对该用户不生效。
     *
     * <p>为什么失败时不画徽标：userEntries 为 undefined 表示「不知道」；把「不知道」画成
     * 「没有覆盖」正是本卡要修的缺陷类（用户改了用户层，实例页却看不出被覆盖）。</p>
     */
    const userLayerLoaded = ref(false);
    let userLayerInFlight: Promise<void> | null = null;

    async function ensureUserLayerLoaded(): Promise<void> {
        if (userLayerLoaded.value) return;
        userLayerInFlight ??= configStore
            .loadLayerDomains("user")
            .then(
                () => {
                    userLayerLoaded.value = true;
                },
                (e: unknown) => {
                    logger.warn("user layer prefetch failed, override badges stay hidden", e);
                },
            )
            .finally(() => {
                userLayerInFlight = null;
            });
        await userLayerInFlight;
    }

    /** 只在实例层用得上：用户层自己看自己没有「被覆盖」可言。 */
    function userEntriesFor(domain: string): Record<string, string> | undefined {
        if (options.layer() !== "instance" || !userLayerLoaded.value) return undefined;
        return configStore.layerConfig.user[domain] ?? {};
    }

    /**
     * the provider list comes from the CP catalog; the builtin
     * list is only the offline fallback (its own comment declares the catalog as
     * the authoritative source).
     */
    const catalogProviders = ref<ProviderDefinition[]>([]);

    // 静态目录：走共享查询键，多个设置面板同时打开只请求一次；失败仍退化为空 = 内建兜底。
    const queryClient = useQueryClient();
    async function loadProviderCatalog(): Promise<void> {
        try {
            catalogProviders.value = await queryClient.query({
                queryKey: providerCatalogQueryKeys.definitions(),
                queryFn: fetchProviderDefinitions,
                staleTime: PROVIDER_CATALOG_STALE_MS,
            });
        } catch (e) {
            logger.warn("Provider catalog load failed, using builtin fallback", e);
            catalogProviders.value = [];
        }
    }

    /**
     * 消费层（非实例层）展示实例模型时的凭据标注读面：`model-config` 合并值 + 连接清单。
     *
     * <p>标注要的两个读面在本页**不一定已加载** —— SettingsDomainView 只调
     * `loadLayerDomains(layer)`，不调 `loadAllDomains` ⇒ `mergedConfig` 可能是空的，
     * 判据就会恒假、标注永远不出现。按同一纪律补一次：inflight 去重 + **失败不画标注**。</p>
     */
    const ownCredentialFacesLoaded = ref(false);
    let ownCredentialInFlight: Promise<void> | null = null;

    async function ensureOwnCredentialFaces(): Promise<void> {
        if (options.layer() === "instance" || ownCredentialFacesLoaded.value) return;
        ownCredentialInFlight ??= Promise.all([
            configStore.fetchDomain("model-config").then((entries) => {
                configStore.mergedConfig["model-config"] = entries;
            }),
            configStore.loadProviderConnections(),
        ])
            .then(
                () => {
                    ownCredentialFacesLoaded.value = true;
                },
                (e: unknown) => {
                    logger.warn(
                        "model-config merged/connections prefetch failed, credential note stays hidden",
                        e,
                    );
                },
            )
            .finally(() => {
                ownCredentialInFlight = null;
            });
        await ownCredentialInFlight;
    }

    /**
     * **生效值**读面（`GET /config/{domain}` 合并结果），按域补一次。
     *
     * <p>设置页只调 `loadLayerDomains(layer)`，而层读面**只含显式覆盖行** ⇒ 没有本层行的键在下拉里
     * 一片空白：用户看不出继承了什么，也看不出这个域到底配没配。</p>
     */
    const effectiveByDomain = ref<Record<string, Record<string, string>>>({});
    const effectiveInFlight = new Set<string>();

    async function ensureEffective(domain: string): Promise<void> {
        if (effectiveByDomain.value[domain] || effectiveInFlight.has(domain)) return;
        if (NO_GENERIC_SELECT_DOMAINS.has(domain)) return;
        const cached = configStore.mergedConfig[domain];
        if (cached) {
            effectiveByDomain.value = {
                ...effectiveByDomain.value,
                [domain]: flattenEffective(domain, cached),
            };
            return;
        }
        effectiveInFlight.add(domain);
        try {
            const entries = await configStore.fetchDomain(domain);
            configStore.mergedConfig[domain] = entries;
            effectiveByDomain.value = {
                ...effectiveByDomain.value,
                [domain]: flattenEffective(domain, entries),
            };
        } catch (e: unknown) {
            logger.warn(`config ${domain} merged read failed, effective value stays unlabelled`, e);
        } finally {
            effectiveInFlight.delete(domain);
        }
    }

    /**
     * 传给 `ConfigDomainPanel` 的生效值：`undefined` = 还没拿到（未加载 / 失败 / 无此面板），
     * 面板据此维持旧渲染；空对象 = 拿到了但该域没有任何生效值，面板显示「未设置」而不是空白。
     */
    function effectiveFor(domain: string): Record<string, string> | undefined {
        return effectiveByDomain.value[domain];
    }

    /** context-policy 合并读面额外要展平的域常量（保留导出，供调用方做同域判断）。 */
    const CONTEXT_POLICY = CONTEXT_POLICY_DOMAIN;

    return {
        ensureUserLayerLoaded,
        userEntriesFor,
        catalogProviders,
        loadProviderCatalog,
        ensureOwnCredentialFaces,
        ownCredentialFacesLoaded,
        ensureEffective,
        effectiveFor,
        CONTEXT_POLICY,
    };
}
