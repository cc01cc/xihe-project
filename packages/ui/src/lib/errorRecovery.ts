import type { RuntimeTranslate } from "../i18n/useT";

/**
 * The single action contract for recoverable chat errors.
 *
 * The wire only guarantees a stable error code. Provider/model errors can usually be
 * tied to the durable `Message.delivery.to` Agent or the Session's default-TO Agent;
 * principal/grant errors do not carry a principal id or grant id, so those callers
 * must open the member/agent surface without pretending to know the exact target.
 */
export type ErrorRecoveryKind = "provider" | "model" | "agent-principal" | "tool-grant";

export type ErrorRecoveryActionId = "repair" | "retry" | "new-session";

export interface ErrorRecoveryAction {
    id: ErrorRecoveryActionId;
    label: string;
    emphasis?: "primary" | "secondary";
}

export interface ErrorRecoveryDefinition {
    code: string;
    kind: ErrorRecoveryKind;
    copyKey: string;
    repairLabelKey: string;
    alternativeKey: string;
}

const DEFINITIONS: Readonly<Record<string, ErrorRecoveryDefinition>> = {
    PROVIDER_REQUIRED: {
        code: "PROVIDER_REQUIRED",
        kind: "provider",
        copyKey: "errors.recoveryProviderRequired",
        repairLabelKey: "errors.recoveryProviderAction",
        alternativeKey: "errors.recoveryProviderAlternative",
    },
    LLM_NOT_CONFIGURED: {
        code: "LLM_NOT_CONFIGURED",
        kind: "model",
        copyKey: "errors.recoveryLlmNotConfigured",
        repairLabelKey: "errors.recoveryLlmAction",
        alternativeKey: "errors.recoveryLlmAlternative",
    },
    AGENT_PRINCIPAL_MISSING: {
        code: "AGENT_PRINCIPAL_MISSING",
        kind: "agent-principal",
        copyKey: "errors.recoveryAgentPrincipalMissing",
        repairLabelKey: "errors.recoveryAgentAction",
        alternativeKey: "errors.recoveryAgentAlternative",
    },
    TOOL_GRANT_DENIED: {
        code: "TOOL_GRANT_DENIED",
        kind: "tool-grant",
        copyKey: "errors.recoveryToolGrantDenied",
        repairLabelKey: "errors.recoveryGrantAction",
        alternativeKey: "errors.recoveryGrantAlternative",
    },
};

export function errorRecoveryForCode(
    code: string | undefined | null,
): ErrorRecoveryDefinition | null {
    return DEFINITIONS[(code ?? "").trim()] ?? null;
}

export function isRecoverableErrorCode(code: string | undefined | null): boolean {
    return errorRecoveryForCode(code) !== null;
}

/**
 * Recovery actions shown on the first screen. `repair` is always the primary action;
 * provider/model/agent errors then offer a replay, while a grant denial must continue
 * in a new Session because the current Session's permission snapshot is frozen.
 */
export function errorRecoveryActionsForCode(
    code: string | undefined | null,
    t: RuntimeTranslate,
): ErrorRecoveryAction[] {
    const definition = errorRecoveryForCode(code);
    if (!definition) return [];
    const actions: ErrorRecoveryAction[] = [
        {
            id: "repair",
            label: t(definition.repairLabelKey),
            emphasis: "primary",
        },
    ];
    actions.push(
        definition.kind === "tool-grant"
            ? {
                  id: "new-session",
                  label: t("errors.recoveryNewSession"),
                  emphasis: "secondary",
              }
            : {
                  id: "retry",
                  label: t("errors.recoveryRetry"),
                  emphasis: "secondary",
              },
    );
    return actions;
}

/**
 * Gaps that the UI cannot safely fill from the wire today. These are reported rather
 * than guessed: opening the general member surface is the only deterministic
 * repair step for principal/grant errors.
 */
export function errorRecoveryWireGaps(code: string | undefined | null): string[] {
    switch ((code ?? "").trim()) {
        case "PROVIDER_REQUIRED":
        case "LLM_NOT_CONFIGURED":
            return ["providerConnectionId", "agentPrincipalId"];
        case "AGENT_PRINCIPAL_MISSING":
            return ["agentPrincipalId", "bindingTargetId"];
        case "TOOL_GRANT_DENIED":
            return ["agentPrincipalId", "grantId", "capabilityAtom"];
        default:
            return [];
    }
}
