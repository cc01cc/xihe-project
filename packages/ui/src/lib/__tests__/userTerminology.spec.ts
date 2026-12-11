import { describe, expect, it } from "vitest";
import { shardMessages as provider } from "../../i18n/messages/settings-provider";
import { messages as session } from "../../i18n/messages/sessionSettings";
import { shardMessages as shell } from "../../i18n/messages/workspace-shell";

function flatten(value: unknown, out: string[] = []): string[] {
    if (typeof value === "string") {
        out.push(value);
    } else if (value && typeof value === "object") {
        for (const child of Object.values(value)) flatten(child, out);
    }
    return out;
}

function visibleCopy(shard: Record<string, unknown>): string[] {
    return ["zh-Hans", "en"].flatMap((locale) => flatten(shard[locale]));
}

describe("primary user copy does not expose the CP abbreviation", () => {
    it("keeps the connection status, session errors and provider help in product language", () => {
        const offenders = [...visibleCopy(shell), ...visibleCopy(session), ...visibleCopy(provider)]
            .filter((text) => /\bCP\b/.test(text))
            .slice(0, 5);
        expect(offenders).toEqual([]);
    });
});
