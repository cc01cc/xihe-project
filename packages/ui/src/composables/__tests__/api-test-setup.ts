import { beforeEach, afterEach, vi } from "vitest";
import { resetActiveRouteWorkspaceId } from "../../lib/workspaceContext";
export let fetchSpy: ReturnType<typeof vi.spyOn>;
export const TEST_PASSWORD = `ui-test-${globalThis.crypto.randomUUID()}`,
    INVALID_PASSWORD = `ui-invalid-${globalThis.crypto.randomUUID()}`,
    APPROVAL_ID = "11111111-1111-4111-8111-111111111111",
    APPROVAL_ID_2 = "22222222-2222-4222-8222-222222222222",
    RUN_ID = "33333333-3333-4333-8333-333333333333",
    RUN_ID_2 = "44444444-4444-4444-8444-444444444444",
    SESSION_ID = "55555555-5555-4555-8555-555555555555",
    WORKSPACE_ID = "66666666-6666-4666-8666-666666666666";
export function setupApiTests(): void {
    beforeEach(() => {
        localStorage.clear();
        sessionStorage.clear();
        resetActiveRouteWorkspaceId();
        fetchSpy = vi.spyOn(globalThis, "fetch");
    });
    afterEach(() => fetchSpy.mockRestore());
}
