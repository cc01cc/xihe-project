package com.cc01cc.p.xihe.cp.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.library.dependencies.SliceAssignment;
import com.tngtech.archunit.library.dependencies.SliceIdentifier;

import java.util.Set;

final class CpModuleAssignment implements SliceAssignment {

    private static final String ROOT = "com.cc01cc.p.xihe.cp";
    private static final Set<String> MIXED = Set.of("controller", "service", "entity", "repository");
    /**
     * The non-Agent half of the memory family that reaches the mixed packages. Listed by name, not by
     * prefix: a {@code Memory*} prefix also captures retrieval/memory types whose edges do not belong to
     * this boundary.
     */
    private static final Set<String> MEMORY_FAMILY = Set.of(
            "MemoryWriteService", "MemoryReadService", "MemoryRetrievalService",
            "MemoryDecaySweeper", "MemoryExportService", "MemoryInjectionAudit",
            "MemoryInjectionPrivacyService", "MemoryRef", "MemoryRefRepository",
            // task-1917 split the write seam into refs, rules and the explicit slot so each
            // responsibility stays small; they cross the same package boundary as the writer.
            "MemoryRefWriter", "MemorySlotWriter", "MemoryWriteRules");

    String ownerOf(JavaClass type) {
        if (type.isArray()) {
            type = type.getBaseComponentType();
        }
        String packageName = type.getPackageName();
        if (packageName.equals(ROOT)) {
            return "bootstrap";
        }
        if (!packageName.startsWith(ROOT + ".")) {
            return null;
        }
        String localPackage = packageName.substring(ROOT.length() + 1);
        String top = localPackage.split("\\.", 2)[0];
        // task-1991 / task-1880 ownership consolidation: proxy selection and outbound egress are
        // the credential/provider transport boundary, so they join the credentials slice instead
        // of forming standalone slices that only cycle through credentials. Trigger orchestration
        // is workspace automation (WorkspaceTaskService is one of its callers), so it joins the
        // workspace slice rather than creating a trigger<->workspace cycle.
        if ("egress".equals(top) || "proxy".equals(top)) {
            return "credentials";
        }
        if ("trigger".equals(top)) {
            return "workspace";
        }
        if (!MIXED.contains(top)) {
            return top;
        }
        String name = type.getName().substring(packageName.length() + 1).split("\\$", 2)[0];
        if (name.startsWith("WorkspaceJob")) {
            return "operation";
        }
        if (name.startsWith("WorkspaceImport")) {
            return "importjob";
        }
        if (name.startsWith("WorkspaceEvent")) {
            return "event";
        }
        if (name.startsWith("Workspace")) {
            return "workspace";
        }
        // task-999 (task-992 follow-up): the product-managed MXC installer provisions the workspace
        // execution backend. Its only readers in CP resolve to the workspace slice as well —
        // `WorkspaceController` exposes the install/override endpoints and
        // `WorkspaceBackendPolicy` reads the installed manifest to choose mxc vs host mode. The
        // Runtime side consumes the same directory from a separate process/package, so keeping the
        // installer with its deciding consumer avoids a slice of its own for one type. Its only
        // cross-slice dependency is `cp.config` (`CpApiException`), an edge the workspace baseline
        // already whitelists, so this registration adds no new owner edge. Leaving it unassigned
        // made the whole architecture import abort at `ownerOf` (task-990 L2, 2026-11-24).
        if (name.equals("MxcManagedInstallService")) {
            return "workspace";
        }
        // task-2088: the working-root resolver is the workspace-side read/validation seam for a
        // declared root; it joins the workspace slice whose roots it reads.
        if (name.startsWith("WorkingRoot")) {
            return "workspace";
        }
        // PLAN-0641 T5.1: the legacy-slice declaration boundary is a pure helper of the workspace/root
        // slice (workspace_roots.created_at vs run_checkpoints.captured_at). Without this assignment
        // ArchUnit's import throws before any rule runs — the whole class was dead (BL-370, L2 2026-11-06).
        if (name.startsWith("LegacySlice")) {
            return "workspace";
        }
        if (name.startsWith("Agent")) {
            return "principal";
        }
        // task-1362 P0: task-1266 (b422a58ea) / task-1326 (50b2df8df) split AgentPrincipalService
        // into `cp.service.principal.Principal*Support` helpers without registering them here, so the
        // cp architecture import aborted on develop HEAD 0de61899f with "Unassigned mixed-package
        // production type: ...PrincipalLifecycleSupport" (and five siblings). All six are the
        // principal subject face, so they join the same slice as Agent*/InstanceAgentPrincipal.
        // The only other `Principal*` types sit in non-MIXED packages (chat/policy) and are unaffected.
        if (name.startsWith("Principal")) {
            return "principal";
        }
        // The privacy-safe human-subject summary face (controller + service + its nested count
        // records) lives in the mixed `cp.service.principal` package. It is a
        // read-only projection over the principal subject surface: it delegates session reads to
        // PrincipalSessionReadService and counts approval/task/decision rows. "HumanSubject" is
        // not covered by the "Principal" prefix, so without this registration the ArchUnit import
        // aborts on HumanSubjectSummaryService$ApprovalCounts. Its dependencies (chat, config,
        // audit) are edges the principal baseline already carries; no new owner edge.
        if (name.startsWith("HumanSubject")) {
            return "principal";
        }
        // PLAN-0629 M1-6: the passive-write seam (`PassiveMemoryJudge`) lives in `cp.service` but
        // belongs to the agent-memory feature, whose whole family (`AgentMemory*`) resolves to the
        // `principal` slice above — the judge only decides whether an already-produced summary is
        // worth remembering, and both its caller (`AgentMemoryPassiveWriter`) and its consumer are
        // memory types. Leaving it unassigned made `CpArchitectureTest` error out (L2, 2026-11-03).
        if (name.equals("PassiveMemoryJudge")) {
            return "principal";
        }
        // The memory family is one capability. `AgentMemory*` resolves above through the "Agent"
        // prefix, while its collaborators sit in the mixed `cp.service`/`cp.entity`/`cp.repository`
        // packages. They share one owner, one persistence model and one subject-partition rule.
        // Per-class registrations are what let this gate fail one class at a time (task-2006, then
        // task-2008, then `MemoryRetrievalService$Resolution`), so each family member is named here
        // at the package boundary it actually crosses.
        if (MEMORY_FAMILY.contains(name)) {
            return "principal";
        }
        // MULTIUSER-001 (f86ba8389): account lifecycle, usage aggregates and the hard-quota guard
        // share the instance-level identity/account surface — the same slice as User/InstanceOwner
        // above. The "Multiuser" prefix (not "User") is why the rule needs its own registration;
        // without it the import aborts on MultiuserUsageService$Usage.
        if (name.startsWith("Multiuser")) {
            return "auth";
        }
        // task-2010 (D-2006): the single-notebook row moved from cp.scratchpad into cp.entity, a
        // MIXED package, so the scratchpad slice no longer matches it by package. It is the same
        // capability (one private notebook per principal), so it joins the scratchpad slice.
        if (name.startsWith("Scratchpad")) {
            return "scratchpad";
        }
        if (name.startsWith("ContextTemplate")) {
            return "context";
        }
        if (name.startsWith("Runtime")) {
            return "runtime";
        }
        if (name.startsWith("Terminal")) {
            return "mcp";
        }
        if (name.equals("RunRootGrants") || name.equals("RunRootGrantsService")
                || name.equals("RunWorkspaceRootsReader")) {
            return "run";
        }
        // task-2088: the frozen working-root snapshot is embedded in ChatRun and written by
        // RunConfigFreeze, so it stays with the chat-run aggregate rather than growing the run
        // slice (which owns root grants, not the Run row's frozen config).
        if (name.equals("RunWorkingRootSnapshot")) {
            return "chat";
        }
        if (name.startsWith("RunCheckpoint")) {
            return "checkpoint";
        }
        if (name.startsWith("RunTrace")) {
            return "chat";
        }
        if (name.startsWith("Mcp")) {
            return "mcp";
        }
        if (name.startsWith("Provider")) {
            return "provider";
        }
        if (name.startsWith("ApiRequestTemplate") || name.startsWith("ApiInputType")) {
            return "provider";
        }
        if (name.startsWith("OAuth")) {
            return "oauth";
        }
        // PLAN-0772/task-165: the instance credential face (controller + admin service) is the same
        // capability family as the workspace credential slice; the prefix is "InstanceCredential", not
        // "Credential", so it needs its own registration instead of silently landing in another slice.
        if (name.startsWith("InstanceCredential")) {
            return "credentials";
        }
        if (name.startsWith("Credential")) {
            return "credentials";
        }
        if (name.startsWith("Policy") || name.startsWith("ToolFace") || name.startsWith("AuthorizationGrant")) {
            return "policy";
        }
        // PLAN-0625 M2 (D25-15): the hook seam — interface, registry, verdict and cache — lives in the
        // policy package, so its implementations follow the family even when they sit in `service`.
        // Hook seams keep their implementations in the policy family. The session-facing advice
        // trigger stays in chat (`chat.AdviceMergeService`).
        if (name.startsWith("Hook")) {
            return "policy";
        }
        // task-1912: the three assembled-surface advisors are HookAdvisor implementations that live
        // in `cp.service`, not `cp.policy`. "Context" would otherwise send ContextGuardAdvisor to the
        // context slice, splitting one hook family; they belong with the hook seam.
        if (name.startsWith("ContextGuardAdvisor") || name.startsWith("ToolGuardAdvisor")
                || name.startsWith("SkillGuardAdvisor")) {
            return "policy";
        }
        // task-1912: the central-group grant reader answers from org-unit rows (the
        // OrgUnit* / grant family registered below), not from the chat-lane "Guard" types. Keep
        // it in the policy slice so `policy → repository` stays the edge that already exists.
        if (name.startsWith("GuardConfigureGrantReader")) {
            return "policy";
        }
        // PLAN-0610: the dynamic RBAC slice (roles / grant_preset_atoms / grant_preset_bindings) is part of the
        // authorization surface, so its entities, repositories and admin services belong to "policy"
        // rather than growing a new module for one capability family. MemberView is the public
        // projection of workspace membership (PLAN-0565), so it stays with the workspace slice.
        if (name.startsWith("GrantPreset") || name.startsWith("GrantPresetAdmin") || name.startsWith("GrantPresetController")
                || name.startsWith("PresetGrantMaterializer") || name.startsWith("SystemGrantPreset")
                || name.startsWith("MePermissions")) {
            return "policy";
        }
        // task-1362 P0: task-875 (b34bf7323) / task-1373 (fc6fc00e8) added the content-hash
        // permission-snapshot store under `cp.entity` without registering it here, so the cp
        // architecture import aborted on develop HEAD 0de61899f with "Unassigned mixed-package
        // production type: ...PermissionSetStore". It backs the same RBAC snapshot family as
        // GrantPreset/MePermissions, so it joins the policy slice.
        if (name.startsWith("PermissionSet")) {
            return "policy";
        }
        // task-999 (task-996 follow-up): the preset-governance compare/realign face is the next
        // member of the dynamic-RBAC family registered just above — its service and view records
        // already live in `cp.policy` and resolve through the top-level package, but the HTTP
        // entry sits in the mixed `controller` package and matched no prefix, so the architecture
        // import aborted on it right after the MXC installer above was registered (task-990 L2).
        // Its only cross-slice dependencies are `cp.config` (CpApiException/TenantContext/
        // ProblemDetailsHandler), an edge the policy baseline already carries; no new owner edge.
        if (name.startsWith("PresetGovernance")) {
            return "policy";
        }
        if (name.equals("MemberView")) {
            return "workspace";
        }
        // PLAN-0773 / task-622: the org-unit family (tree, members, per-unit role bindings, jurisdiction)
        // is the subject-side governance face, so it joins the same slice as the rest of the RBAC surface.
        // Two things were read rather than guessed:
        //   1. design.md:12 (D-1089): "工作区与组织架构两者独立 … 组织在主体侧" — so NOT workspace, and the
        //      rules' subject is people/agent principals, so not a resource slice either;
        //   2. half of the family already lives in `cp.policy` (OrgUnitGovernancePolicy, OrgUnitGrants,
        //      OrgUnitGrantExpander, OrgUnitGrantSource, JdbcOrgUnitGrantSource), i.e. it already resolves
        //      to "policy" through the top-level package branch above. Assigning the mixed-package half
        //      anywhere else would split one capability family across two slices and manufacture an
        //      artificial policy<->X edge in the cycle diagnostics.
        // Precedent in this file: PLAN-0610 sent the dynamic RBAC slice (roles / grant_preset_atoms /
        // grant_preset_bindings + admin services) to "policy" instead of growing a module for one family.
        if (name.startsWith("OrgUnit")) {
            return "policy";
        }
        // PLAN-0470: the Context EventStore/projection family (entities, repositories and services)
        // is its own slice; without this the classification gate cannot even import the model.
        if (name.startsWith("Context") || name.startsWith("EventStore") || name.equals("CompactionNoticePort")) {
            return "context";
        }
        if (name.startsWith("Config") || name.equals("ImportService") || name.equals("ExportService")) {
            return "config";
        }
        // task-1819: harness history is a CP-owned file/domain boundary. It reuses files.id
        // for attachment bytes and has no second storage slice.
        if (name.startsWith("File") || name.startsWith("Harness")) {
            return "files";
        }
        if (name.startsWith("User")) {
            return "auth";
        }
        // PLAN-0580: the instance-owner pointer lives with the role/identity
        // surface it guards (users.role, users.token_version), so it belongs to the
        // same slice instead of introducing a new module for one singleton row.
        if (name.startsWith("InstanceOwner")) {
            return "auth";
        }
        // PLAN-0767 M1: the deployment identity singleton (entity/repository/service/controller)
        // sits on the same instance-level identity surface as the owner pointer; consumers
        // (provider, config) point at it and it points only at audit/telemetry, so no new slice.
        // PLAN-0772/task-165: the instance-level agent-principal admin face is the same capability
        // family as the Agent* surface (principal), but the "Instance" prefix keeps it out of that rule.
        if (name.startsWith("InstanceAgentPrincipal")) {
            return "principal";
        }
        if (name.startsWith("InstanceIdentity")) {
            return "auth";
        }
        if (name.startsWith("AuditLog")) {
            return "audit";
        }
        if (name.equals("UuidStringConverter")) {
            return "persistence";
        }
        // task-86 (D-1869): the derived-run tool-surface resolver sits in `cp.service` but its only
        // caller is the wake dispatcher (`WakeDispatchService`), i.e. the chat pipeline's wake path —
        // the "Wake"/"Judge"/"Participant" prefixes below do not match it, and leaving it unassigned
        // made CpArchitectureTest abort at import ("unassigned type") after cae3c7737. Same reasoning
        // as the PassiveMemoryJudge precedent: assign the family, do not grow a slice for one type.
        if (name.equals("DerivedRunToolSurfaceResolver")) {
            return "chat";
        }
        // PLAN-0624: the wake chain is the conversation pipeline's wake path, so it belongs to the same
        // slice as the chat-package `WakeChain*` / `WakeFanOut*` types; the judge family and the
        // participant-level capability resolution are part of that same path — the judge decides
        // whether a participant speaks in a wake round, and `judge_decisions` is only consumed by the
        // wake dispatcher and the hook advisors. Session participants already resolve to chat through
        // the `Session` prefix.
        if (name.startsWith("Wake") || name.startsWith("Judge") || name.startsWith("Participant")) {
            return "chat";
        }
        if (name.startsWith("Session") || name.startsWith("Chat") || name.startsWith("Approval")
                || name.startsWith("Message") || name.startsWith("Inbox") || name.startsWith("Task")
                || name.equals("BranchPathService") || name.equals("RootBranchBinder")) {
            return "chat";
        }
        // task-188 MVP⑤ (V172, 2026-11-18): the shared team-task board is part of the spawned-team
        // conversation surface — its rows are keyed by the tree root Session, walked by
        // DelegationChainWalker, and read through the chat package — so "TeamTask" (which the
        // "Task" prefix above does NOT match) joins the same chat slice rather than growing a
        // module for one family. Without this, CpArchitectureTest aborts at import with the
        // unassigned-type error.
        if (name.startsWith("TeamTask")) {
            return "chat";
        }
        // task-1653/task-1747: the ref visibility read model is a shared, read-only
        // collaboration face; it must not inherit the workspace write service's slice.
        if (name.startsWith("RefVisibility") || name.startsWith("RefResolver")) {
            return "collab";
        }
        // The decision write face remains in workspace until its WorkspaceService
        // dependency is replaced by a client/port seam (task-1747).
        if (name.startsWith("Calendar") || name.startsWith("Announcement")
                || name.startsWith("CollabDecision") || name.equals("DecisionService")) {
            return "workspace";
        }
        // PLAN-0646 MVP: the conversation-thread seam (entity/repository/service live in the mixed
        // packages) belongs to the chat/session pipeline; its nested AttachResult is covered because
        // the name is split at '$' above; without this ArchUnit aborts at import ("unassigned type").
        if (name.startsWith("ConversationThread") || name.startsWith("ThreadAccess")) {
            return "chat";
        }
        throw new IllegalArgumentException("Unassigned mixed-package production type: " + type.getName());
    }

    @Override
    public SliceIdentifier getIdentifierOf(JavaClass type) {
        String owner = ownerOf(type);
        return owner == null ? SliceIdentifier.ignore() : SliceIdentifier.of(owner);
    }

    @Override
    public String getDescription() { return "the frozen CP capability ownership matrix"; }
}
