import { createServer } from "node:http";
import {
    port,
    mode,
    pendingSpawnResponses,
    providers,
    providerFor,
    json,
    authorized,
    readBody,
} from "./fake-llm/core.mjs";
import { sendCompletion } from "./fake-llm/completions-core.mjs";

const server = createServer(async (request, response) => {
    // No keep-alive on this fixture. The CP pools upstream connections; when a pooled socket
    // outlives Node's default 5s keep-alive window the next dispatch reuses a connection the
    // server already closed and the CP reports `dispatch_transport_failed detail=Connection
    // reset`, which ends the run before the deterministic tool call (measured: the
    // approval lane flaked exactly this way). Closing per response removes the reuse race.
    response.setHeader("Connection", "close");
    const url = new URL(request.url ?? "/", `http://${request.headers.host}`);
    if (url.pathname === "/health") {
        json(response, 200, { status: "ok", mode });
        return;
    }

    if (
        mode === "spawn_agent" &&
        url.pathname === "/__test/spawn-child-state" &&
        request.method === "GET"
    ) {
        json(response, 200, { pending: pendingSpawnResponses.size });
        return;
    }
    if (
        mode === "spawn_agent" &&
        url.pathname === "/__test/release-spawn-child" &&
        request.method === "POST"
    ) {
        const pending = [...pendingSpawnResponses];
        for (const childResponse of pending) {
            pendingSpawnResponses.delete(childResponse);
            if (childResponse.destroyed || childResponse.writableEnded) continue;
            childResponse.write(
                `data: ${JSON.stringify({ choices: [{ delta: { content: "SPAWN_CHILD_DONE" } }] })}\n\n`,
            );
            childResponse.end("data: [DONE]\n\n");
        }
        json(response, 200, { released: pending.length });
        return;
    }

    const provider = providerFor(url.pathname);
    if (!provider) {
        json(response, 404, { error: "not found" });
        return;
    }

    if (!authorized(request, provider)) {
        json(response, 401, {
            error: { message: "invalid fake credentials", type: "invalid_request_error" },
        });
        return;
    }

    if (url.pathname.endsWith("/models") && request.method === "GET") {
        json(response, 200, {
            object: "list",
            data: providers[provider].models.map((id) => ({ id, object: "model" })),
        });
        return;
    }

    if (
        (url.pathname.endsWith("/chat/completions") || url.pathname.endsWith("/v1")) &&
        request.method === "POST"
    ) {
        let body;
        try {
            body = JSON.parse(await readBody(request));
        } catch {
            json(response, 400, { error: { message: "invalid JSON" } });
            return;
        }
        console.log(
            `[fake-llm] provider=${provider} endpoint=chat/completions model=${body.model ?? "unknown"}`,
        );
        await sendCompletion(response, provider, body);
        return;
    }

    json(response, 404, { error: "not found" });
});

server.listen(port, "127.0.0.1", () => {
    // port 0（自测用）时真实端口只有 listen 后才知道；固定端口下输出与原值一致。
    console.log(`[fake-llm] ready port=${server.address().port} mode=${mode}`);
});

function shutdown() {
    for (const childResponse of pendingSpawnResponses) childResponse.destroy();
    pendingSpawnResponses.clear();
    server.close(() => process.exit(0));
}

process.once("SIGINT", shutdown);
process.once("SIGTERM", shutdown);
