// timeout-exempt: long E2E step(s) reviewed in task-252 (LONG_TIMEOUT_MS, default 30 s)
/**
 * host-E2E fixtures for Agent templates after task-1914 / D-2013.
 *
 * The retired `agent-config` keys (`presets`/`templates`) are gone and the CP answers
 * `410 AGENT_TEMPLATE_CONFIG_RETIRED`; templates are created through
 * `POST /api/v1/agent-templates` instead.
 *
 * `AgentTemplateCrudService.requirePresetInScope` requires the referenced preset to live in the
 * **same** scope as the template, but the CP exposes no HTTP write face for
 * `agent_template_presets` (only `AgentTemplatePresetRepository`; `rg -n "agent_template_presets"
 * packages/control-plane/src/main/java` finds no controller, and the settings UI writes templates,
 * never presets). A clean install therefore has no user-scope preset row for a freshly registered
 * user, so a fixture must seed one directly.
 *
 * Direct `psql` seeding follows the established isolated-stack fixture convention
 * (`plan0630-delegation-walkthrough.spec.ts` seeds `grants` the same way). This is fixture-only:
 * product installs cannot reach this path, and the template itself is created through the public
 * contract so scope authorization, name uniqueness and audit rows are the real ones.
 */
import { execFileSync } from "node:child_process";
import { randomUUID } from "node:crypto";
import { expect, type APIRequestContext } from "@playwright/test";

import { CP_URL } from "./journey";
import { LONG_TIMEOUT_MS } from "../../timeouts";

export type TemplateAtom = { actionClass: string; resource?: string };

export type SeedTemplateOptions = {
    /** Caller's user id; both the preset and the template live in the caller's user scope. */
    userId: string;
    name: string;
    description?: string;
    systemPrompt: string;
    toolMode?: "none" | "workspace";
    /** Former template `provider` + `model`, which V280 stores as `model_intent`. */
    modelIntent?: { provider?: string; model?: string };
    presetName?: string;
    presetPermissions: TemplateAtom[];
};

function escapeSqlLiteral(value: string): string {
    return value.replaceAll("'", "''");
}

/** Isolated PostgreSQL access; `docker exec psql` is the host-E2E fixture convention. */
export function psqlIsolated(sql: string): string {
    const container = process.env.XIHE_E2E_PG_CONTAINER,
        database = process.env.XIHE_E2E_PG_DATABASE,
        dbUser = process.env.XIHE_E2E_PG_USER;
    if (!container || !database || !dbUser) {
        throw new Error(
            "isolated PostgreSQL fixture metadata is unavailable; run through packages/xhkit/src/e2e-host.mts",
        );
    }
    return execFileSync(
        process.platform === "win32" ? "docker.exe" : "docker",
        ["exec", container, "psql", "-X", "-A", "-t", "-U", dbUser, "-d", database, "-c", sql],
        { encoding: "utf8", timeout: LONG_TIMEOUT_MS, windowsHide: true },
    ).trim();
}

/**
 * Inserts one user-scope `agent_template_presets` row. See the file header for why this is a
 * direct insert rather than a product call.
 */
export function seedUserTemplatePreset(
    userId: string,
    presetName: string,
    permissions: TemplateAtom[],
): string {
    const presetId = randomUUID(),
        permissionJson = escapeSqlLiteral(
            JSON.stringify(
                permissions.map((atom) =>
                    atom.resource === undefined
                        ? { actionClass: atom.actionClass }
                        : { actionClass: atom.actionClass, resource: atom.resource },
                ),
            ),
        );
    psqlIsolated(
        `INSERT INTO agent_template_presets (id, scope, scope_id, preset_id, name, permissions)
         VALUES (gen_random_uuid(), 'user', '${escapeSqlLiteral(userId)}'::uuid,
                 '${presetId}'::uuid, '${escapeSqlLiteral(presetName)}', '${permissionJson}'::jsonb)
         ON CONFLICT (scope, scope_id, preset_id) DO NOTHING`,
    );
    return presetId;
}

/**
 * Creates a user-scope preset row plus a user-scope template through the public contract.
 * Returns the server-assigned template id — callers pass it to `POST /api/v1/agent-principals`,
 * exactly as the settings UI does.
 */
export async function seedUserAgentTemplate(
    request: APIRequestContext,
    headers: Record<string, string>,
    options: SeedTemplateOptions,
): Promise<{ templateId: string; presetId: string }> {
    const {
        userId,
        name,
        description = "Isolated Agent principal fixture for host E2E",
        systemPrompt,
        toolMode = "workspace",
        modelIntent,
        presetPermissions,
    } = options;
    const presetId = seedUserTemplatePreset(
        userId,
        options.presetName ?? `${name} Role`,
        presetPermissions,
    );
    const created = await request.post(`${CP_URL}/api/v1/agent-templates`, {
        headers,
        data: {
            scope: "user",
            scopeId: userId,
            name,
            description,
            systemPrompt,
            toolMode,
            ...(modelIntent ? { modelIntent } : {}),
            defaultGrants: [],
            presetId,
        },
    });
    expect(created.status(), await created.text()).toBe(201);
    const { id } = (await created.json()) as { id: string };
    return { templateId: id, presetId };
}
