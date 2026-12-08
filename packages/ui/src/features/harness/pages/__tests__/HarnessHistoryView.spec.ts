import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { flushPromises, mount, type VueWrapper } from "@vue/test-utils";
import HarnessHistoryView from "../HarnessHistoryView.vue";
import { i18n } from "../../../../i18n";
import type * as ApiModule from "../../../../composables/api";
import type {
    HarnessCatalogView,
    HarnessImportReport,
    HarnessSessionDetailView,
    HarnessSessionView,
} from "../../lib/harnessHistoryWire";

const requestMock = vi.hoisted(() =>
    vi.fn<(path: string, options?: RequestInit) => Promise<unknown>>(),
);

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof ApiModule>();
    return { ...actual, request: requestMock };
});

const SESSION: HarnessSessionView = {
    sessionId: "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa",
    sourceKind: "dsh",
    sourceId: "dsh-source",
    sourceLabel: "DSH",
    sourceSessionId: "session.v4/root",
    title: "Root session",
    cwdLabel: "/work/project",
    startedAt: "2026-12-01T00:00:00Z",
    endedAt: "2026-12-01T01:00:00Z",
    visibility: "private",
    ownerPrincipalId: "11111111-1111-4111-8111-111111111111",
    lastImportedAt: "2026-12-07T00:00:00Z",
    formatFamily: "dsh.session",
    formatVersion: 4,
    adapterVersion: "dsh-adapter/2",
    normalizedSchemaVersion: "harness-dsh-v4/1",
    completeness: "metadata_only",
    projectionDomain: "harness_dsh_v4",
    detectionConfidence: "low",
    detectionEvidence: "header ambiguous",
    metadataOnly: true,
    unverified: true,
};

const CATALOG: HarnessCatalogView = {
    generatedAt: "2026-12-07T00:00:00Z",
    sources: [
        {
            id: "source-1",
            sourceKind: "dsh",
            sourceId: "dsh-source",
            label: "DSH",
            formatFamily: "dsh.session",
            formatVersion: 4,
            adapterVersion: "dsh-adapter/2",
            detectionConfidence: "low",
            detectionEvidence: "header ambiguous",
            unverified: true,
            createdAt: "2026-12-01T00:00:00Z",
            lastImportAt: "2026-12-07T00:00:00Z",
        },
    ],
    sessions: [SESSION],
    detections: [
        {
            sourceSessionId: "metadata-only",
            sourceKind: "dsh",
            status: "METADATA_ONLY",
            completeness: "metadata_only",
            formatFamily: "dsh.session",
            formatVersion: 4,
            adapterVersion: "dsh-adapter/2",
            normalizedSchemaVersion: null,
            projectionDomain: null,
            detectionConfidence: "low",
            detectionEvidence: "header ambiguous",
            errorCode: "HARNESS_FORMAT_UNVERIFIED",
            errorDetail: "header ambiguous",
            eventCount: 0,
            chunkCount: 0,
            attachmentCount: 0,
            metadataOnly: true,
            unverified: true,
            startedAt: "2026-12-07T00:00:00Z",
            finishedAt: "2026-12-07T00:00:01Z",
        },
    ],
    stats: {
        sourceCount: 1,
        sessionCount: 1,
        detectionCount: 1,
        metadataOnlyCount: 1,
        unverifiedCount: 1,
    },
};

const EMPTY_CATALOG: HarnessCatalogView = {
    generatedAt: "2026-12-07T00:00:00Z",
    sources: [],
    sessions: [],
    detections: [],
    stats: {
        sourceCount: 0,
        sessionCount: 0,
        detectionCount: 0,
        metadataOnlyCount: 0,
        unverifiedCount: 0,
    },
};

const DETAIL: HarnessSessionDetailView = {
    session: SESSION,
    events: [
        {
            eventId: "event-1",
            sequence: 1,
            role: "user",
            eventType: "message",
            toolName: null,
            occurredAt: "2026-12-01T00:00:01Z",
            contentText: "private imported body",
            contentHash: "hash",
            rawFileId: null,
            chunkCount: 0,
            attachments: [
                {
                    linkId: "link-1",
                    fileId: "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                    status: "materialized",
                    sourceKind: "file_path",
                    sourceRef: "notes.txt",
                    originalName: "notes.txt",
                    mimeType: "text/plain",
                    sizeBytes: 12,
                    href: "/api/v1/files/bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb",
                },
            ],
        },
    ],
    dsh: null,
    dshUnavailableReason: "DSH_PROJECTION_MISSING",
};

