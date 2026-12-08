/**
 * cp-egress-env: the allowlist must come from the run's own endpoints.
 *
 * The fault this locks down is a real measured failure: the e2e profile
 * enabled loopback but left `cp.egress.allowed-hosts` empty, so CP rejected
 * the harness-created fake connection with
 * `Base URL loopback host:port is not in the configured allowlist`.
 */
import assert from "node:assert/strict";
import { test } from "node:test";

import { cpEgressAllowedHosts, cpEgressAllowedHostsForLane } from "./cp-egress-env.mts";

test("fake lane: the fake LLM origin is allowed on its own port", () => {
    assert.equal(
        cpEgressAllowedHosts({ fakeLlmPort: 12645 }),
        "http://127.0.0.1:12645,http://localhost:12645",
    );
});

test("real lane: the provider origin is allowed and default ports are explicit", () => {
    assert.equal(
        cpEgressAllowedHosts({ realApiBase: "https://api.example.test/v1" }),
        "https://api.example.test:443",
    );
});

test("explicit port on an https origin is preserved verbatim", () => {
    assert.equal(
        cpEgressAllowedHosts({ realApiBase: "https://api.example.test:8443/v1" }),
        "https://api.example.test:8443",
    );
});

test("fake and real origins coexist; duplicates collapse", () => {
    assert.equal(
        cpEgressAllowedHosts({
            fakeLlmPort: 12645,
            realApiBase: "https://api.example.test/v1",
            extraOrigins: ["https://api.example.test:443/other"],
        }),
        "http://127.0.0.1:12645,http://localhost:12645,https://api.example.test:443",
    );
});

test("no usable inputs produce an empty allowlist, never a wildcard", () => {
    assert.equal(cpEgressAllowedHosts({}), "");
    assert.equal(cpEgressAllowedHosts({ fakeLlmPort: "not-a-port" }), "");
});

test("malformed or credential-bearing URLs are rejected, not guessed", () => {
    for (const value of [
        "   ",
        "/relative/path",
        "ftp://files.example.test/v1",
        "https://user:secret@api.example.test/v1",
    ]) {
        assert.equal(cpEgressAllowedHosts({ realApiBase: value }), "");
    }
});

test("mock lane still allows the fake LLM origin (regression: mock was excluded)", () => {
    assert.equal(
        cpEgressAllowedHostsForLane({ realKey: "", fakeLlmPort: 27595 }),
        "http://127.0.0.1:27595,http://localhost:27595",
    );
});

test("real lane admits the provider origin and not the fake one", () => {
    assert.equal(
        cpEgressAllowedHostsForLane({
            realKey: "test-real-key-not-a-credential",
            fakeLlmPort: 27595,
            realApiBase: "https://api.example.test/v1",
        }),
        "https://api.example.test:443",
    );
});
