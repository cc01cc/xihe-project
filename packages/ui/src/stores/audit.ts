import { ref } from "vue";
import { defineStore } from "pinia";
import { api } from "@/composables/api";
import type { AuditEntry, AuditEntryDetail, AuditEntryType, AuditListFilters } from "@/types";

/**
 * Audit read state.
 *
 * Reads the four-domain audit surface (`/api/v1/audit/entries*`) instead of the
 * legacy ledger routes; `load` owns the list (entries/paging/error), `loadDetail`
 * owns one entry's timeline. Responses of a superseded request are dropped so a
 * slow older call can never overwrite a newer filter result.
 */
export const useAuditStore = defineStore("audit", () => {
    const entries = ref<AuditEntry[]>([]),
        selectedDetail = ref<AuditEntryDetail | null>(null),
        page = ref(0),
        size = ref(20),
        totalElements = ref(0),
        totalPages = ref(0),
        loading = ref(false),
        detailLoading = ref(false),
        error = ref<Error | null>(null);

    let requestToken = 0,
        detailToken = 0;

    async function load(filters: AuditListFilters = {}) {
        const token = ++requestToken;
        loading.value = true;
        error.value = null;
        try {
            const result = await api.listAuditEntries({
                page: page.value,
                size: size.value,
                ...filters,
            });
            if (token !== requestToken) return;
            entries.value = result.entries;
            page.value = result.page;
            size.value = result.size;
            totalElements.value = result.totalElements;
            totalPages.value = result.totalPages;
        } catch (e) {
            if (token !== requestToken) return;
            entries.value = [];
            // task-168（F-18）：保留原始 cause（含 ApiError.problem），错误面自行做缺口/本地化换算。
            error.value = e instanceof Error ? e : new Error(String(e));
        } finally {
            if (token === requestToken) loading.value = false;
        }
    }

    /**
     * task-2183：就近面板要同时展示会话内的 `chat_run` / `mcp_invocation` / `approval`。
     *
     * <p>不把三次 `load` 串起来：那样后一次会覆盖前一次的结果。这里每个类型各取一页
     * （`page=0`），在 store 内合成一个**只读展示集**；`load` 的单类型分页语义保持不变，
     * 设置页仍按它自己的筛选逐页读。</p>
     *
     * <p>类型列表由调用方给出，store 不猜面板语义；任一类型失败即整块失败，
     * 由面板按「加载失败 / 无权限」区分，空集合仍是 `200 + []`。</p>
     */
    async function loadTypes(filters: AuditListFilters, types: readonly AuditEntryType[]) {
        const token = ++requestToken;
        loading.value = true;
        error.value = null;
        try {
            const pages = await Promise.all(
                types.map((type) =>
                    api.listAuditEntries({
                        ...filters,
                        type,
                        page: 0,
                        size: size.value,
                    }),
                ),
            );
            if (token !== requestToken) return;
            entries.value = pages
                .flatMap((result) => result.entries)
                .sort((left, right) => {
                    const l = left.createdAt ?? "";
                    const r = right.createdAt ?? "";
                    return r.localeCompare(l) || right.id.localeCompare(left.id);
                });
            page.value = 0;
            totalElements.value = pages.reduce((sum, result) => sum + result.totalElements, 0);
            totalPages.value = pages.reduce((max, result) => Math.max(max, result.totalPages), 0);
        } catch (e) {
            if (token !== requestToken) return;
            entries.value = [];
            error.value = e instanceof Error ? e : new Error(String(e));
        } finally {
            if (token === requestToken) loading.value = false;
        }
    }

    async function loadDetail(type: AuditEntryType, id: string) {
        const token = ++detailToken;
        detailLoading.value = true;
        error.value = null;
        try {
            const detail = await api.getAuditEntry(type, id);
            if (token !== detailToken) return;
            selectedDetail.value = detail;
        } catch (e) {
            if (token !== detailToken) return;
            selectedDetail.value = null;
            // task-168（F-18）：保留原始 cause（含 ApiError.problem），错误面自行做缺口/本地化换算。
            error.value = e instanceof Error ? e : new Error(String(e));
        } finally {
            if (token === detailToken) detailLoading.value = false;
        }
    }

    function clearDetail() {
        detailToken++;
        selectedDetail.value = null;
        detailLoading.value = false;
    }

    return {
        entries,
        selectedDetail,
        page,
        size,
        totalElements,
        totalPages,
        loading,
        detailLoading,
        error,
        load,
        loadTypes,
        loadDetail,
        clearDetail,
    };
});
