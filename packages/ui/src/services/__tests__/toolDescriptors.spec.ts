import { beforeEach, describe, expect, it, vi } from "vitest";

import type * as toolService from "../toolDescriptors";
import type * as apiModule from "../../composables/api";

const requestMock = vi.hoisted(() =>
    vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
);
const workspaceHeadersMock = vi.hoisted(() =>
    vi.fn<(workspaceId: string | null | undefined) => Record<string, string>>(),
);

vi.mock("../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return { ...actual, request: requestMock, workspaceHeaders: workspaceHeadersMock };
});

const descriptor = {
    id: "execute_command",
    displayName: "execute_command",
    description: "Run a command.",
    source: "RUNTIME",
    parameterSchema: { type: "object", properties: { timeout: { type: "integer" } } },
    instanceDefaults: {},
    hardBounds: {},
    configurableLevels: ["instance", "workspace", "session"],
    capabilityAtom: "action:exec",
    enabled: true,
    revision: 1,
    layers: [],
    effectiveValues: {},
} satisfies toolService.ToolDescriptorView;

const WORKSPACE_ID = "workspace-1";
const SESSION_ID = "session-1";
const HEADERS = { "X-Workspace-Id": WORKSPACE_ID };

beforeEach(() => {
    requestMock.mockReset();
    workspaceHeadersMock.mockReset();
    workspaceHeadersMock.mockReturnValue(HEADERS);
});

describe("tool descriptor client", () => {
    it("reads workspace descriptors with the workspace header", async () => {
        const { listWorkspaceToolDescriptors } = await import("../toolDescriptors");
        requestMock.mockResolvedValue([descriptor]);

        await listWorkspaceToolDescriptors(WORKSPACE_ID);

        expect(requestMock).toHaveBeenCalledWith(
            `/workspaces/${WORKSPACE_ID}/tools`,
            expect.objectContaining({ headers: HEADERS }),
        );
    });

    it("writes the workspace surface under /workspaces/{id}/tools/{toolId}", async () => {
        const { putWorkspaceTool } = await import("../toolDescriptors");
        requestMock.mockResolvedValue(descriptor);

        await putWorkspaceTool(WORKSPACE_ID, "execute_command", {
            values: { timeout: 10 },
            bounds: { timeout: { min: 1, max: 30 } },
        });

        expect(requestMock).toHaveBeenCalledWith(
            `/workspaces/${WORKSPACE_ID}/tools/execute_command`,
            expect.objectContaining({ method: "PUT", headers: HEADERS }),
        );
    });

    it("reads session descriptors with workspace context", async () => {
        const { listSessionToolDescriptors } = await import("../toolDescriptors");
        requestMock.mockResolvedValue([descriptor]);

        await listSessionToolDescriptors(SESSION_ID, WORKSPACE_ID);

        expect(requestMock).toHaveBeenCalledWith(
            `/sessions/${SESSION_ID}/tools`,
            expect.objectContaining({ headers: HEADERS }),
        );
    });

    it("writes session values only, without inventing bounds", async () => {
        const { putSessionTool } = await import("../toolDescriptors");
        requestMock.mockResolvedValue(descriptor);

        await putSessionTool(SESSION_ID, "execute_command", {
            body: { values: { timeout: 12 } },
            workspaceId: WORKSPACE_ID,
        });

        const [path, options] = requestMock.mock.calls.at(-1) ?? [];
        expect(path).toBe(`/sessions/${SESSION_ID}/tools/execute_command`);
        expect(options).toMatchObject({ method: "PUT", headers: HEADERS });
        expect(JSON.parse(String(options?.body))).toEqual({ values: { timeout: 12 } });
    });
});
