import { describe, expect, it, vi } from "vitest";
import { ApiError } from "../../../../composables/api";
import {
    ensureProviderBinding,
    type AgentDefaultCandidate,
    type EnsureProviderBindingDeps,
} from "../composables/ensureProviderBinding";

/**
 * task-1741 / D-1995: the guard belongs to an addressed Agent, not to a Session.
 *
 * Covers: an existing Agent default is zero-cost; a missing default is completed from the
 * effective profile; an unavailable profile opens the Agent-config guide without a dead button;
 * an apply failure remains retryable and keeps the technical detail in the guide.
 */
const CANDIDATE: AgentDefaultCandidate = {
    principalId: "agent-alpha",
    agentName: "Agent Alpha",
    provider: "deepseek",
    model: "deepseek-flash",
};

function deps(overrides: Partial<EnsureProviderBindingDeps> = {}): EnsureProviderBindingDeps {
    return {
        inspect: vi.fn<EnsureProviderBindingDeps["inspect"]>(async () => ({ ready: true })),
        applyDefault: vi.fn<EnsureProviderBindingDeps["applyDefault"]>(async () => undefined),
        onAutoBound: vi.fn<EnsureProviderBindingDeps["onAutoBound"]>(),
        onGuide: vi.fn<EnsureProviderBindingDeps["onGuide"]>(),
        ...overrides,
    };
}

describe("ensureProviderBinding", () => {
    it("passes an Agent with its own default model without writing anything", async () => {
        const d = deps();

        await expect(ensureProviderBinding(d)).resolves.toBe(true);

        expect(d.applyDefault).not.toHaveBeenCalled();
        expect(d.onGuide).not.toHaveBeenCalled();
    });

    it("fills a missing Agent default from the effective profile and continues the send", async () => {
        const d = deps({
            inspect: vi.fn<EnsureProviderBindingDeps["inspect"]>(async () => ({
                ready: false,
                issue: { agentName: "Agent Alpha" },
                candidate: CANDIDATE,
            })),
        });

        await expect(ensureProviderBinding(d)).resolves.toBe(true);

        expect(d.applyDefault).toHaveBeenCalledWith(CANDIDATE);
        expect(d.onAutoBound).toHaveBeenCalledWith(CANDIDATE);
        expect(d.onGuide).not.toHaveBeenCalled();
    });

    it("opens the guide with no retry when no default model can be completed", async () => {
        const d = deps({
            inspect: vi.fn<EnsureProviderBindingDeps["inspect"]>(async () => ({
                ready: false,
                issue: { agentName: "Agent Alpha" },
            })),
        });

        await expect(ensureProviderBinding(d)).resolves.toBe(false);

        expect(d.applyDefault).not.toHaveBeenCalled();
        expect(d.onGuide).toHaveBeenCalledWith({ agentName: "Agent Alpha" }, false);
    });

    it("does not offer a dead retry when the Agent patch is forbidden", async () => {
        const d = deps({
            inspect: vi.fn<EnsureProviderBindingDeps["inspect"]>(async () => ({
                ready: false,
                issue: { agentName: "Agent Alpha" },
                candidate: CANDIDATE,
            })),
            applyDefault: vi.fn<EnsureProviderBindingDeps["applyDefault"]>(async () => {
                throw new ApiError({
                    status: 403,
                    code: "FORBIDDEN",
                    detail: "agent owner mismatch",
                    requestId: "req-1741",
                });
            }),
        });

        await expect(ensureProviderBinding(d)).resolves.toBe(false);

        expect(d.onAutoBound).not.toHaveBeenCalled();
        expect(d.onGuide).toHaveBeenCalledWith(
            {
                agentName: "Agent Alpha",
                detail: "FORBIDDEN: agent owner mismatch",
            },
            false,
        );
    });

    it("keeps retry available for a transient Agent patch failure", async () => {
        const d = deps({
            inspect: vi.fn<EnsureProviderBindingDeps["inspect"]>(async () => ({
                ready: false,
                issue: { agentName: "Agent Alpha" },
                candidate: CANDIDATE,
            })),
            applyDefault: vi.fn<EnsureProviderBindingDeps["applyDefault"]>(async () => {
                throw new ApiError({
                    status: 503,
                    code: "SERVICE_UNAVAILABLE",
                    detail: "try again",
                    requestId: "req-1741-retry",
                });
            }),
        });

        await expect(ensureProviderBinding(d)).resolves.toBe(false);

        expect(d.onGuide).toHaveBeenCalledWith(
            {
                agentName: "Agent Alpha",
                detail: "SERVICE_UNAVAILABLE: try again",
            },
            true,
        );
    });
});
