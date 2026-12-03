import { describe, expect, it, vi } from "vitest";
import { defaultLayerPath } from "../../lib/settingsIa";
import { resolveSettingsEntryRedirect, type SettingsEntryAuth } from "../settingsEntry";

function auth(canReadInstanceContent: boolean): SettingsEntryAuth {
    return {
        canReadInstanceContent,
        ensureSelfPermissions: vi.fn<() => Promise<boolean>>(async () => true),
    };
}

describe("settings entry default landing", () => {
    it("waits for the permission projection before choosing the instance layer", async () => {
        const access = auth(true);
        await expect(resolveSettingsEntryRedirect(async () => access)).resolves.toBe(
            defaultLayerPath("instance"),
        );
        expect(access.ensureSelfPermissions).toHaveBeenCalledOnce();
    });

    it("lands directly on the user layer when READ_INSTANCE_CONTENT is absent", async () => {
        const access = auth(false);
        await expect(resolveSettingsEntryRedirect(async () => access)).resolves.toBe(
            defaultLayerPath("user"),
        );
        expect(access.ensureSelfPermissions).toHaveBeenCalledOnce();
    });

    it("fails closed to the user layer when the projection loader throws", async () => {
        await expect(
            resolveSettingsEntryRedirect(async () => {
                throw new Error("permissions unavailable");
            }),
        ).resolves.toBe(defaultLayerPath("user"));
    });
});
