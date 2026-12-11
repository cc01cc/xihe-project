import { presentError } from "../../../lib/errorMessages";

export interface RunFailureView {
    reason: string;
    code: string | null;
    detail: string | null;
}

type Translate = (key: string) => string;

/**
 * Why a run's header needs a reason line.
 *
 * `failed` and terminal `error` are explicit failures. `ambiguous` is the stream-interruption
 * outcome: the answer may be incomplete and the platform cannot say whether the call finished,
 * so it must not degrade to a bare "结果不确定".
 */
export function buildRunFailureView(input: {
    status?: string | null;
    outcome?: string | null;
    code?: string | null;
    detail?: string | null;
    t: Translate;
}): RunFailureView | null {
    const { status, outcome, code, detail, t } = input;
    const ambiguous = status === "ambiguous" || outcome === "ambiguous";
    if (status !== "failed" && outcome !== "error" && !ambiguous) return null;
    if (ambiguous && !code && !detail) {
        return { reason: t("chat.streamAmbiguous"), code: null, detail: null };
    }
    if (!code && !detail) return null;
    const presentation = presentError(t, {
        code,
        detail,
        fallback: t("chat.streamErrorGeneric"),
    });
    return {
        reason: presentation.copy,
        code: presentation.code,
        detail: presentation.technicalDetail,
    };
}
