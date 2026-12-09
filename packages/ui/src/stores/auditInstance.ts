import { ref } from "vue";
import { defineStore } from "pinia";
import { api } from "@/composables/api";
import type { AuditInstanceEntry, AuditInstanceListFilters } from "@/types/auditInstance";

/**
 * task-2182: state for the instance audit ledger (`GET /api/v1/audit/instance`).
 *
 * <p>This is a separate store from `audit.ts` on purpose: the latter keeps the session/MCP
 * four-domain view (`/audit/entries`, `v_audit_entries`) unchanged. Superseded responses are
 * dropped, same as the existing audit store, so a slow older page cannot overwrite a newer one.</p>
 */
export const useAuditInstanceStore = defineStore("auditInstance", () => {
    const entries = ref<AuditInstanceEntry[]>([]),
        page = ref(0),
        size = ref(20),
        totalElements = ref(0),
        totalPages = ref(0),
        loading = ref(false),
        error = ref<Error | null>(null);

    let requestToken = 0;

    async function load(filters: AuditInstanceListFilters = {}) {
        const token = ++requestToken;
        loading.value = true;
        error.value = null;
        try {
            const result = await api.listAuditInstance({
                page: page.value,
                size: size.value,
                ...filters,
            });
            if (token !== requestToken) return;
            entries.value = result.entries;
            size.value = result.size;
            totalElements.value = result.totalElements;
            totalPages.value = result.totalPages;
            // task-2182: a filter change can land past the new last page. Normalise the cursor
            // to the server's real bound so the footer never renders `2 / 1` or `2 / 0`.
            page.value = result.totalPages === 0 ? 0 : Math.min(result.page, result.totalPages - 1);
        } catch (e) {
            if (token !== requestToken) return;
            entries.value = [];
            error.value = e instanceof Error ? e : new Error(String(e));
        } finally {
            if (token === requestToken) loading.value = false;
        }
    }

    return { entries, page, size, totalElements, totalPages, loading, error, load };
});
