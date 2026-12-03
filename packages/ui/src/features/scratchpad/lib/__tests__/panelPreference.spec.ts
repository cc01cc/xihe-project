import { beforeEach, describe, expect, it } from "vitest";
import {
    consumeNotesPanelRequest,
    notesPanelPreferred,
    requestNotesPanelForNextSession,
    setNotesPanelPreferred,
} from "../panelPreference";

describe("scratchpad panel preference", () => {
    beforeEach(() => {
        localStorage.clear();
    });

    it("persists the opt-in preference and removes it when disabled", () => {
        expect(notesPanelPreferred()).toBe(false);

        setNotesPanelPreferred(true);
        expect(notesPanelPreferred()).toBe(true);

        setNotesPanelPreferred(false);
        expect(notesPanelPreferred()).toBe(false);
    });

    it("queues the next-session request only when the preference is enabled", () => {
        requestNotesPanelForNextSession();
        expect(consumeNotesPanelRequest()).toBe(false);

        setNotesPanelPreferred(true);
        requestNotesPanelForNextSession();
        expect(consumeNotesPanelRequest()).toBe(true);
        expect(consumeNotesPanelRequest()).toBe(false);
    });
});