const PREVIEW_REPORT: HarnessImportReport = {
    dryRun: true,
    sourceKind: "dsh",
    listed: 1,
    imported: 0,
    skipped: 1,
    failed: 0,
    eventCount: 0,
    chunkCount: 0,
    attachmentCount: 0,
    outcomes: [
        {
            sourceSessionId: "metadata-only",
            status: "METADATA_ONLY",
            eventCount: 0,
            chunkCount: 0,
            attachmentCount: 0,
            errorCode: "HARNESS_FORMAT_UNVERIFIED",
            errorDetail: "header ambiguous",
        },
    ],
    issues: [],
};

const IMPORT_REPORT: HarnessImportReport = {
    ...PREVIEW_REPORT,
    dryRun: false,
    skipped: 0,
    imported: 1,
};

const MULTI_ADAPTER_CATALOG: HarnessCatalogView = {
    generatedAt: "2026-12-07T00:00:00Z",
    sources: [],
    sessions: [],
    detections: [
        CATALOG.detections[0],
        {
            ...CATALOG.detections[0],
            sourceSessionId: "codex-session",
            sourceKind: "codex",
            formatFamily: "codex.session",
            errorCode: null,
            errorDetail: null,
        },
    ],
    stats: {
        sourceCount: 0,
        sessionCount: 0,
        detectionCount: 2,
        metadataOnlyCount: 0,
        unverifiedCount: 0,
    },
};

let wrappers: VueWrapper[] = [];

async function mountView(): Promise<VueWrapper> {
    const wrapper = mount(HarnessHistoryView, {
        attachTo: document.body,
        global: { plugins: [i18n] },
    });
    wrappers.push(wrapper);
    await flushPromises();
    return wrapper;
}

beforeEach(() => {
    requestMock.mockReset();
});

afterEach(() => {
    for (const wrapper of wrappers) wrapper.unmount();
    wrappers = [];
    document.body.innerHTML = "";
});

