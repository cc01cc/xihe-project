import type { XhkitContext } from "./context.mts";
import { runToolCommand, type ToolCommands, type ToolHelp } from "./tool.mts";

const HELP: ToolHelp = {
    name: "perf",
    description: "Run the retained XH performance probes from the xhkit package.",
};

export const PERF_COMMANDS: ToolCommands = {
    "run-baseline": {
        script: "perf/run-baseline.mts",
        summary: "boot, seed, measure, dispatch or tear down a baseline stack",
    },
    "chat-gate": {
        script: "perf/chat-gate.mts",
        summary: "run or evaluate the chat performance gate",
    },
    gate: {
        script: "perf/gate.mts",
        summary: "evaluate a recorded metrics file against thresholds",
    },
    "chat-load": {
        script: "perf/chat-load.mts",
        summary: "seed and run the chat load probe",
    },
    "bl301-cp-concurrency": {
        script: "perf/bl301-cp-concurrency.mts",
        summary: "measure control-plane concurrency",
    },
    "bl301-multitab": {
        script: "perf/bl301-multitab.mts",
        summary: "measure multi-tab UI behavior",
    },
    "bl307-serve-dist": {
        script: "perf/bl307-serve-dist.mts",
        summary: "serve a built UI for a performance probe",
    },
};

export function runPerfCommand(context: XhkitContext, argv: string[]): number {
    return runToolCommand(context, HELP, PERF_COMMANDS, argv);
}
