import { beforeEach, describe, expect, it, vi } from "vitest";
import { createPinia, setActivePinia } from "pinia";
import { useAuditInstanceStore } from "../auditInstance";
import { api } from "../../composables/api";
import type * as apiModule from "../../composables/api";
import type { AuditInstanceListResponse } from "../../types/auditInstance";

vi.mock("../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: { ...actual.api, listAuditInstance: vi.fn<typeof apiModule.api.listAuditInstance>() },
    };
});

const page = (overrides: Partial<AuditInstanceListResponse> = {}): AuditInstanceListResponse => ({
    entries: [],
    page: 0,
    size: 20,
    totalElements: 0,
    totalPages: 0,
    ...overrides,
});

beforeEach(() => {
    setActivePinia(createPinia());
    vi.clearAllMocks();
});

describe("audit instance store", () => {
    it("loads pages, applies filters and paginates within the returned bounds", async () => {
        const store = useAuditInstanceStore();
        vi.mocked(api.listAuditInstance)
            .mockResolvedValueOnce(
                page({
                    entries: [
                        {
                            entryType: "audit_log",
                            id: "a1",
                            action: "instance_owner_assigned",
                            resourceType: "instance_owner",
                            resourceId: null,
                            actorUserId: null,
                            createdAt: null,
                            source: "audit_logs",
                            requestId: "req-a1",
                        },
                    ],
                    totalElements: 3,
                    totalPages: 2,
                }),
            )
            .mockResolvedValueOnce(page({ page: 1, totalElements: 3, totalPages: 2 }));

        await store.load({ page: 0, size: 20 });

        expect(api.listAuditInstance).toHaveBeenCalledWith({ page: 0, size: 20 });
        expect(store.entries[0]?.id).toBe("a1");
        expect(store.totalPages).toBe(2);
        expect(store.totalElements).toBe(3);

        await store.load({ page: 1, size: 20 });
        expect(store.page).toBe(1);
    });

    it("normalises a cursor that lands past the new last page", async () => {
        const store = useAuditInstanceStore();
        vi.mocked(api.listAuditInstance)
            .mockResolvedValueOnce(page({ page: 1, totalElements: 36, totalPages: 2 }))
            .mockResolvedValueOnce(page({ entries: [], page: 1, totalElements: 0, totalPages: 0 }));

        await store.load({ page: 1, size: 20 });
        expect(store.page).toBe(1);

        // Simulates a filter applied while the ledger was on page 2: the backend answers with a
        // page index no longer reachable. The UI must fall back to the only page that exists.
        await store.load({ page: 1, size: 20, action: "does-not-exist" });
        expect(store.entries).toHaveLength(0);
        expect(store.totalPages).toBe(0);
        expect(store.page).toBe(0);
    });

    it("clears the page and surfaces errors", async () => {
        const store = useAuditInstanceStore();
        vi.mocked(api.listAuditInstance).mockRejectedValue(new Error("503 unavailable"));

        await store.load({ page: 0, size: 20 });

        expect(store.entries).toHaveLength(0);
        expect(store.error?.message).toBe("503 unavailable");
        expect(store.loading).toBe(false);
    });
});