describe("HarnessHistoryView", () => {
    it("shows the empty state and the import wizard before any source exists", async () => {
        requestMock.mockResolvedValueOnce(EMPTY_CATALOG);
        const wrapper = await mountView();

        expect(requestMock).toHaveBeenCalledWith("/harness/history", expect.anything());
        expect(wrapper.find('[data-testid="harness-empty"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="harness-import-wizard"]').exists()).toBe(true);
    });

    it.each([
        ["empty object", {}],
        [
            "nested session type error",
            {
                ...CATALOG,
                sessions: [{ ...SESSION, sourceKind: 7 }],
            },
        ],
    ])("fails closed on a malformed catalog: %s", async (_name, payload) => {
        requestMock.mockResolvedValueOnce(payload);
        const wrapper = await mountView();

        expect(wrapper.text()).toContain("读取导入历史失败。");
        expect(wrapper.find('[data-testid="harness-empty"]').exists()).toBe(false);
        expect(wrapper.find(".harness-stats").exists()).toBe(false);
    });

    it("marks metadata_only and unverified sessions, then opens the read-only detail", async () => {
        requestMock.mockResolvedValueOnce(CATALOG).mockResolvedValueOnce(DETAIL);
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="harness-metadata-only"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="harness-unverified"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("dsh.session:v4");

        await wrapper.find(`[data-session-id="${SESSION.sessionId}"]`).trigger("click");
        await flushPromises();

        expect(requestMock).toHaveBeenLastCalledWith(
            `/harness/history/sessions/${SESSION.sessionId}?includeDsh=true`,
            expect.anything(),
        );
        expect(wrapper.find('[data-testid="harness-session-detail"]').exists()).toBe(true);
        expect(wrapper.text()).toContain("private imported body");
        expect(wrapper.find('[data-testid="harness-dsh-unavailable"]').exists()).toBe(true);
        expect(
            wrapper.find('a[href="/api/v1/files/bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"]').exists(),
        ).toBe(true);
    });

    it("previews with a dry-run and only then enables the import", async () => {
        requestMock
            .mockResolvedValueOnce(CATALOG)
            .mockResolvedValueOnce(PREVIEW_REPORT)
            .mockResolvedValueOnce(IMPORT_REPORT)
            .mockResolvedValueOnce(CATALOG);
        const wrapper = await mountView();

        const importButton = wrapper.find('[data-testid="harness-import"]');
        expect(importButton.attributes("disabled")).toBeDefined();

        await wrapper.find('[data-testid="harness-preview"]').trigger("click");
        await flushPromises();

        expect(requestMock).toHaveBeenNthCalledWith(
            2,
            "/harness/imports?sourceKind=dsh&dryRun=true",
            expect.anything(),
        );
        expect(wrapper.find('[data-testid="harness-import-report"]').exists()).toBe(true);
        expect(
            wrapper.find('[data-testid="harness-import"]').attributes("disabled"),
        ).toBeUndefined();

        await wrapper.find('[data-testid="harness-import"]').trigger("click");
        await flushPromises();

        expect(requestMock).toHaveBeenNthCalledWith(
            3,
            "/harness/imports?sourceKind=dsh&dryRun=false",
            expect.anything(),
        );
        expect(requestMock).toHaveBeenNthCalledWith(4, "/harness/history", expect.anything());
    });

    it("offers adapters seen only in detections and requires an explicit choice", async () => {
        requestMock
            .mockResolvedValueOnce(MULTI_ADAPTER_CATALOG)
            .mockResolvedValueOnce(PREVIEW_REPORT);
        const wrapper = await mountView();

        const select = wrapper.find<HTMLSelectElement>(
            '[data-testid="harness-import-wizard"] select',
        );
        expect(select.element.value).toBe("");
        expect(select.findAll("option").map((option) => option.text())).toEqual([
            "请选择来源",
            "dsh — dsh (仅探测)",
            "codex — codex (仅探测)",
        ]);

        expect(
            wrapper.find('[data-testid="harness-preview"]').attributes("disabled"),
        ).toBeDefined();
        expect(wrapper.text()).toContain("存在多个来源适配器，请先选择来源。");

        await select.setValue("codex");
        expect(
            wrapper.find('[data-testid="harness-preview"]').attributes("disabled"),
        ).toBeUndefined();

        await wrapper.find('[data-testid="harness-preview"]').trigger("click");
        await flushPromises();
        expect(requestMock).toHaveBeenNthCalledWith(
            2,
            "/harness/imports?sourceKind=codex&dryRun=true",
            expect.anything(),
        );
    });

    it("renders an explicit DSH unavailable state when no projection is returned", async () => {
        requestMock
            .mockResolvedValueOnce(CATALOG)
            .mockResolvedValueOnce({ ...DETAIL, dshUnavailableReason: null });
        const wrapper = await mountView();

        await wrapper.find(`[data-session-id="${SESSION.sessionId}"]`).trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="harness-dsh-unavailable"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="harness-dsh-tree"]').exists()).toBe(false);
    });

    it("reveals the full Postgres detection row in the advanced view", async () => {
        requestMock.mockResolvedValueOnce(CATALOG);
        const wrapper = await mountView();

        expect(wrapper.find('[data-testid="harness-detection-advanced"]').exists()).toBe(false);
        await wrapper.find('[data-testid="harness-detections-advanced-toggle"]').trigger("click");

        const advanced = wrapper.find('[data-testid="harness-detection-advanced"]');
        expect(advanced.exists()).toBe(true);
        expect(advanced.text()).toContain("归一化 schema");
        expect(advanced.text()).toContain("投影域");
        expect(advanced.text()).toContain("metadata-only");
    });

    it("fails closed when the session detail or import report is malformed", async () => {
        requestMock
            .mockResolvedValueOnce(CATALOG)
            .mockResolvedValueOnce({})
            .mockResolvedValueOnce({});
        const wrapper = await mountView();

        await wrapper.find(`[data-session-id="${SESSION.sessionId}"]`).trigger("click");
        await flushPromises();
        expect(wrapper.text()).toContain("读取导入历史失败。");
        expect(wrapper.find('[data-testid="harness-session-detail"]').exists()).toBe(false);

        await wrapper.find('[data-testid="harness-preview"]').trigger("click");
        await flushPromises();
        expect(wrapper.text()).toContain("操作失败，请重试。");
        expect(wrapper.find('[data-testid="harness-import-report"]').exists()).toBe(false);
    });
});
