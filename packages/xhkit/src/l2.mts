import type { XhkitContext } from "./context.mts";
import { runToolCommand, type ToolCommands, type ToolHelp } from "./tool.mts";

export { GATE_STAGES, HOST_STAGES, STAGE_COMMANDS, STAGE_ORDER } from "./l2/stages.mts";

const HELP: ToolHelp = {
    name: "l2",
    description: "Run the retained A03 L2 acceptance tools from the xhkit package.",
};

export const L2_COMMANDS: ToolCommands = {
    stages: {
        script: "l2/stages.mts",
        summary: "print the single-source L2 stage order and commands",
    },
    "stages-run": {
        script: "l2/stages-run.mts",
        summary: "run the W3 six stages; a partial run never writes canonical results",
    },
    "batch-plan": {
        script: "l2/batch-plan.mts",
        summary: "plan one host E2E batch without running it",
    },
    "run-shards": {
        script: "l2/run-shards-sequential.mts",
        summary: "run control-plane tests as sequential shards",
    },
    "shard-report": {
        script: "l2/shard-report.mts",
        summary: "summarize shard reports and coverage",
    },
    "shard-pack": {
        script: "l2/shard-pack.mts",
        summary: "build shard profiles or packs",
    },
    "solo-rerun": {
        script: "l2/solo-rerun.mts",
        summary: "rerun isolated test classes",
    },
    "round3-preflight": {
        script: "l2/round3-preflight.mts",
        summary: "check the L2 acceptance preconditions",
    },
    "context-census": {
        script: "l2/context-census.mts",
        summary: "audit context-related test sources",
    },
    "context-timings": {
        script: "l2/context-timings.mts",
        summary: "summarize context test timings",
    },
    "heap-compare": {
        script: "l2/heap-compare.mts",
        summary: "compare long-run heap samples",
    },
};

export function runL2Command(context: XhkitContext, argv: string[]): number {
    return runToolCommand(context, HELP, L2_COMMANDS, argv);
}
