/**
 * Shared fake stdio MCP server for host E2E — single source of truth for the
 * stdio fixture used by the real-lane MCP specs.
 *
 * Consumed as SOURCE TEXT, not executed by path: the Runtime spawns stdio
 * servers with a workspace cwd, so a repo-relative fixture path would not
 * resolve there. Specs read the file with `readFileSync(process.cwd() +
 * "/e2e/fixtures/fake-stdio-mcp.mjs", "utf8")` and pass the text as the `-e`
 * argument of a `node` stdio server entry:
 *
 *   servers: { "e2e-stdio": { command: "node", args: ["-e", FIXTURE_SCRIPT, "echo-arg"] } }
 *
 * Mode (first user arg under `node -e`; see the argv probe note below):
 *   "echo-arg" -> tools/call answers `echo:<text argument>`  (stdio echo spec)
 *   "echo"     -> tools/call answers the constant `echo`      (job/status spec)
 *
 * Wire behavior notes:
 * - initialize advertises protocolVersion "2025-11-25". That pinned version is
 *   what the assertions tolerate; bumping the advertised version is a
 *   deliberate, separate change (the new-protocol-only rule binds product
 *   coverage, not what this fixture chooses to answer).
 * - Newline-delimited JSON-RPC over stdio (MCP stdio base transport).
 *
 * argv probe (Node 24): `node -e "..." alpha beta` yields
 * process.argv = [node, "alpha", "beta"], so the mode flag is process.argv[1].
 * Keep this file dependency-free and side-effect-free at import time.
 */
const MODE = process.argv[1] || "echo";

let buffered = "";
process.stdin.on("data", (chunk) => {
    buffered += chunk;
    let newline;
    while ((newline = buffered.indexOf("\n")) >= 0) {
        const line = buffered.slice(0, newline);
        buffered = buffered.slice(newline + 1);
        handleLine(line);
    }
});

function reply(message) {
    process.stdout.write(JSON.stringify(message) + "\n");
}

function handleLine(line) {
    let message;
    try {
        message = JSON.parse(line);
    } catch {
        return;
    }
    if (message.method === "initialize") {
        reply({
            jsonrpc: "2.0",
            id: message.id,
            result: {
                protocolVersion: "2025-11-25",
                capabilities: { tools: {} },
                serverInfo: { name: "xihe-e2e", version: "0" },
            },
        });
    } else if (message.method === "notifications/initialized") {
        // Client lifecycle notification: nothing to answer.
    } else if (message.method === "tools/list") {
        reply({
            jsonrpc: "2.0",
            id: message.id,
            result: {
                tools: [
                    {
                        name: "e2e_echo",
                        description: "echo",
                        inputSchema: {
                            type: "object",
                            properties: { text: { type: "string" } },
                        },
                    },
                ],
            },
        });
    } else if (message.method === "tools/call") {
        const text = MODE === "echo-arg" ? message.params?.arguments?.text || "" : "";
        reply({
            jsonrpc: "2.0",
            id: message.id,
            result: {
                content: [{ type: "text", text: MODE === "echo-arg" ? "echo:" + text : "echo" }],
            },
        });
    } else {
        reply({
            jsonrpc: "2.0",
            id: message.id,
            error: { code: -32601, message: "method not found" },
        });
    }
}
