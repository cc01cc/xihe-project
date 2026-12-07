import { mount } from "@vue/test-utils";
import { beforeEach, describe, expect, it, vi } from "vitest";
import CredentialsResourceView from "../CredentialsResourceView.vue";
import { i18n } from "../../../i18n";

const mocks = vi.hoisted(() => ({
    tabWs: null as string | null,
}));

vi.mock("../../../lib/workspaceContext", () => ({ readTabWorkspaceId: () => mocks.tabWs }));
vi.mock("../../../features/resources/credentials/CredentialsResourceTable.vue", () => ({
    default: {
        name: "CredentialsResourceTable",
        props: ["workspaceId"],
        template: "<div data-testid='stub-cred-table' :data-workspace='workspaceId' />",
    },
}));
vi.mock("../../../components/settings/credentials/CredentialsPanel.vue", () => ({
    default: {
        name: "CredentialsPanel",
        props: ["ownerType"],
        template: "<div data-testid='stub-cred-panel' :data-owner='ownerType' />",
    },
}));

function mountView(props: Record<string, unknown> = {}) {
    return mount(CredentialsResourceView, { props, global: { plugins: [i18n] } });
}

beforeEach(() => {
    mocks.tabWs = null;
});

describe("CredentialsResourceView — unified global table vs pinned workspace panel", () => {
    it("defaults to the unified resource table", () => {
        expect(mountView().find('[data-testid="stub-cred-table"]').exists()).toBe(true);
    });

    it("keeps the global table for USER and INSTANCE entry layers", () => {
        for (const layer of ["USER", "INSTANCE"] as const) {
            expect(mountView({ layer }).find('[data-testid="stub-cred-table"]').exists()).toBe(
                true,
            );
        }
    });

    it("passes the pinned workspace id to the table", () => {
        mocks.tabWs = "ws-tab";
        expect(
            mountView({ workspaceId: "ws-prop" })
                .get('[data-testid="stub-cred-table"]')
                .attributes("data-workspace"),
        ).toBe("ws-prop");
    });

    it("uses the workspace-scoped credentials panel only when WORKSPACE is explicitly pinned", () => {
        const w = mountView({ layer: "WORKSPACE", workspaceId: "ws-1" });
        expect(w.get('[data-testid="stub-cred-panel"]').attributes("data-owner")).toBe("WORKSPACE");
        expect(w.find('[data-testid="stub-cred-table"]').exists()).toBe(false);
    });

    it("does not infer WORKSPACE from tab context", () => {
        mocks.tabWs = "ws-tab";
        const w = mountView();
        expect(w.find('[data-testid="stub-cred-panel"]').exists()).toBe(false);
        expect(w.get('[data-testid="stub-cred-table"]').attributes("data-workspace")).toBe(
            "ws-tab",
        );
    });
});
