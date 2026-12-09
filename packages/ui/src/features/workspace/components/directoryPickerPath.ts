export type SourcePathError =
    | "empty"
    | "notAbsolute"
    | "nestedDrive"
    | "parentTraversal"
    | "controlCharacter";

const CONTROL_CHARACTERS = Array.from({ length: 32 }, (_, index) => String.fromCharCode(index));

function hasControlCharacter(value: string): boolean {
    return CONTROL_CHARACTERS.some((character) => value.includes(character));
}

export function normalizeSourcePath(raw: string): {
    path: string | null;
    error: SourcePathError | null;
} {
    const trimmed = raw.trim();
    if (!trimmed) return { path: null, error: "empty" };
    if (hasControlCharacter(trimmed)) return { path: null, error: "controlCharacter" };
    if (/^[A-Za-z]:/.test(trimmed) && trimmed.slice(2).includes(":")) {
        return { path: null, error: "nestedDrive" };
    }
    if (trimmed.split(/[\\/]/).includes("..")) {
        return { path: null, error: "parentTraversal" };
    }
    if (/^[A-Za-z]:$/.test(trimmed)) return { path: `${trimmed}\\`, error: null };
    if (!/^(?:[A-Za-z]:[\\/]|\/|\\\\)/.test(trimmed)) {
        return { path: null, error: "notAbsolute" };
    }
    return { path: trimmed, error: null };
}

export type DirectoryNameError = "empty" | "separator" | "parent" | "reserved" | "trailing";

const WINDOWS_RESERVED = /^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\..*)?$/i;

export function validateDirectoryName(raw: string): DirectoryNameError | null {
    const name = raw.trim();
    if (!name) return "empty";
    if (name === "." || name === "..") return "parent";
    if (/[\\/]/.test(name)) return "separator";
    if (/[. ]$/.test(raw)) return "trailing";
    if (WINDOWS_RESERVED.test(name)) return "reserved";
    return null;
}
