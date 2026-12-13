import { describe, it, expect, beforeEach } from "vitest";
import { mount } from "@vue/test-utils";
import { defineComponent, h, nextTick, ref, type PropType } from "vue";
import { createPinia } from "pinia";
import { createI18n } from "vue-i18n";
import ApprovalModal from "../components/ApprovalModal.vue";
import type { ApprovalRequest } from "../../../../types";
import type * as apiModule from "../../../../composables/api";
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
    const Host = defineComponent({
        props: {
            approval: {
                type: Object as PropType<ApprovalRequest | null>,
                required: true,
            },
            show: { type: Boolean, required: true },
            busy: { type: Boolean },
            error: { type: String as PropType<string | null> },
            canClassify: { type: Boolean },
            resolvedElsewhere: { type: Boolean },
        },
        emits: ["approve", "reject", "dismiss"],
        setup(hostProps, { emit }) {
            const draft = ref("");
            return () =>
                h(ApprovalModal, {
                    approval: hostProps.approval,
                    show: hostProps.show,
                    busy: hostProps.busy,
                    error: hostProps.error,
                    canClassify: hostProps.canClassify,
                    resolvedElsewhere: hostProps.resolvedElsewhere,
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

beforeEach(() => {
    i18n.global.locale.value = "en";
});

describe("ApprovalModal (part 1/2)", () => {
    it("localizes the CP tool action and keeps the original only in technical details", async () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                action: "Execute write_file",
                details: JSON.stringify({
                    tool: "write_file",
                    arguments: { path: "self-acceptance.txt" },
                }),
            },
            show: true,
        });
        let first = wrapper.get('[data-testid="approval-first-screen"]');
        expect(first.get('[data-testid="approval-action"]').text()).toBe("Write file");
        expect(first.get('[data-testid="approval-target"]').text()).toBe("self-acceptance.txt");
        expect(first.text()).not.toMatch(/Execute|write_file/);
        expect(wrapper.get('[data-testid="approval-raw-action"]').text()).toBe(
            "Execute write_file",
        );
        i18n.global.mergeLocaleMessage("zh-Hans", {
            resources: { toolDescriptors: { tools: { write_file: { name: "写入文件" } } } },
        });
        // vue-i18n 把初始 locale 收成字面量 `"en"`；这里用同一 ref 的宽类型视图切语言（运行时仍是那个 ref）。
        const localeRef: { value: string } = i18n.global.locale;
        localeRef.value = "zh-Hans";
        await nextTick();
        first = wrapper.get('[data-testid="approval-first-screen"]');
        expect(first.get('[data-testid="approval-action"]').text()).toBe("写入文件");
        expect(first.text()).not.toMatch(/Execute|write_file/);
    });

    it("localizes a gate-created catalog action by tool id even when CP stored the business name", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                origin: "cp_gate",
                action: "写入文件",
                details: JSON.stringify({
                    tool: "write_file",
                    arguments: { path: "self-acceptance.txt" },
                }),
            },
            show: true,
        });

        const first = wrapper.get('[data-testid="approval-first-screen"]');
        expect(first.get('[data-testid="approval-action"]').text()).toBe("Write file");
        expect(first.get('[data-testid="approval-target"]').text()).toBe("self-acceptance.txt");
        expect(wrapper.get('[data-testid="approval-raw-action"]').text()).toBe("写入文件");
    });

    it("keeps the first screen to applicant, action, target, state, and the three decisions", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                applicant: { principalId: "user-1", displayName: "Ada" },
                action: "Write the release note",
                details: JSON.stringify({
                    tool: "write_file",
                    arguments: { path: "docs/release.md", content: "internal body" },
                }),
                policy,
            },
            show: true,
        });

        const first = wrapper.get('[data-testid="approval-first-screen"]');
        expect(first.get('[data-testid="approval-applicant"]').text()).toBe("Ada");
        expect(first.get('[data-testid="approval-action"]').text()).toBe("Write the release note");
        expect(first.get('[data-testid="approval-target"]').text()).toBe("docs/release.md");
        expect(first.get('[data-testid="approval-state"]').text()).toBe("Pending approval");

        for (const term of ["principal", "grant", "o-face", "policy"]) {
            expect(first.text().toLowerCase()).not.toContain(term);
        }
        expect(first.text()).not.toContain("write_file");

        expect(wrapper.find('[data-testid="approval-approve"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="approval-allow-session"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="approval-reject"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(true);
        expect(wrapper.find('[data-testid="approval-feedback"]').exists()).toBe(true);
    });

    it("names an unresolved applicant explicitly instead of leaking an id", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                applicant: { principalId: REQUEST_ID, displayName: null },
            },
            show: true,
        });

        expect(wrapper.get('[data-testid="approval-applicant"]').text()).toBe("Unknown applicant");
        expect(wrapper.get('[data-testid="approval-first-screen"]').text()).not.toContain(
            REQUEST_ID,
        );
    });

    it("keeps a stable target placeholder when the argument shape has no known target", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                action: "Run echo xihe-approval",
                details: JSON.stringify({
                    tool: "execute_command",
                    arguments: { request_id: "req-1", note: "approval drill" },
                }),
            },
            show: true,
        });

        const first = wrapper.get('[data-testid="approval-first-screen"]');
        expect(first.get('[data-testid="approval-action"]').text()).toBe("Run echo xihe-approval");
        expect(first.get('[data-testid="approval-target"]').text()).toBe("No target provided");
    });

    it("keeps CP's catalog business name for tools the UI has no local key for", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                origin: "cp_gate",
                tool: "spawn_agent",
                action: "派生 Agent",
                details: JSON.stringify({ tool: "spawn_agent", arguments: {} }),
            },
            show: true,
        });

        const first = wrapper.get('[data-testid="approval-first-screen"]');
        expect(first.get('[data-testid="approval-action"]').text()).toBe("派生 Agent");
        expect(first.get('[data-testid="approval-target"]').text()).toBe("No target provided");
    });

    it("uses a stable human fallback for a legacy unknown tool instead of a bare wire name", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                tool: "third_party_tool",
                action: "Execute third_party_tool",
                details: JSON.stringify({ tool: "third_party_tool", arguments: {} }),
            },
            show: true,
        });

        expect(
            wrapper
                .get('[data-testid="approval-first-screen"] [data-testid="approval-action"]')
                .text(),
        ).toBe("Run tool third_party_tool");
    });

    it("shows plain-text details as the target when they are not a JSON object", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                action: "Write the release note",
                details: "docs/release.md",
            },
            show: true,
        });

        expect(
            wrapper
                .get('[data-testid="approval-first-screen"] [data-testid="approval-target"]')
                .text(),
        ).toBe("docs/release.md");
    });

    it("keeps a distinct target visible", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                action: "Write the release note",
                details: JSON.stringify({
                    tool: "write_file",
                    arguments: { path: "docs/release.md", content: "body" },
                }),
            },
            show: true,
        });

        expect(
            wrapper
                .get('[data-testid="approval-first-screen"] [data-testid="approval-target"]')
                .text(),
        ).toBe("docs/release.md");
    });

    it("collapses technical evidence and advanced rule actions by default", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                applicant: { principalId: "user-1", displayName: "Ada" },
                policy,
            },
            show: true,
        });
        const technical = wrapper.get('[data-testid="approval-technical-details"]')
            .element as HTMLDetailsElement;
        const advanced = wrapper.get('[data-testid="approval-advanced-options"]')
            .element as HTMLDetailsElement;

        expect(technical.open).toBe(false);
        expect(advanced.open).toBe(false);
        expect(technical.contains(wrapper.get('[data-testid="approval-tool"]').element)).toBe(true);
        expect(
            technical.contains(wrapper.get('[data-testid="approval-evidence-section"]').element),
        ).toBe(true);
        expect(advanced.contains(wrapper.get('[data-testid="approval-save-rule"]').element)).toBe(
            true,
        );
        expect(advanced.contains(wrapper.get('[data-testid="approval-feedback"]').element)).toBe(
            true,
        );
        expect(wrapper.get('[data-testid="approval-first-screen"]').text()).not.toContain(
            "Structured",
        );
    });

    it("covers pending, decided, expired, dispatching, and retry-recovery states", () => {
        const cases = [
            {
                state: "pending" as const,
                label: "Pending approval",
                dataState: "pending",
                blocked: false,
            },
            {
                state: "approved" as const,
                label: "Decided",
                dataState: "decided",
                outcome: "Allowed",
                blocked: true,
            },
            {
                state: "rejected" as const,
                label: "Decided",
                dataState: "decided",
                outcome: "Rejected",
                blocked: true,
            },
            {
                state: "expired" as const,
                label: "Expired",
                dataState: "expired",
                blocked: true,
            },
            {
                state: "dispatching" as const,
                label: "Submitting decision…",
                dataState: "pending",
                blocked: true,
            },
            {
                state: "dispatch_unknown" as const,
                label: "Awaiting confirmation",
                dataState: "dispatch_unknown",
                blocked: false,
            },
        ];

        for (const item of cases) {
            const wrapper = mountModal({
                approval: { ...baseApproval, state: item.state },
                show: true,
            });
            expect(wrapper.get('[data-testid="approval-state"]').text()).toBe(item.label);
            expect(wrapper.get('[data-testid="approval-state"]').attributes("data-state")).toBe(
                item.dataState,
            );
            if ("outcome" in item) {
                expect(wrapper.get('[data-testid="approval-state-outcome"]').text()).toBe(
                    item.outcome,
                );
            } else {
                expect(wrapper.find('[data-testid="approval-state-outcome"]').exists()).toBe(false);
            }
            const approve = wrapper.get('[data-testid="approval-approve"]');
            if (item.blocked) {
                expect(approve.attributes("disabled")).toBeDefined();
            } else {
                expect(approve.attributes("disabled")).toBeUndefined();
            }
            expect(wrapper.find('[data-testid="approval-retry-warning"]').exists()).toBe(
                item.state === "dispatch_unknown",
            );
            wrapper.unmount();
        }
    });

    it("submits a first-screen decision only once even when clicked twice", async () => {
        const wrapper = mountModal({ approval: { ...baseApproval, policy }, show: true });
        const approve = wrapper.get('[data-testid="approval-approve"]');

        await approve.trigger("click");
        await approve.trigger("click");

        expect(wrapper.emitted("approve")).toEqual([[{ decision: "once", requestId: REQUEST_ID }]]);
    });

    it("sends the session decision through the same first-screen button", async () => {
        const wrapper = mountModal({ approval: { ...baseApproval, policy }, show: true });

        await wrapper.get('[data-testid="approval-allow-session"]').trigger("click");

        expect(wrapper.emitted("approve")).toEqual([
            [{ decision: "session", requestId: REQUEST_ID }],
        ]);
    });

    it("renders the tool, action, details, and policy evidence fields", () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, policy: { ...policy, modeAtGrant: "manual" } },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-tool"]').text()).toBe("write_file");
        expect(wrapper.find('[data-testid="approval-action"]').text()).toContain("write file");
        expect(wrapper.find('[data-testid="approval-details"]').text()).toContain("/test.txt");
        // 证据行按动作类别词表渲染（`actionClassLabel`），不是机器码：夹具补齐文案后这里就是 "Write"。
        expect(wrapper.find('[data-testid="approval-evidence-action-class"]').text()).toBe("Write");
        expect(wrapper.find('[data-testid="approval-evidence-shape"]').text()).toBe("Structured");
        expect(wrapper.find('[data-testid="approval-evidence-matched-rule"]').text()).toBe(
            "write:/test.txt",
        );
        expect(wrapper.find('[data-testid="approval-evidence-source-layer"]').text()).toBe(
            "Workspace layer",
        );
        expect(wrapper.find('[data-testid="approval-evidence-reason"]').text()).toContain(
            "No allow rule matched",
        );
        expect(wrapper.find('[data-testid="approval-evidence-mode"]').text()).toBe(
            "Manual approval",
        );
        expect(wrapper.find('[data-testid="approval-evidence-mode-at-grant"]').text()).toBe(
            "Manual approval",
        );
    });

    it("states exactly one policy conclusion per source (explicit / default / builtin)", () => {
        const cases = [
            {
                name: "explicit rule",
                kind: "explicit",
                policy: {
                    ...policy,
                    matchedRule: "write:/test.txt",
                    sourceLayer: "workspace" as const,
                },
                sentence: "An explicit rule matched; this call requires your confirmation.",
                basis: "Basis: rule write:/test.txt, effective at Workspace layer.",
            },
            {
                name: "layer default",
                kind: "default",
                policy: { ...policy, matchedRule: null, sourceLayer: "user" as const },
                sentence:
                    "No explicit rule matched; the User layer default policy requires confirmation.",
                basis: "Basis: User layer is the effective configured layer for action class write; no explicit rule matched.",
            },
            {
                name: "builtin fallback",
                kind: "builtin",
                policy: { ...policy, matchedRule: null, sourceLayer: "builtin" as const },
                sentence:
                    "No explicit rule matched; the built-in default policy requires confirmation.",
                basis: "Basis: no configured layer supplies a policy, so the built-in default layer falls back to action class write.",
            },
        ];

        for (const item of cases) {
            const wrapper = mountModal({
                approval: { ...baseApproval, policy: item.policy },
                show: true,
            });
            const conclusion = wrapper.get('[data-testid="approval-policy-conclusion"]');
            expect(conclusion.attributes("data-conclusion-kind")).toBe(item.kind);
            expect(wrapper.get('[data-testid="approval-policy-conclusion-sentence"]').text()).toBe(
                item.sentence,
            );
            expect(wrapper.get('[data-testid="approval-policy-conclusion-basis"]').text()).toBe(
                item.basis,
            );
            // 「未命中具体规则」这个自相矛盾的旧标签在任何一种来源下都不再出现。
            expect(wrapper.text()).not.toContain("No specific rule matched");
            wrapper.unmount();
        }
    });

    it("renders cwd null/'.' and rootId null as readable text, never raw JSON null", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                details: JSON.stringify({
                    tool: "execute_command",
                    arguments: {
                        command: "echo XH-APPROVAL-PROBE",
                        cwd: ".",
                    },
                }),
            },
            show: true,
        });
        const readable = wrapper.get('[data-testid="approval-details-readable"]');
        expect(readable.text()).toContain("cwd");
        expect(readable.text()).toContain("Workspace root");
        expect(readable.text()).toContain("echo XH-APPROVAL-PROBE");
        expect(readable.text()).not.toContain("null");
        // 原始 JSON 只留在可展开的技术详情里。
        expect(wrapper.find('[data-testid="approval-details-raw"]').exists()).toBe(true);
        wrapper.unmount();

        const nullWrapper = mountModal({
            approval: {
                ...baseApproval,
                details: JSON.stringify({
                    tool: "execute_command",
                    arguments: { command: "echo XH-APPROVAL-PROBE", cwd: null, rootId: null },
                }),
            },
            show: true,
        });
        const nullReadable = nullWrapper.get('[data-testid="approval-details-readable"]');
        expect(nullReadable.text()).toContain("Not specified");
        expect(nullReadable.text()).not.toContain("null");
        nullWrapper.unmount();
    });

    it("treats canonical action:delete as the delete tier gate", () => {
        const wrapper = mountModal({
            approval: {
                ...baseApproval,
                policy: { ...policy, actionClass: "action:delete", shape: "structured" },
            },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-tier-gate-reason"]').text()).toContain(
            "Delete actions only allow once",
        );
        expect(
            wrapper.find('[data-testid="approval-allow-session"]').attributes("disabled"),
        ).toBeDefined();
        expect(wrapper.find('[data-testid="approval-save-rule"]').exists()).toBe(false);
        expect(wrapper.find('[data-testid="approval-unclassified-notice"]').exists()).toBe(false);
    });

    it("states explicitly when policy evidence is missing", () => {
        const wrapper = mountModal({ approval: baseApproval, show: true });

        expect(wrapper.find('[data-testid="approval-evidence-unavailable"]').text()).toContain(
            "unavailable",
        );
        expect(wrapper.find('[data-testid="approval-evidence"]').exists()).toBe(false);
    });

    it("renders the durable origin badge for relayed model requests", () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, origin: "agent_relay" },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-origin"]').text()).toBe("Model request");
    });

    it("renders the policy-gate badge and stays quiet for legacy rows", () => {
        const gated = mountModal({ approval: { ...baseApproval, origin: "cp_gate" }, show: true });
        expect(gated.find('[data-testid="approval-origin"]').text()).toBe("Policy gate");

        const legacy = mountModal({ approval: { ...baseApproval, origin: null }, show: true });
        expect(legacy.find('[data-testid="approval-origin"]').exists()).toBe(false);

        const missing = mountModal({ approval: baseApproval, show: true });
        expect(missing.find('[data-testid="approval-origin"]').exists()).toBe(false);
    });

    it("marks dispatch_unknown recovery as retryable without submitting on mount", () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, state: "dispatch_unknown" },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-retry-warning"]').text()).toContain("retry");
        expect(wrapper.emitted("approve")).toBeUndefined();
        expect(wrapper.emitted("reject")).toBeUndefined();
    });

    it("shows top-level mode-at-grant evidence without relabeling ask-time mode", () => {
        const wrapper = mountModal({
            approval: { ...baseApproval, modeAtGrant: "manual" },
            show: true,
        });

        expect(wrapper.find('[data-testid="approval-evidence-mode-at-grant"]').text()).toBe(
            "Manual approval",
        );
        expect(wrapper.find('[data-testid="approval-evidence-unavailable"]').exists()).toBe(false);
    });

    it("focuses once and emits a structured once decision", async () => {
        const wrapper = mountModal({ approval: baseApproval, show: true }),
            onceButton = wrapper.find<HTMLButtonElement>('[data-testid="approval-approve"]');
        expect(onceButton.exists()).toBe(true);
        await onceButton.trigger("click");

        expect(wrapper.emitted("approve")).toEqual([[{ decision: "once", requestId: REQUEST_ID }]]);
    });

    it("emits a session-scoped decision", async () => {
        const wrapper = mountModal({ approval: { ...baseApproval, policy }, show: true });
        await wrapper.find('[data-testid="approval-allow-session"]').trigger("click");

        expect(wrapper.emitted("approve")).toEqual([
            [{ decision: "session", requestId: REQUEST_ID }],
        ]);
    });

    it("keeps saved-rule confirmation inside the same modal and sends only the edited resource", async () => {
        const wrapper = mountModal({ approval: { ...baseApproval, policy }, show: true });
        await wrapper.find('[data-testid="approval-save-rule"]').trigger("click");

        expect(wrapper.find('[data-testid="approval-save-confirm"]').exists()).toBe(true);
        expect(wrapper.findAll('[data-testid="modal-content"]')).toHaveLength(1);

        await setSelectValue(wrapper, '[data-testid="approval-rule-layer"]', "user");
        await wrapper.find('[data-testid="approval-rule-resource"]').setValue("src/**/*.ts");
        expect(wrapper.find('[data-testid="approval-rule-preview"]').text()).toContain(
            "src/**/*.ts",
        );
        await wrapper.find('[data-testid="approval-save-confirm-button"]').trigger("click");

        expect(wrapper.emitted("approve")).toEqual([
            [
                {
                    decision: "saved",
                    layer: "user",
                    rule: { resource: "src/**/*.ts" },
                    requestId: REQUEST_ID,
                },
            ],
        ]);
    });
});
