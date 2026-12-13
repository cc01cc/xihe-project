// timeout-exempt: long E2E step(s) run at LONG_TIMEOUT_MS (default 30 s)
import { test } from "@playwright/test";
import { runWorkspaceAgentLifecycle } from "../helpers/wam-lifecycle";
import { runWorkspaceAgentVerification } from "../helpers/wam-verification";

test.describe.configure({ retries: 0 });

test("@host V6 Workspace Agent management uses CP grants and persists isolated caps/audit", async ({
    page,
    request,
}, testInfo) => {
    const state = await runWorkspaceAgentLifecycle(page, request, testInfo);
    await runWorkspaceAgentVerification(state, page, request, testInfo);
});
