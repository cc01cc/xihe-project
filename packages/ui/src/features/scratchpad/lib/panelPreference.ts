const PREFERENCE_KEY = "xihe-scratchpad-open-in-new-session";
const PENDING_KEY = "xihe-scratchpad-open-next-session";

function storage(): Storage | null {
    if (typeof window === "undefined") return null;
    try {
        return window.localStorage;
    } catch {
        return null;
    }
}

export function notesPanelPreferred(): boolean {
    try {
        return storage()?.getItem(PREFERENCE_KEY) === "1";
    } catch {
        return false;
    }
}

export function setNotesPanelPreferred(enabled: boolean): void {
    try {
        const store = storage();
        if (!store) return;
        if (enabled) store.setItem(PREFERENCE_KEY, "1");
        else store.removeItem(PREFERENCE_KEY);
    } catch {
        // Preference persistence is best-effort; the panel stays usable without it.
    }
}

export function requestNotesPanelForNextSession(): void {
    if (!notesPanelPreferred()) return;
    try {
        storage()?.setItem(PENDING_KEY, "1");
    } catch {
        // A missing one-shot flag only means the preference is not auto-applied.
    }
}

export function consumeNotesPanelRequest(): boolean {
    try {
        const store = storage();
        if (!store || store.getItem(PENDING_KEY) !== "1") return false;
        store.removeItem(PENDING_KEY);
        return true;
    } catch {
        return false;
    }
}
