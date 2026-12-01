import { ApiError } from "../../../../composables/api";

/**
 * task-1741 (D-1995): a provider-binding guard belongs to the Agent-Run address, not to a Session.
 *
 * Plain messages (no TO/CC) never enter this module. When an active Agent is addressed, the only
 * thing that may be missing is that Agent's own default model intent. The UI never reads or writes
 * Session model columns; a successful auto-bind patches the Agent principal with the explicit
 * default model already configured by the effective model-config profile.
 */
export interface AgentModelIssue {
    /** The addressed Agent, or null when the roster cannot identify a run subject. */
    agentName: string | null;
    detail?: string;
}

/** The exact Agent intent auto-bind may write. It never contains a Session or connection id. */
export interface AgentDefaultCandidate {
    principalId: string;
    agentName: string;
    provider: string;
    model: string;
}

export interface AgentModelInspection {
    ready: boolean;
    issue?: AgentModelIssue;
    candidate?: AgentDefaultCandidate;
}

export interface EnsureProviderBindingDeps {
    inspect: () => Promise<AgentModelInspection>;
    applyDefault: (candidate: AgentDefaultCandidate) => Promise<void>;
    onAutoBound: (candidate: AgentDefaultCandidate) => void;
    onGuide: (issue: AgentModelIssue, canAutoBind: boolean) => void;
}

function failureDetail(cause: unknown): string | undefined {
    if (!(cause instanceof ApiError)) return undefined;
    return [cause.problem.code, cause.problem.detail].filter(Boolean).join(": ") || undefined;
}

function retryable(cause: unknown): boolean {
    if (!(cause instanceof ApiError)) return true;
    return cause.problem.status >= 500 || cause.problem.status === 429;
}

/** Returns true when the addressed Agent has a usable default model and the Run may be submitted. */
export async function ensureProviderBinding(deps: EnsureProviderBindingDeps): Promise<boolean> {
    let inspection: AgentModelInspection;
    try {
        inspection = await deps.inspect();
    } catch (cause) {
        deps.onGuide(
            {
                agentName: null,
                detail: failureDetail(cause),
            },
            false,
        );
        return false;
    }

    if (inspection.ready) return true;

    const issue = inspection.issue ?? { agentName: null };
    const candidate = inspection.candidate;
    if (!candidate) {
        deps.onGuide(issue, false);
        return false;
    }

    try {
        await deps.applyDefault(candidate);
        deps.onAutoBound(candidate);
        return true;
    } catch (cause) {
        deps.onGuide({ ...issue, detail: failureDetail(cause) ?? issue.detail }, retryable(cause));
        return false;
    }
}
