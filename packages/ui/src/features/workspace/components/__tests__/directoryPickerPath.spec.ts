import { describe, expect, it } from "vitest";
import { normalizeSourcePath, validateDirectoryName } from "../directoryPickerPath";

describe("normalizeSourcePath", () => {
    it("keeps a complete Windows path instead of appending it to a default drive", () => {
        expect(normalizeSourcePath(String.raw`C:\work\repo`)).toEqual({
            path: String.raw`C:\work\repo`,
            error: null,
        });
    });

    it("rejects a second drive letter inside one path", () => {
        expect(normalizeSourcePath(String.raw`C:\G:\work`)).toEqual({
            path: null,
            error: "nestedDrive",
        });
        expect(normalizeSourcePath(String.raw`C:\work\D:folder`)).toEqual({
            path: null,
            error: "nestedDrive",
        });
    });

    it("rejects relative paths", () => {
        expect(normalizeSourcePath(String.raw`work\repo`)).toEqual({
            path: null,
            error: "notAbsolute",
        });
    });

    it("rejects parent traversal segments", () => {
        expect(normalizeSourcePath(String.raw`C:\work\..\secret`)).toEqual({
            path: null,
            error: "parentTraversal",
        });
    });

    it("normalizes a bare drive letter to its root", () => {
        expect(normalizeSourcePath("C:")).toEqual({ path: "C:\\", error: null });
    });

    it("rejects control characters", () => {
        expect(normalizeSourcePath("C:\\work\u0007")).toEqual({
            path: null,
            error: "controlCharacter",
        });
    });
});

describe("validateDirectoryName", () => {
    it("accepts a plain segment", () => {
        expect(validateDirectoryName("audit-case")).toBeNull();
    });

    it("rejects separators and parent names", () => {
        expect(validateDirectoryName("repo/sub")).toBe("separator");
        expect(validateDirectoryName(String.raw`repo\sub`)).toBe("separator");
        expect(validateDirectoryName("..")).toBe("parent");
        expect(validateDirectoryName(".")).toBe("parent");
    });

    it("rejects Windows reserved names and trailing space or period", () => {
        expect(validateDirectoryName("CON")).toBe("reserved");
        expect(validateDirectoryName("com1.txt")).toBe("reserved");
        expect(validateDirectoryName("repo ")).toBe("trailing");
        expect(validateDirectoryName("repo.")).toBe("trailing");
    });

    it("rejects an empty name", () => {
        expect(validateDirectoryName("   ")).toBe("empty");
    });
});
