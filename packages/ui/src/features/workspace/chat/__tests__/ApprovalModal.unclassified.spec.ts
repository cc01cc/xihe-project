import { describe, it, expect, beforeEach, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { defineComponent, h, nextTick, ref, type PropType } from "vue";
import { createPinia } from "pinia";
import { createI18n } from "vue-i18n";
import ApprovalModal from "../components/ApprovalModal.vue";
import { ApiError, api } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import type { ApprovalRequest } from "../../../../types";
import { setSelectValue } from "../../../../test-utils/select";

vi.mock("../../../../composables/api", async (importOriginal) => {
    const actual = await importOriginal<typeof apiModule>();
    return {
        ...actual,
        api: {
            ...actual.api,
            upsertPolicyToolFace: vi.fn<typeof apiModule.api.upsertPolicyToolFace>(),
        },
    };
});

const REQUEST_ID = "11111111-1111-4111-8111-111111111111",
    SECOND_REQUEST_ID = "22222222-2222-4222-8222-222222222222",
    RUN_ID = "33333333-3333-4333-8333-333333333333",
    SESSION_ID = "44444444-4444-4444-8444-444444444444";

const i18n = createI18n({
    legacy: false,
    locale: "en" as "en" | "zh-Hans",
    messages: {
        en: {
            resources: { toolDescriptors: { tools: { write_file: { name: "Write file" } } } },
            workspace: {
                approvalResolvedElsewhere: "This approval was handled in another window.",
                approvalResolvedElsewhereDraftKept:
                    "Your draft is kept; you can copy it, but submitting is disabled.",
            },
            // 动作类别词表（`src/lib/actionClassLabels.ts` 的 ACTION_VERB_KEYS）：
            // 卡片在 first screen 就渲染它们，夹具缺键会显示裸键（`expectNoRawI18nKey` 的判据）。
            common: {
                close: "Close",
                saving: "Saving...",
                actionClassRead: "Read",
                actionClassWrite: "Write",
                actionClassExecute: "Execute",
                actionClassDelete: "Delete",
                actionClassManage: "Manage",
            },
            chat: {
                approvalDispatchUnknown:
                    "Recovery retry required: the previous approval dispatch did not report a result. Choose a decision to retry it; no decision is sent automatically.",
                approvalApplicant: "Applicant",
                approvalUnknownApplicant: "Unknown applicant",
                approvalTarget: "Affected target",
                approvalTechnicalDetails: "Technical details",
                approvalAdvancedOptions: "Advanced options",
                approvalStatePending: "Pending approval",
                approvalStateDispatching: "Submitting decision…",
                approvalStateDecided: "Decided",
                approvalStateApproved: "Allowed",
                approvalStateRejected: "Rejected",
                approvalStateExpired: "Expired",
                approvalStateDispatchUnknown: "Awaiting confirmation",
                approvalApplicantId: "Applicant ID",
                approvalToolLabel: "Tool",
                approvalSessionUnavailable: "Only one-time approval is available for this action.",
                approvalRequired: "Approval Required",
                approvalDescription: "Review this action",
                approvalActionToolFallback: "Run tool {tool}",
                approvalAction: "Action",
                approvalTargetUnspecified: "No target provided",
                approvalDetails: "Parameter preview",
                approvalDetailsRaw: "Raw arguments (technical detail)",
                approvalDetailUnspecified: "Not specified",
                approvalDetailWorkspaceRoot: "Workspace root",
                approvalEvidence: "Policy evidence",
                approvalEvidenceActionClass: "Action class",
                approvalEvidenceShape: "Tool shape",
                approvalEvidenceMatchedRule: "Matched rule",
                approvalEvidenceSourceLayer: "Effective layer",
                approvalEvidenceReason: "Reason",
                approvalEvidenceMode: "Mode",
                approvalEvidenceModeAtGrant: "Mode at decision",
                approvalEvidenceUnavailable: "Policy evidence unavailable",
                approvalConclusionExplicitAllow:
                    "An explicit rule matched; this call is allowed by it.",
                approvalConclusionExplicitAsk:
                    "An explicit rule matched; this call requires your confirmation.",
                approvalConclusionExplicitDeny: "An explicit rule matched; this call is denied.",
                approvalConclusionDefaultAllow:
                    "No explicit rule matched; the {layer} default policy allows this call.",
                approvalConclusionDefaultAsk:
                    "No explicit rule matched; the {layer} default policy requires confirmation.",
                approvalConclusionDefaultDeny:
                    "No explicit rule matched; the {layer} default policy denies this call.",
                approvalConclusionBuiltinAllow:
                    "No explicit rule matched; the built-in default policy allows this call.",
                approvalConclusionBuiltinAsk:
                    "No explicit rule matched; the built-in default policy requires confirmation.",
                approvalConclusionBuiltinDeny:
                    "No explicit rule matched; the built-in default policy denies this call.",
                approvalBasisExplicit: "Basis: rule {rule}, effective at {layer}.",
                approvalBasisDefault:
                    "Basis: {layer} is the effective configured layer for action class {actionClass}; no explicit rule matched.",
                approvalBasisBuiltin:
                    "Basis: no configured layer supplies a policy, so the built-in default layer falls back to action class {actionClass}.",
                approvalOriginCpGate: "Policy gate",
                approvalOriginAgentRelay: "Model request",
                approvalLayerBuiltin: "Built-in layer",
                approvalLayerInstance: "Instance layer",
                approvalLayerUser: "User layer",
                approvalLayerWorkspace: "Workspace layer",
                approvalLayerWorkspaceDefault: "Workspace default layer",
                approvalLayerSession: "Session layer",
                approvalLayerPerCall: "Per-call layer",
                approvalModeManual: "Manual approval",
                approvalModeAuto: "Auto allow",

                approvalModeUnavailable: "Not provided",
                approvalShapeStructured: "Structured",
                approvalShapeInterpreter: "Interpreter",
                approvalShapeOpaque: "Opaque",
                approvalShapeInterpreterWarning: "Interpreter warning",
                approvalShapeOpaqueWarning: "Opaque warning",
                approvalTierGateDelete: "Delete actions only allow once",
                approvalTierGateOpaque: "Opaque tools only allow once",
                approvalTierGateInterpreter: "Interpreter tools cannot save persistent rules",
                approvalTierGateShapeUnavailable:
                    "Shape evidence unavailable; only allow once is offered",
                approvalAllowOnce: "Allow once",
                approvalAllowSession: "Allow in this session",
                approvalSaveRule: "Save as rule",
                approvalRejectFeedbackLabel: "Rejection feedback",
                approvalRejectFeedbackOptional: "Optional feedback",
                approvalRejectFeedbackTooLong: "Feedback too long",
                approvalRejectFeedbackPlaceholder: "Why reject?",
                approvalSaveRuleTitle: "Confirm saved rule",
                approvalSaveRuleDescription: "Choose scope",
                approvalRuleLayer: "Save to layer",
                approvalRuleResource: "Resource range",
                approvalRuleResourceUnset: "Not set",
                approvalRuleResourceRequired: "Enter a non-blank resource range.",
                approvalRuleResourceTooLong: "Resource range too long",
                approvalRuleWildcardConfirmation: "Confirm all resources",
                approvalRuleWildcardConfirmationRequired: "Confirm all resources explicitly",
                approvalRulePreview: "Rule preview",
                approvalRuleEffect: "Effect",
                approvalRuleAllow: "Allow",
                approvalRuleActionClassDerived: "Derived by server",
                approvalPersistentWarning: "Persistent warning",
                approvalPreflightUnavailable: "Preflight unavailable",
                approvalSaveBack: "Back",
                approvalSaveConfirm: "Confirm save",
                reject: "Reject",
                approvalUnclassifiedNotice:
                    "Unclassified tool defaults to ask; only an owner or admin can classify it.",
                approvalClassifyAndAllow: "Classify and allow",
                approvalClassifyTitle: "Classify the tool and allow this call",
                approvalClassifyDescription:
                    "Classification is persisted and this approval applies once.",
                approvalClassifyActionClass: "Action class",
                approvalClassifyActionClassPlaceholder: "e.g. read",
                approvalClassifyActionClassRequired: "Enter an action class.",
                approvalClassifyShape: "Tool shape",
                approvalClassifyAuthorityHint: "Classification authority: workspace OWNER / ADMIN.",
                approvalClassifyBack: "Back",
                approvalClassifySubmit: "Confirm classification and allow once",
                approvalClassifyFailed: "Classification failed",
                approvalClassifyRequiresOnce: "Unclassified tools can only be allowed once.",
            },
        },
    },
});

const baseApproval: ApprovalRequest = {
    requestId: REQUEST_ID,
    runId: RUN_ID,
    sessionId: SESSION_ID,
    tool: "write_file",
    action: "write file",
    details: "/test.txt",
    state: "pending",
};

const policy = {
    effect: "ask" as const,
    sourceLayer: "workspace" as const,
    matchedRule: "write:/test.txt",
    reason: "No allow rule matched",
    mode: "manual" as const,
    actionClass: "write",
    shape: "structured" as const,
};

function mountModal(props: {
    approval: ApprovalRequest | null;
    show: boolean;
    busy?: boolean;
    error?: string | null;
    canClassify?: boolean;
    resolvedElsewhere?: boolean;
}) {
    // 审批反馈草稿属于父层；测试挂载需模拟 v-model:draft 回写。
    // props 显式声明（不用 `Object.keys(props)`）：后者让 Host 的 props 退化为空对象，
    // `h(ApprovalModal, …)` 与 `wrapper.setProps` 都会丢失组件契约。
    const Host = defineComponent({
        props: {
            approval: { type: Object as PropType<ApprovalRequest | null>, required: true },
            show: { type: Boolean, required: true },
            busy: Boolean,
            error: { type: String as PropType<string | null>, default: null },
            canClassify: Boolean,
            resolvedElsewhere: Boolean,
        },
        emits: ["approve", "reject", "dismiss"],
        setup(hostProps, { emit }) {
            const draft = ref("");
            return () =>
                h(ApprovalModal, {
                    ...hostProps,
                    draft: draft.value,
                    "onUpdate:draft": (value: string) => {
                        draft.value = value;
                    },
                    onApprove: (value) => emit("approve", value),
                    onReject: (value) => emit("reject", value),
                    onDismiss: () => emit("dismiss"),
                });
        },
    });
    return mount(Host, { props, global: { plugins: [i18n, createPinia()] } });
}

const unclassifiedPolicy = {
    ...policy,
    actionClass: "unclassified",
    shape: "opaque" as const,
};

type ToolFaceWriteResult = Awaited<ReturnType<typeof api.upsertPolicyToolFace>>;

function classifiedFace(overrides: Partial<ToolFaceWriteResult> = {}): ToolFaceWriteResult {
    return {
        id: "face-1",
        scope: "workspace",
        ownerId: "workspace-1",
        tool: "mcp__third_party__do",
        actionClass: "read",
        shape: "opaque",
        ...overrides,
    };
}

function deferredToolFaceWrite() {
    let resolveWrite!: (value: ToolFaceWriteResult) => void;
    const promise = new Promise<ToolFaceWriteResult>((resolve) => {
        resolveWrite = resolve;
    });
    return {
        promise,
        resolve: (value: ToolFaceWriteResult) => resolveWrite(value),
    };
}

beforeEach(() => {
    i18n.global.locale.value = "en";
});

describe("ApprovalModal unclassified classification", () => {
    beforeEach(() => {
        vi.mocked(api.upsertPolicyToolFace).mockReset();
    });

    it("offers the classify entry only to authorized users and never auto-approves", async () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, policy: unclassifiedPolicy },
            show: true,
            canClassify: true,
        });
        await nextTick();

        expect(wrapper.find('[data-testid="approval-unclassified-notice"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="approval-classify-entry"]').exists()).toBe(true);
        // Unclassified tools can never materialize session or saved rules.
        expect(
            wrapper.find('[data-testid="approval-allow-session"]').attributes("disabled"),
        ).toBeDefined();
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(false);
        expect(wrapper.emitted("approve")).toBeUndefined();
        expect(wrapper.emitted("reject")).toBeUndefined();

        await wrapper.setProps({ canClassify: false });
        expect(wrapper.find('[data-testid="approval-classify-entry"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-unclassified-notice"]').exists()).toBe(true);
    });

    it("marks the classification step and hides the main decision buttons", async () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, tool: "mcp__third_party__do", policy: unclassifiedPolicy },
            show: true,
            canClassify: true,
        });

        await wrapper.find('[data-testid="approval-classify-entry"]').trigger("click");
        await nextTick();

        const content = wrapper.find('[data-testid="approval-modal-content"]');
        expect(content.find('[data-testid="approval-classifying"]').exists()).toBe(true);
        // 分类步骤打开时，主决策按钮整块不渲染（不是仅 disabled）。
        expect(content.find('[data-testid="approval-approve"]').exists()).toBe(false);
        expect(content.find('[data-testid="approval-reject"]').exists()).toBe(false);
        expect(wrapper.emitted("approve")).toBeUndefined();
    });

    it("classifies the tool first and only then emits a one-shot approve", async () => {
        vi.mocked(api.upsertPolicyToolFace).mockResolvedValue({
            id: "face-1",
            scope: "workspace",
            ownerId: "workspace-1",
            tool: "mcp__third_party__do",
            actionClass: "read",
            shape: "structured",
        });
        const wrapper = mountModal({
            approval: { ...baseApproval, tool: "mcp__third_party__do", policy: unclassifiedPolicy },
            show: true,
            canClassify: true,
        });

        await wrapper.find('[data-testid="approval-classify-entry"]').trigger("click");
        expect(wrapper.find('[data-testid="approval-classifying"]').exists()).toBe(true);
        expect(api.upsertPolicyToolFace).not.toHaveBeenCalled();
        expect(wrapper.emitted("approve")).toBeUndefined();

        expect(
            wrapper.find('[data-testid="approval-classify-submit"]').attributes("disabled"),
        ).toBeDefined();
        await wrapper.find('[data-testid="approval-classify-action-class"]').setValue("read");
        await setSelectValue(wrapper, '[data-testid="approval-classify-shape"]', "structured");
        await wrapper.find('[data-testid="approval-classify-submit"]').trigger("click");
        await flushPromises();

        expect(api.upsertPolicyToolFace).toHaveBeenCalledWith({
            scope: "workspace",
            tool: "mcp__third_party__do",
            actionClass: "read",
            shape: "structured",
        });
        expect(wrapper.emitted("approve")).toEqual([[{ decision: "once", requestId: REQUEST_ID }]]);
        expect(wrapper.emitted("reject")).toBeUndefined();
    });

    it("does not approve when classification fails and keeps the step usable", async () => {
        vi.mocked(api.upsertPolicyToolFace).mockRejectedValueOnce(
            new ApiError({
                status: 403,
                code: "FORBIDDEN",
                detail: "classification requires workspace OWNER or ADMIN",
                requestId: "test",
            }),
        );
        const wrapper = mountModal({
            approval: { ...baseApproval, tool: "mcp__third_party__do", policy: unclassifiedPolicy },
            show: true,
            canClassify: true,
        });

        await wrapper.find('[data-testid="approval-classify-entry"]').trigger("click");
        await wrapper.find('[data-testid="approval-classify-action-class"]').setValue("read");
        await wrapper.find('[data-testid="approval-classify-submit"]').trigger("click");
        await flushPromises();

        expect(wrapper.find('[data-testid="approval-classifying"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="approval-classify-error"]').exists()).toBe(true);
        // 分类失败提示只放可读文案；码与 CP 英文 detail 不再直出（改前 `toContain("FORBIDDEN")`
        // 把缺陷钉成了契约）。
        const classifyErrorText = wrapper.find('[data-testid="approval-classify-error"]').text();
        expect(classifyErrorText).not.toContain("FORBIDDEN");
        expect(classifyErrorText).not.toContain("classification requires");
        expect(wrapper.emitted("approve")).toBeUndefined();

        // The failure releases the submit guard and the same request can be classified again.
        expect(
            wrapper.find('[data-testid="approval-classify-submit"]').attributes("disabled"),
        ).toBeUndefined();
        vi.mocked(api.upsertPolicyToolFace).mockResolvedValueOnce({
            id: "face-1",
            scope: "workspace",
            ownerId: "workspace-1",
            tool: "mcp__third_party__do",
            actionClass: "read",
            shape: "structured",
        });
        await wrapper.find('[data-testid="approval-classify-submit"]').trigger("click");
        await flushPromises();

        expect(wrapper.emitted("approve")).toEqual([[{ decision: "once", requestId: REQUEST_ID }]]);
    });

    it("does not freeze the next request after a failed classification", async () => {
        vi.mocked(api.upsertPolicyToolFace).mockRejectedValueOnce(
            new ApiError({
                status: 403,
                code: "FORBIDDEN",
                detail: "classification requires workspace OWNER or ADMIN",
                requestId: "test",
            }),
        );
        const wrapper = mountModal({
            approval: { ...baseApproval, tool: "mcp__third_party__do", policy: unclassifiedPolicy },
            show: true,
            canClassify: true,
        });

        await wrapper.find('[data-testid="approval-classify-entry"]').trigger("click");
        await wrapper.find('[data-testid="approval-classify-action-class"]').setValue("read");
        await wrapper.find('[data-testid="approval-classify-submit"]').trigger("click");
        await flushPromises();
        expect(wrapper.find('[data-testid="approval-classify-error"]').exists()).toBe(true);

        await wrapper.setProps({
            approval: {
                ...baseApproval,
                requestId: SECOND_REQUEST_ID,
                tool: "mcp__third_party__do",
                policy: unclassifiedPolicy,
            },
        });
        vi.mocked(api.upsertPolicyToolFace).mockResolvedValueOnce({
            id: "face-2",
            scope: "workspace",
            ownerId: "workspace-1",
            tool: "mcp__third_party__do",
            actionClass: "read",
            shape: "opaque",
        });

        expect(wrapper.find('[data-testid="approval-classifying"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-classify-error"]').exists()).toBe(false);
        await wrapper.find('[data-testid="approval-classify-entry"]').trigger("click");
        await wrapper.find('[data-testid="approval-classify-action-class"]').setValue("read");
        await wrapper.find('[data-testid="approval-classify-submit"]').trigger("click");
        await flushPromises();

        expect(wrapper.emitted("approve")).toEqual([
            [{ decision: "once", requestId: SECOND_REQUEST_ID }],
        ]);
    });

    it("aborts a classification whose request changed while the write was in flight", async () => {
        const pendingWrite = deferredToolFaceWrite();
        vi.mocked(api.upsertPolicyToolFace).mockReturnValueOnce(pendingWrite.promise);
        const wrapper = mountModal({
            approval: { ...baseApproval, tool: "mcp__third_party__do", policy: unclassifiedPolicy },
            show: true,
            canClassify: true,
        });

        await wrapper.find('[data-testid="approval-classify-entry"]').trigger("click");
        await wrapper.find('[data-testid="approval-classify-action-class"]').setValue("read");
        await wrapper.find('[data-testid="approval-classify-submit"]').trigger("click");
        expect(
            wrapper.find('[data-testid="approval-classify-submit"]').attributes("disabled"),
        ).toBeDefined();

        await wrapper.setProps({
            approval: {
                ...baseApproval,
                requestId: SECOND_REQUEST_ID,
                tool: "mcp__third_party__do",
                policy: unclassifiedPolicy,
            },
        });
        pendingWrite.resolve(classifiedFace());
        await flushPromises();

        expect(wrapper.emitted("approve")).toBeUndefined();
        expect(wrapper.emitted("reject")).toBeUndefined();
        // No state leak: the stale write neither keeps the step busy nor blocks the new request.
        expect(
            wrapper.find('[data-testid="approval-classify-entry"]').attributes("disabled"),
        ).toBeUndefined();
        expect(
            wrapper.find('[data-testid="approval-approve"]').attributes("disabled"),
        ).toBeUndefined();

        vi.mocked(api.upsertPolicyToolFace).mockResolvedValueOnce(classifiedFace());
        await wrapper.find('[data-testid="approval-classify-entry"]').trigger("click");
        await wrapper.find('[data-testid="approval-classify-action-class"]').setValue("read");
        await wrapper.find('[data-testid="approval-classify-submit"]').trigger("click");
        await flushPromises();

        expect(wrapper.emitted("approve")).toEqual([
            [{ decision: "once", requestId: SECOND_REQUEST_ID }],
        ]);
    });

    it("cancels an in-flight classification with Escape without emitting or sticking", async () => {
        const pendingWrite = deferredToolFaceWrite();
        vi.mocked(api.upsertPolicyToolFace).mockReturnValueOnce(pendingWrite.promise);
        const wrapper = mountModal({
            approval: { ...baseApproval, tool: "mcp__third_party__do", policy: unclassifiedPolicy },
            show: true,
            canClassify: true,
        });

        await wrapper.find('[data-testid="approval-classify-entry"]').trigger("click");
        await wrapper.find('[data-testid="approval-classify-action-class"]').setValue("read");
        await wrapper.find('[data-testid="approval-classify-submit"]').trigger("click");
        expect(
            wrapper.find('[data-testid="approval-classify-submit"]').attributes("disabled"),
        ).toBeDefined();

        await wrapper.find(".approval-content").trigger("keydown", { key: "Escape" });
        expect(wrapper.find('[data-testid="approval-classifying"]').exists()).toBe(false);

        pendingWrite.resolve(classifiedFace());
        await flushPromises();

        expect(wrapper.emitted("approve")).toBeUndefined();
        expect(wrapper.emitted("reject")).toBeUndefined();

        // The cancelled step is fully released: a fresh classify can still allow once.
        vi.mocked(api.upsertPolicyToolFace).mockResolvedValueOnce(classifiedFace());
        await wrapper.find('[data-testid="approval-classify-entry"]').trigger("click");
        await wrapper.find('[data-testid="approval-classify-action-class"]').setValue("read");
        await wrapper.find('[data-testid="approval-classify-submit"]').trigger("click");
        await flushPromises();

        expect(wrapper.emitted("approve")).toEqual([[{ decision: "once", requestId: REQUEST_ID }]]);
    });

    it("returns to the decision view on Escape without rejecting", async () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, policy: unclassifiedPolicy },
            show: true,
            canClassify: true,
        });

        await wrapper.find('[data-testid="approval-classify-entry"]').trigger("click");
        await wrapper
            .find('[data-testid="approval-classify-action-class"]')
            .trigger("keydown", { key: "Escape" });

        expect(wrapper.find('[data-testid="approval-classifying"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-classify-entry"]').exists()).toBe(true);
        expect(wrapper.emitted("reject")).toBeUndefined();
        expect(wrapper.emitted("approve")).toBeUndefined();
    });

    it("keeps the plain once/reject flow for unclassified tools without authority", async () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, policy: unclassifiedPolicy },
            show: true,
            canClassify: false,
        });
        await wrapper.find('[data-testid="approval-approve"]').trigger("click");

        expect(wrapper.emitted("approve")).toEqual([[{ decision: "once", requestId: REQUEST_ID }]]);
    });
});

