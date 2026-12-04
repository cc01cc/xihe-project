import { describe, expect, it } from "vitest";
import { shardMessages } from "../../../../i18n/messages/workspace-shell";
import { isDefaultSessionTitle, sessionDisplayTitle } from "../sessionTitle";

const ZH_DEFAULT = shardMessages["zh-Hans"].sessionDefaultTitle;
const EN_DEFAULT = shardMessages.en.sessionDefaultTitle;

describe("sessionDisplayTitle", () => {
    it("treats every registered locale default as missing", () => {
        expect(isDefaultSessionTitle("Untitled")).toBe(true);
        for (const locale of Object.values(shardMessages)) {
            expect(isDefaultSessionTitle(locale.sessionDefaultTitle)).toBe(true);
        }
    });

    it("renders a Chinese-stored default in English", () => {
        expect(sessionDisplayTitle(ZH_DEFAULT, EN_DEFAULT)).toBe(EN_DEFAULT);
        expect(sessionDisplayTitle(ZH_DEFAULT, EN_DEFAULT)).not.toBe(ZH_DEFAULT);
    });

    it("renders an English-stored default in Chinese", () => {
        expect(sessionDisplayTitle(EN_DEFAULT, ZH_DEFAULT)).toBe(ZH_DEFAULT);
    });

    it("keeps a user-authored title untouched", () => {
        expect(sessionDisplayTitle("  Design review  ", EN_DEFAULT)).toBe("Design review");
    });

    it("falls back to the localized default for blank or missing titles", () => {
        expect(sessionDisplayTitle(null, EN_DEFAULT)).toBe(EN_DEFAULT);
        expect(sessionDisplayTitle("   ", ZH_DEFAULT)).toBe(ZH_DEFAULT);
        expect(sessionDisplayTitle(undefined, EN_DEFAULT)).toBe(EN_DEFAULT);
    });
});
