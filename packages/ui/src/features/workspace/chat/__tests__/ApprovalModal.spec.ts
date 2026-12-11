import { describe, it, expect, beforeEach, vi } from "vitest";
import { flushPromises, mount } from "@vue/test-utils";
import { defineComponent, h, nextTick, ref } from "vue";
import { createPinia } from "pinia";
import { createI18n } from "vue-i18n";
import ApprovalModal from "../components/ApprovalModal.vue";
import { ApiError, api } from "../../../../composables/api";
import type * as apiModule from "../../../../composables/api";
import type { ApprovalPolicyShape, ApprovalRequest } from "../../../../types";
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
    locale: "en",
    messages: {
        en: {
            resources: { toolDescriptors: { tools: { write_file: { name: "Write file" } } } },
            workspace: {
                approvalResolvedElsewhere: "This approval was handled in another window.",
                approvalResolvedElsewhereDraftKept:
                    "Your draft is kept; you can copy it, but submitting is disabled.",
            },
            common: { close: "Close", saving: "Saving..." },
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
    // PLAN-0676 T3：审批反馈草稿属于父层；测试挂载需模拟 v-model:draft 回写。
    const Host = defineComponent({
        props: Object.keys(props),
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

describe("ApprovalModal", () => {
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
        i18n.global.locale.value = "zh-Hans";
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
        expect(wrapper.find('[data-testid="approval-evidence-action-class"]').text()).toBe("write");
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

    /**
     * task-2187：三种策略来源互斥，每张卡只能命中一句结论。
     * 显式命中不能再出现「未命中显式规则」，兜底也不能再出现「命中规则」。
     */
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

    /**
     * task-902: `policy.actionClass` comes from CP and is canonical (`action:delete`).
     * The delete tier gate must still fire; removing the normalization turns this red.
     * `unclassified` is a UI sentinel, not a CP atom, so it must keep matching verbatim.
     */
    it("treats canonical action:delete as the delete tier gate (task-902)", () => {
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

    // PLAN-0752 T5.1（task-95）：i18n 脚本扫出的**真实缺陷** —— 这句曾写成 `chat.*` 前缀，而键其实在
    // `workspace.*`，于是「另一窗口已处理」时用户看到的是裸 key。断言渲染的是文案、不是 key 本身。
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
        secondLast.element.focus();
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

describe("ApprovalModal reuse-tier gating (PLAN-0328 T1.7)", () => {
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

describe("ApprovalModal unclassified classification (PLAN-0328 T1.14)", () => {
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
        // task-45：分类失败提示只放可读文案；码与 CP 英文 detail 不再直出（改前 `toContain("FORBIDDEN")`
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

describe("ApprovalModal guard advice (PLAN-0625 G, D25-04)", () => {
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
     * task-75: the save-rule preview rows must not let a long dd squeeze the dt label.
     *
     * Measured on the real page (mock lane 5199, .local/task75 harness, 1920x1080):
     *   资源范围 dd padded to 320 chars -> dt 21.86x76.75, 4 rendered lines (label broken up)
     *   with shrink-0 only             -> dt 48x19.19, but the row stays 76.75 tall
     *   with both guards               -> dt 48x19.19, row 57.56 (only the dd wraps)
     * 动作类别 collapses at a 49-char actionClass and the tool-face form accepts 64.
     * 效果 is a fixed 2-char word (a 32-char dd already collapses it, which nothing can produce)
     *   and is deliberately NOT guarded -- adding the class everywhere is what this card rejects.
     *   Its absence is asserted so the tiering cannot silently drift into "guard all rows".
     */
    it("guards exactly the save-rule preview rows whose dd can be long (task-75)", async () => {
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
