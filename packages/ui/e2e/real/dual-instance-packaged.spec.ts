import { expect, test, type APIRequestContext } from "@playwright/test";
import { Socket } from "node:net";

interface PackagedInstanceFixture {
    label: string;
    uiUrl: string;
    cpUrl: string;
    agentUrl: string;
    runtimeUrl: string;
    pgPort: number;
    token: string;
    workspaceId: string;
    sessionId: string;
    fileId: string;
}

const REQUIRED_DUAL_ENV = [
    "XIHE_E2E_DUAL_A_UI_URL",
    "XIHE_E2E_DUAL_A_CP_URL",
    "XIHE_E2E_DUAL_A_AGENT_URL",
    "XIHE_E2E_DUAL_A_RUNTIME_URL",
    "XIHE_E2E_DUAL_A_PG_PORT",
    "XIHE_E2E_DUAL_A_TOKEN",
    "XIHE_E2E_DUAL_A_WORKSPACE_ID",
    "XIHE_E2E_DUAL_A_SESSION_ID",
    "XIHE_E2E_DUAL_A_FILE_ID",
    "XIHE_E2E_DUAL_B_UI_URL",
    "XIHE_E2E_DUAL_B_CP_URL",
    "XIHE_E2E_DUAL_B_AGENT_URL",
    "XIHE_E2E_DUAL_B_RUNTIME_URL",
    "XIHE_E2E_DUAL_B_PG_PORT",
    "XIHE_E2E_DUAL_B_TOKEN",
    "XIHE_E2E_DUAL_B_WORKSPACE_ID",
    "XIHE_E2E_DUAL_B_SESSION_ID",
    "XIHE_E2E_DUAL_B_FILE_ID",
] as const;

const missingDualEnv = REQUIRED_DUAL_ENV.filter((key) => !process.env[key]?.trim());
const DUAL_FIXTURE_READY =
    process.env.XIHE_E2E_DUAL_INSTANCE === "1" && missingDualEnv.length === 0;
const DUAL_FIXTURE_MISSING =
    "dual-instance fixture absent: playwright.config.ts owns one baseURL/webServer and " +
    "the xhkit first-install runner owns one packaged instance per invocation. " +
    "This spec needs externally started A/B packaged stacks plus per-instance token, " +
    `workspace, session and file ids. Missing: ${missingDualEnv.join(", ") || "none"}. ` +
    "Set XIHE_E2E_DUAL_INSTANCE=1 after exporting the XIHE_E2E_DUAL_* fixture.";

function requiredEnv(name: string): string {
    const value = process.env[name]?.trim();
    if (!value) throw new Error(`missing ${name}`);
    return value;
}

function readInstance(prefix: "A" | "B"): PackagedInstanceFixture {
    const port = Number(requiredEnv(`XIHE_E2E_DUAL_${prefix}_PG_PORT`));
    if (!Number.isInteger(port) || port < 1 || port > 65_535) {
        throw new Error(`XIHE_E2E_DUAL_${prefix}_PG_PORT must be an integer port`);
    }
    return {
        label: prefix,
        uiUrl: requiredEnv(`XIHE_E2E_DUAL_${prefix}_UI_URL`).replace(/\/+$/, ""),
        cpUrl: requiredEnv(`XIHE_E2E_DUAL_${prefix}_CP_URL`).replace(/\/+$/, ""),
        agentUrl: requiredEnv(`XIHE_E2E_DUAL_${prefix}_AGENT_URL`).replace(/\/+$/, ""),
        runtimeUrl: requiredEnv(`XIHE_E2E_DUAL_${prefix}_RUNTIME_URL`).replace(/\/+$/, ""),
        pgPort: port,
        token: requiredEnv(`XIHE_E2E_DUAL_${prefix}_TOKEN`),
        workspaceId: requiredEnv(`XIHE_E2E_DUAL_${prefix}_WORKSPACE_ID`),
        sessionId: requiredEnv(`XIHE_E2E_DUAL_${prefix}_SESSION_ID`),
        fileId: requiredEnv(`XIHE_E2E_DUAL_${prefix}_FILE_ID`),
    };
}

function instanceHeaders(instance: PackagedInstanceFixture): Record<string, string> {
    return {
        Authorization: `Bearer ${instance.token}`,
        "X-Workspace-Id": instance.workspaceId,
    };
}

async function expectPortOpen(port: number): Promise<void> {
    await new Promise<void>((resolve, reject) => {
        const socket = new Socket();
        socket.setTimeout(5_000);
        socket.once("connect", () => {
            socket.destroy();
            resolve();
        });
        socket.once("timeout", () => {
            socket.destroy();
            reject(new Error(`TCP 127.0.0.1:${port} timed out`));
        });
        socket.once("error", reject);
        socket.connect(port, "127.0.0.1");
    });
}

async function expectNoForeignCors(
    request: APIRequestContext,
    url: string,
    foreignOrigin: string,
): Promise<void> {
    const response = await request.get(url, {
        headers: { Origin: foreignOrigin },
        failOnStatusCode: false,
    });
    expect(response.status(), `${url} returned ${await response.text()}`).toBeLessThan(500);
    const allowOrigin = response.headers()["access-control-allow-origin"];
    expect(allowOrigin, `${url} must not grant ${foreignOrigin}`).not.toBe("*");
    expect(allowOrigin, `${url} must not grant ${foreignOrigin}`).not.toBe(foreignOrigin);
}

