import { describe, it, expect, beforeEach } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { defineComponent, h, nextTick, ref, type PropType } from "vue";
import { createPinia } from "pinia";
import { createI18n } from "vue-i18n";
import ApprovalModal from "../components/ApprovalModal.vue";
import type * as apiModule from "../../../../composables/api";
import type { ApprovalPolicyShape, ApprovalRequest } from "../../../../types";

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
    locale: "en",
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

beforeEach(() => {
    i18n.global.locale.value = "en";
});

describe("ApprovalModal (part 2/2)", () => {
    it("submits optional rejection feedback as a structured decision", async () => {
        const wrapper = mountModal({ approval: baseApproval, show: true });
        await wrapper
            .find('[data-testid="approval-feedback"]')
            .setValue("  I need a narrower path  ");
        await wrapper.find('[data-testid="approval-reject"]').trigger("click");

        expect(wrapper.emitted("reject")).toEqual([
            [{ decision: "reject", feedback: "I need a narrower path", requestId: REQUEST_ID }],
        ]);
    });

    it("does not submit feedback beyond the server limit", async () => {
        const wrapper = mountModal({ approval: baseApproval, show: true });
        await wrapper.find('[data-testid="approval-feedback"]').setValue("x".repeat(513));

        expect(
            wrapper.find('[data-testid="approval-reject"]').attributes("disabled"),
        ).toBeDefined();
        await wrapper.find('[data-testid="approval-reject"]').trigger("click");
        expect(wrapper.emitted("reject")).toBeUndefined();
    });

    it("closes via the X button with a dismiss and never a decision", async () => {
        const wrapper = mountModal({ approval: baseApproval, show: true });
        await wrapper.find('[data-testid="approval-feedback"]').setValue("  \n  ");

        await wrapper.find("button[aria-label]").trigger("click");

        expect(wrapper.emitted("dismiss")).toHaveLength(1);
        expect(wrapper.emitted("reject")).toBeUndefined();
        expect(wrapper.emitted("approve")).toBeUndefined();
    });

    it("dismisses on Escape without granting or rejecting", async () => {
        const wrapper = mountModal({ approval: baseApproval, show: true });

        document.dispatchEvent(new KeyboardEvent("keydown", { key: "Escape" }));
        await nextTick();

        expect(wrapper.emitted("dismiss")).toHaveLength(1);
        expect(wrapper.emitted("reject")).toBeUndefined();
        expect(wrapper.emitted("approve")).toBeUndefined();
    });

    it("keeps surface Enter as exactly one allow-once decision", async () => {
        const wrapper = mountModal({ approval: baseApproval, show: true }),
            content = wrapper.find(".approval-content");

        await content.trigger("keydown", { key: "Enter" });
        await content.trigger("keydown", { key: "Enter" });

        expect(wrapper.emitted("approve")).toEqual([[{ decision: "once", requestId: REQUEST_ID }]]);
        expect(wrapper.emitted("approve")).toHaveLength(1);
    });

    it("renders the draft-kept copy, not the raw i18n key, when resolved elsewhere", async () => {
        const wrapper = mountModal({
            approval: baseApproval,
            show: true,
            resolvedElsewhere: true,
        });
        await flushPromises();

        const notice = wrapper.find('[data-testid="approval-resolved-elsewhere"]');
        expect(notice.exists()).toBe(true);
        expect(notice.text()).toContain("This approval was handled in another window.");
        expect(notice.text()).toContain("Your draft is kept");
        expect(notice.text()).not.toContain("approvalResolvedElsewhereDraftKept");
    });

    it("restores focus to the triggering element after a dismiss close", async () => {
        const trigger = document.createElement("button");
        trigger.textContent = "reopen chat input";
        document.body.appendChild(trigger);
        trigger.focus();

        const wrapper = mount(ApprovalModal, {
            props: { approval: baseApproval, show: false },
            attachTo: document.body,
            global: { plugins: [i18n] },
        });
        await wrapper.setProps({ show: true });
        await flushPromises();
        expect(document.activeElement).toBe(
            wrapper.find('[data-testid="approval-approve"]').element,
        );

        await wrapper.setProps({ show: false });
        await flushPromises();

        expect(document.activeElement).toBe(trigger);
        wrapper.unmount();
        trigger.remove();
    });

    it("does not offer saved rules without structured policy evidence", async () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                policy: { ...policy, shape: "interpreter" },
            },
            show: true,
        });
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(false);

        await wrapper.setProps({ approval: baseApproval });
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(false);
    });

    it("requires nonblank resources and explicit wildcard confirmation", async () => {
        const wrapper = mountModal({ approval: { ...baseApproval, policy }, show: true });
        await wrapper.find('[data-testid="approval-save-rule"]').trigger("click");

        const confirm = wrapper.find('[data-testid="approval-save-confirm-button"]');
        expect(confirm.attributes("disabled")).toBeDefined();
        await wrapper.find('[data-testid="approval-rule-resource"]').setValue("*");
        await wrapper.vm.$nextTick();
        expect(wrapper.find('[data-testid="approval-rule-wildcard-confirm"]').exists()).toBe(true);
        expect(confirm.attributes("disabled")).toBeDefined();

        await wrapper.find('[data-testid="approval-rule-wildcard-confirm"]').setValue(true);
        await confirm.trigger("click");
        expect(wrapper.emitted("approve")).toEqual([
            [
                {
                    decision: "saved",
                    layer: "workspace",
                    rule: { resource: "*" },
                    requestId: REQUEST_ID,
                },
            ],
        ]);
    });

    it("does not submit a resource beyond the server limit", async () => {
        const wrapper = mountModal({ approval: { ...baseApproval, policy }, show: true });
        await wrapper.find('[data-testid="approval-save-rule"]').trigger("click");
        await wrapper.find('[data-testid="approval-rule-resource"]').setValue("x".repeat(513));

        expect(
            wrapper.find('[data-testid="approval-save-confirm-button"]').attributes("disabled"),
        ).toBeDefined();
        await wrapper.find('[data-testid="approval-save-confirm-button"]').trigger("click");
        expect(wrapper.emitted("approve")).toBeUndefined();
    });

    it("returns to the decision view from saved-rule confirmation on Escape without deciding", async () => {
        const wrapper = mountModal({ approval: { ...baseApproval, policy }, show: true });
        await wrapper.find('[data-testid="approval-save-rule"]').trigger("click");
        expect(wrapper.find('[data-testid="approval-save-confirm"]').exists()).toBe(true);

        await wrapper
            .find('[data-testid="approval-rule-resource"]')
            .trigger("keydown", { key: "Escape" });
        await nextTick();

        expect(wrapper.find('[data-testid="approval-save-confirm"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(true);
        expect(wrapper.emitted("reject")).toBeUndefined();
        expect(wrapper.emitted("approve")).toBeUndefined();
        expect(wrapper.emitted("dismiss")).toBeUndefined();
    });

    it("traps focus within its own teleported modal when another modal is open", async () => {
        const mountAttached = (requestId: string) =>
                mount(ApprovalModal, {
                    props: { approval: { ...baseApproval, requestId }, show: true },
                    attachTo: document.body,
                    global: { plugins: [i18n] },
                }),
            first = mountAttached(REQUEST_ID),
            second = mountAttached(SECOND_REQUEST_ID);
        await nextTick();

        const secondLast = second.find('[data-testid="approval-feedback"]');
        (secondLast.element as HTMLElement).focus();
        document.dispatchEvent(
            new KeyboardEvent("keydown", { key: "Tab", bubbles: true, cancelable: true }),
        );

        expect(document.activeElement).toBe(second.find("button[aria-label]").element);
        first.unmount();
        second.unmount();
    });

    it("disables every decision and emits no duplicate event while busy", async () => {
        const wrapper = mountModal({ approval: baseApproval, show: true, busy: true }),
            decisionButtons = wrapper
                .findAll("button")
                .filter((button) => button.attributes("data-testid")?.startsWith("approval-"));
        expect(decisionButtons.length).toBeGreaterThan(0);
        expect(decisionButtons.every((button) => button.attributes("disabled") !== undefined)).toBe(
            true,
        );

        await wrapper.find('[data-testid="approval-approve"]').trigger("click");
        expect(wrapper.emitted("approve")).toBeUndefined();

        await wrapper.setProps({ busy: false });
        await wrapper.find('[data-testid="approval-approve"]').trigger("click");
        await wrapper.find('[data-testid="approval-approve"]').trigger("click");
        expect(wrapper.emitted("approve")).toHaveLength(1);
    });

    it("does not render when show is false", () => {
        const wrapper = mountModal({ approval: baseApproval, show: false });
        expect(wrapper.find('[class*="fixed"]').exists()).toBe(false);
    });
});

