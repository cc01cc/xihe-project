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
};

export function runE2ECommand(context: XhkitContext, argv: string[]): number {
    return runToolCommand(context, HELP, E2E_COMMANDS, argv);
}
