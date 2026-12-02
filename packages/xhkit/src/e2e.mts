import type { XhkitContext } from "./context.mts";
import { runToolCommand, type ToolCommands, type ToolHelp } from "./tool.mts";

const HELP: ToolHelp = {
    name: "e2e",
    description: "Run the retained A03 end-to-end runners from the xhkit package.",
};

export const E2E_COMMANDS: ToolCommands = {
    compose: {
        script: "e2e/compose.mts",
        summary: "run the frozen docker-compose E2E lane",
    },
    host: {
        script: "e2e-host.mts",
        summary: "run the isolated host E2E lane",
    },
    "first-install-packaged": {
        script: "first-install-packaged.mts",
        summary: "run first-install against an isolated packaged launcher",
    },
    preflight: {
        script: "e2e-preflight.mts",
        summary: "check host E2E preconditions without booting",
    },
    "real-stack": {
        script: "e2e-real-stack.mts",
        summary: "run real specs against a named dev stack",
    },
    detached: {
        script: "e2e-host-detached.mts",
        summary: "run the host E2E lane in a detached watchdog process",
    },
    "screenshot-preflight": {
        script: "gate-screenshot-preflight.mts",
        summary: "check the screenshot gate preconditions",
    },
};

export function runE2ECommand(context: XhkitContext, argv: string[]): number {
    return runToolCommand(context, HELP, E2E_COMMANDS, argv);
}
