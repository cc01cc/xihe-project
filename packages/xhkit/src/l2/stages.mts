#!/usr/bin/env node
/**
 * L2 stage definition — the single current source for the W3 acceptance run.
 *
 * The legacy run-l2-stages runner was retired with the xhkit
 * migration. Its stage metadata must not be recovered from git history: this
 * module is the only current definition. The workspace acceptance runner imports it directly,
 * and `xhkit l2 stages` executes it for humans and planners.
 */
import { resolve } from "node:path";
import { fileURLToPath } from "node:url";

export const STAGE_ORDER = [
    "build",
    "typecheck",
    "lint",
    "test",
    "host-e2e",
    "host-approval",
] as const;

export type StageName = (typeof STAGE_ORDER)[number];

/**
 * Host stages read a live runtime stack, so W3 requires them to run for real
 * instead of reusing a cached gate result. Keep the set aligned with the
 * command table below.
 */
export const HOST_STAGES = new Set<StageName>(["host-e2e", "host-approval"]);

/**
 * Commands are argv arrays, not shell strings. The verifier renders the same
 * command summary the old runner recorded (`argv.join(" ")`) and compares it
 * with cached step records.
 */
export const STAGE_COMMANDS: Record<StageName, readonly string[]> = {
    build: ["mise", "run", "build"],
    typecheck: ["mise", "run", "typecheck"],
    lint: ["mise", "run", "lint"],
    test: ["mise", "run", "test"],
    "host-e2e": [
        "mise",
        "run",
        "test:e2e:host",
        "--",
        "--batch=real-full",
        "--output",
        "test-results/lane-run13",
    ],
    "host-approval": [
        "mise",
        "run",
        "test:e2e:host",
        "--",
        "--batch=approval",
        "--output",
        "test-results/lane-run13-approval",
    ],
};

/** Cheap gates required by W3; derived from the execution order, never copied. */
export const GATE_STAGES = STAGE_ORDER.filter((name) => !HOST_STAGES.has(name));

export function stageCommandSummary(name: StageName): string {
    return STAGE_COMMANDS[name].join(" ");
}

function printStages(json: boolean): void {
    if (json) {
        const commands = Object.fromEntries(
            STAGE_ORDER.map((name) => [name, STAGE_COMMANDS[name]]),
        );
        process.stdout.write(
            `${JSON.stringify(
                {
                    order: STAGE_ORDER,
                    gates: GATE_STAGES,
                    host: [...HOST_STAGES],
                    commands,
                },
                null,
                2,
            )}\n`,
        );
        return;
    }
    for (const name of STAGE_ORDER) {
        process.stdout.write(`${name}\t${stageCommandSummary(name)}\n`);
    }
}

const isMain =
    process.argv[1] !== undefined &&
    resolve(process.argv[1]) === fileURLToPath(import.meta.url);
if (isMain) {
    const argv = process.argv.slice(2);
    if (argv.includes("--help") || argv.includes("-h")) {
        process.stdout.write(
            "usage: node packages/xhkit/src/l2/stages.mts [--json]\n" +
                "  --json  print the stage order, gates, host stages, and commands as JSON\n",
        );
    } else if (argv.includes("--json")) {
        printStages(true);
    } else if (argv.length === 0) {
        printStages(false);
    } else {
        process.stderr.write(`xhkit l2 stages: unknown argument ${argv.join(" ")}\n`);
        process.exitCode = 2;
    }
}
