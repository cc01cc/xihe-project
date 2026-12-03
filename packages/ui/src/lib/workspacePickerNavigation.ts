import type { Router } from "vue-router";
import { WORKSPACE_PICKER_PATH } from "./routes";
import { clearTabWorkspace } from "./workspaceContext";

/**
 * Enter the global workspace picker, regardless of the workspace context that
 * belonged to the previous route.
 *
 * `/workbench` is also a cold-start restoration target, so navigating there
 * directly can bounce back into the current workspace. `/workspace` is the
 * explicit picker entry: clear the tab context, then let its redirect carry the
 * explicit-entry marker through the router guard.
 */
export function navigateToWorkspacePicker(router: Pick<Router, "push">): void {
    clearTabWorkspace();
    void router.push(WORKSPACE_PICKER_PATH);
}
