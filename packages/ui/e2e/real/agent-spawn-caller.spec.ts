// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)
import { test } from "@playwright/test";
import { runAgentSpawnCallerSetup } from "../helpers/agent-spawn-caller-setup";
import { runAgentSpawnCallerFlow } from "../helpers/agent-spawn-caller-flow";

test.describe.configure({ mode: "serial", retries: 0 });
test.skip(
    process.env.XIHE_E2E_LLM_MODE !== "spawn_agent" ||
        Boolean(process.env.XIHE_E2E_REAL_XIAOMI_KEY),
    "requires the isolated spawn_agent fake LLM mode",
);

test("@host Agent spawn uses CP logical MCP, approval retry, and child terminal link", async ({
    page,
    request,
}) => {
    const state = await runAgentSpawnCallerSetup(page, request);
    await runAgentSpawnCallerFlow(state, page, request);
});