test.describe.configure({ mode: "serial", retries: 0 });

test.describe("@host @packaged-dual task-2030 packaged A/B isolation", () => {
    test.skip(!DUAL_FIXTURE_READY, DUAL_FIXTURE_MISSING);

    test("A and B expose distinct healthy packaged origins and ports", async ({ request }) => {
        const a = readInstance("A");
        const b = readInstance("B");
        expect(a.uiUrl).not.toBe(b.uiUrl);
        expect(a.cpUrl).not.toBe(b.cpUrl);
        expect(a.agentUrl).not.toBe(b.agentUrl);
        expect(a.runtimeUrl).not.toBe(b.runtimeUrl);
        expect(a.pgPort).not.toBe(b.pgPort);

        for (const instance of [a, b]) {
            const ui = await request.get(`${instance.uiUrl}/`);
            expect(ui.status(), `${instance.label} UI: ${await ui.text()}`).toBe(200);
            const cp = await request.get(`${instance.cpUrl}/actuator/health`);
            expect(cp.status(), `${instance.label} CP: ${await cp.text()}`).toBe(200);
            const agent = await request.get(`${instance.agentUrl}/internal/v1/agent/health`, {
                failOnStatusCode: false,
            });
            expect(agent.status(), `${instance.label} Agent: ${await agent.text()}`).toBe(200);
            const runtime = await request.get(`${instance.runtimeUrl}/health`, {
                failOnStatusCode: false,
            });
            expect(runtime.status(), `${instance.label} Runtime: ${await runtime.text()}`).toBe(
                200,
            );
            await expectPortOpen(instance.pgPort);
        }
    });

    test("A origin receives no B CORS grant on cp/agent/runtime", async ({ request }) => {
        const a = readInstance("A");
        const b = readInstance("B");

        await expectNoForeignCors(request, `${b.uiUrl}/`, a.uiUrl);
        await expectNoForeignCors(request, `${b.cpUrl}/actuator/health`, a.uiUrl);
        await expectNoForeignCors(request, `${b.agentUrl}/internal/v1/agent/health`, a.uiUrl);
        await expectNoForeignCors(request, `${b.runtimeUrl}/health`, a.uiUrl);
    });

    test("A workspace, session and file ids fail closed on B", async ({ request }) => {
        const a = readInstance("A");
        const b = readInstance("B");

        const ownWorkspace = await request.get(`${a.cpUrl}/api/v1/workspaces/${a.workspaceId}`, {
            headers: instanceHeaders(a),
        });
        expect(ownWorkspace.status(), await ownWorkspace.text()).toBe(200);

        const foreignWorkspace = await request.get(
            `${b.cpUrl}/api/v1/workspaces/${a.workspaceId}`,
            { headers: instanceHeaders(b) },
        );
        expect([403, 404]).toContain(foreignWorkspace.status());

        const ownSession = await request.get(`${a.cpUrl}/api/v1/sessions/${a.sessionId}`, {
            headers: instanceHeaders(a),
        });
        expect(ownSession.status(), await ownSession.text()).toBe(200);

        const foreignSession = await request.get(`${b.cpUrl}/api/v1/sessions/${a.sessionId}`, {
            headers: instanceHeaders(b),
        });
        expect([403, 404]).toContain(foreignSession.status());

        const ownFile = await request.get(`${a.cpUrl}/api/v1/files/${a.fileId}`, {
            headers: instanceHeaders(a),
        });
        expect(ownFile.status(), await ownFile.text()).toBe(200);

        const foreignFile = await request.get(`${b.cpUrl}/api/v1/files/${a.fileId}`, {
            headers: instanceHeaders(b),
        });
        expect([403, 404]).toContain(foreignFile.status());
        expect(foreignFile.headers()["access-control-allow-origin"]).not.toBe("*");
        expect(foreignFile.headers()["access-control-allow-origin"]).not.toBe(a.uiUrl);
    });

    test("A file id remains readable after backup/restore and B data survives", async ({
        request,
    }) => {
        test.skip(
            process.env.XIHE_E2E_DUAL_RESTORE_COMPLETE !== "1",
            "external fixture must stop A, run launcher backup-v1 plus restore on A, restart A/B, " +
                "then set XIHE_E2E_DUAL_RESTORE_COMPLETE=1 and export the restored A file id",
        );
        const a = readInstance("A");
        const b = readInstance("B");
        expect(requiredEnv("XIHE_E2E_DUAL_A_RESTORED_FILE_ID")).toBe(a.fileId);

        const restoredAFile = await request.get(`${a.cpUrl}/api/v1/files/${a.fileId}`, {
            headers: instanceHeaders(a),
        });
        expect(restoredAFile.status(), await restoredAFile.text()).toBe(200);

        const survivingBFile = await request.get(`${b.cpUrl}/api/v1/files/${b.fileId}`, {
            headers: instanceHeaders(b),
        });
        expect(survivingBFile.status(), await survivingBFile.text()).toBe(200);
    });
});
