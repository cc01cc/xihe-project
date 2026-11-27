import { describe, it, expect, beforeEach, afterEach } from "vitest";
import { api } from "../../api";

/**
 * D-1961 D1 end-to-end evidence at the wire level.
 *
 * <p>The dialog-side unit test proves the component PASSES `acknowledgeNoIsolation`; this spec proves
 * the API layer PUTS IT ON THE REQUEST BODY — and only for {@code windows-host}. It intercepts
 * {@code fetch}, so the assertion reads the serialized body原文, not the function arguments.</p>
 */
describe("createWorkspace body / acknowledgeNoIsolation (D-1961 D1)", () => {
    const realFetch = globalThis.fetch;
    let captured: { url: string; body: unknown }[];

    beforeEach(() => {
        captured = [];
        globalThis.fetch = (async (input: RequestInfo | URL, init?: RequestInit) => {
            captured.push({
                url: String(input),
                body: init?.body ? JSON.parse(String(init.body)) : null,
            });
            return new Response(JSON.stringify({ id: "ws-1", name: "W" }), {
                status: 201,
                headers: { "content-type": "application/json" },
            });
        }) as typeof fetch;
    });

    afterEach(() => {
        globalThis.fetch = realFetch;
    });

    it("sends acknowledgeNoIsolation:true for windows-host", async () => {
        await api.createWorkspace({
            name: "Host",
            storageMode: "direct_attach",
            roots: [{ path: "H:/tmp/ws" }],
            executionMode: "windows-host",
            acknowledgeNoIsolation: true,
        });

        expect(captured).toHaveLength(1);
        const body = captured[0]!.body as Record<string, unknown>;
        expect(body.executionMode).toBe("windows-host");
        expect(body.acknowledgeNoIsolation).toBe(true);
    });

    it("omits the field entirely for windows-mxc", async () => {
        await api.createWorkspace({
            name: "Mxc",
            storageMode: "direct_attach",
            roots: [{ path: "H:/tmp/ws" }],
            executionMode: "windows-mxc",
            // Deliberately passed: the API layer must still keep it off the body.
            acknowledgeNoIsolation: false,
        });

        const body = captured[0]!.body as Record<string, unknown>;
        expect(body.executionMode).toBe("windows-mxc");
        expect(Object.prototype.hasOwnProperty.call(body, "acknowledgeNoIsolation")).toBe(false);
    });
});
