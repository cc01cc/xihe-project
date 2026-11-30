import type { XhkitContext } from "./context.mts";
import { runToolCommand, type ToolCommands, type ToolHelp } from "./tool.mts";

const HELP: ToolHelp = {
    name: "l2",
    description: "Run the retained A03 L2 acceptance tools from the xhkit package.",
};

export const L2_COMMANDS: ToolCommands = {
    "batch-plan": {
        script: "l2/batch-plan.mjs",
        summary: "plan one host E2E batch without running it",
    },
    "run-shards": {
        script: "l2/run-shards-sequential.mjs",
        summary: "run control-plane tests as sequential shards",
    },
    "shard-report": {
        script: "l2/shard-report.mjs",
        summary: "summarize shard reports and coverage",
    },
    "shard-pack": {
        script: "l2/shard-pack.mjs",
        summary: "build shard profiles or packs",
    },
    "solo-rerun": {
        script: "l2/solo-rerun.mjs",
        summary: "rerun isolated test classes",
    },
    "round3-preflight": {
        script: "l2/round3-preflight.mjs",
        summary: "check the L2 acceptance preconditions",
    },
    "context-census": {
        script: "l2/context-census.mjs",
        summary: "audit context-related test sources",
    },
    "context-timings": {
        script: "l2/context-timings.mjs",
        summary: "summarize context test timings",
    },
    "heap-compare": {
        script: "l2/heap-compare.mjs",
        summary: "compare long-run heap samples",
    },
};

export function runL2Command(context: XhkitContext, argv: string[]): number {
    return runToolCommand(context, HELP, L2_COMMANDS, argv);
}