describe("ApprovalModal guard advice", () => {
    const hooks = {
        version: 1,
        advisors: [
            {
                kind: "guard",
                verdict: "deny" as const,
                reason: "Guard flags destructive scope",
                at: "2026-11-02T03:00:00Z",
            },
        ],
    };

    it("does not render the retired guard advice block when hooks are present", () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, state: "pending", policy: { ...policy, hooks } },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-guard-advice"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-guard-verdict"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-guard-reason"]').exists()).toBe(false);
    });

    it("renders nothing when the policy has no hooks section (legacy payloads unchanged)", () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, state: "pending", policy },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-guard-advice"]').exists()).toBe(false);
    });

    it("renders nothing when the hooks section carries no advisors", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                state: "pending",
                policy: { ...policy, hooks: { version: 1, advisors: [] } },
            },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-guard-advice"]').exists()).toBe(false);
    });

    /**
     * the save-rule preview rows must not let a long dd squeeze the dt label.
     *
     * Measured on the real page (mock lane 5199, .local/ harness, 1920x1080):
     *  资源范围 dd padded to 320 chars -> dt 21.86x76.75, 4 rendered lines (label broken up)
     * with shrink-0 only -> dt 48x19.19, but the row stays 76.75 tall
     * with both guards -> dt 48x19.19, row 57.56 (only the dd wraps)
     * 动作类别 collapses at a 49-char actionClass and the tool-face form accepts 64.
     * 效果 is a fixed 2-char word (a 32-char dd already collapses it, which nothing can produce)
     *  and is deliberately NOT guarded -- adding the class everywhere is what this card rejects.
     *  Its absence is asserted so the tiering cannot silently drift into "guard all rows".
     */
    it("guards exactly the save-rule preview rows whose dd can be long", async () => {
        const wrapper = mountModal({ approval: { ...baseApproval, policy }, show: true });
        await wrapper.find('[data-testid="approval-save-rule"]').trigger("click");

        const rows = wrapper.find('[data-testid="approval-rule-preview"]').findAll("dl > div");
        expect(rows).toHaveLength(3);

        const [actionClassRow, resourceRow, effectRow] = rows;
        for (const row of [actionClassRow, resourceRow]) {
            expect(row.classes()).toContain("items-start");
            expect(row.get("dt").classes()).toContain("shrink-0");
        }

        expect(effectRow.classes()).not.toContain("items-start");
        expect(effectRow.get("dt").classes()).not.toContain("shrink-0");
    });
});