describe("ApprovalModal reuse-tier gating", () => {
    it("offers once, session and saved for structured non-delete tools with no gate reason", () => {
        const wrapper = mountModal({ approval: { ...baseApproval, policy }, show: true });

        expect(wrapper.find('[data-testid="approval-approve"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="approval-allow-session"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="approval-tier-gate-reason"]').exists()).toBe(false);
    });

    it("offers only once and explains the missing shape evidence when policy is absent", async () => {
        const wrapper = mountModal({ approval: baseApproval, show: true });

        expect(wrapper.find('[data-testid="approval-approve"]').exists()).toBe(true);
        expect(
            wrapper.find('[data-testid="approval-allow-session"]').attributes("disabled"),
        ).toBeDefined();
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-tier-gate-reason"]').text()).toBe(
            "Shape evidence unavailable; only allow once is offered",
        );

        await wrapper.find('[data-testid="approval-approve"]').trigger("click");
        expect(wrapper.emitted("approve")).toEqual([[{ decision: "once", requestId: REQUEST_ID }]]);
    });

    it("fails closed to once only for a shape outside the contract", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                policy: { ...policy, shape: "legacy" as ApprovalPolicyShape },
            },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-approve"]').exists()).toBe(true);
        expect(
            wrapper.find('[data-testid="approval-allow-session"]').attributes("disabled"),
        ).toBeDefined();
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-tier-gate-reason"]').text()).toBe(
            "Shape evidence unavailable; only allow once is offered",
        );
        // The out-of-contract value renders verbatim instead of failing the label lookup.
        expect(wrapper.find('[data-testid="approval-evidence-shape"]').text()).toBe("legacy");
    });

    it("keeps once and session, hides saved, and explains the ceiling for interpreter shapes", () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, policy: { ...policy, shape: "interpreter" } },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-approve"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="approval-allow-session"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-tier-gate-reason"]').text()).toBe(
            "Interpreter tools cannot save persistent rules",
        );
    });

    it("offers only once and explains the ceiling for opaque shapes", () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, policy: { ...policy, shape: "opaque" } },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-approve"]').exists()).toBe(true);
        expect(
            wrapper.find('[data-testid="approval-allow-session"]').attributes("disabled"),
        ).toBeDefined();
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-tier-gate-reason"]').text()).toBe(
            "Opaque tools only allow once",
        );
    });

    it("offers only once and explains the ceiling for structured delete actions", async () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, policy: { ...policy, actionClass: "delete" } },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-approve"]').exists()).toBe(true);
        expect(
            wrapper.find('[data-testid="approval-allow-session"]').attributes("disabled"),
        ).toBeDefined();
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-tier-gate-reason"]').text()).toBe(
            "Delete actions only allow once",
        );

        await wrapper.find('[data-testid="approval-approve"]').trigger("click");
        expect(wrapper.emitted("approve")).toEqual([[{ decision: "once", requestId: REQUEST_ID }]]);
    });

    it("keeps unclassified tools on the existing notice without duplicating the gate reason", () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, policy: unclassifiedPolicy },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-unclassified-notice"]').exists()).toBe(true);
        expect(
            wrapper.find('[data-testid="approval-allow-session"]').attributes("disabled"),
        ).toBeDefined();
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-tier-gate-reason"]').exists()).toBe(false);
    });
});
