import { createI18n } from "vue-i18n";

import { mergeMessages, type I18nMessageSource, type I18nTree } from "./shard-merge.ts";
import { DEFAULT_LOCALE, SUPPORTED_LOCALES, type Locale } from "./locales";
import { messages as errorsMessages } from "./messages/errors";
import { messages as authErrorsMessages } from "./messages/authErrors";
import { messages as userQuestionsMessages } from "./messages/userQuestions";
import { messages as teamBoardMessages } from "./messages/teamBoard";
import { messages as steerMessages } from "./messages/steer";
import { messages as navMessages } from "./messages/nav";
import { messages as tabsMessages } from "./messages/tabs";
import { messages as filesMessages } from "./messages/files";
import { messages as orgMembersMessages } from "./messages/orgMembers";
import { messages as workspaceNavMessages } from "./messages/workspaceNav";
import { messages as workspaceTaskMessages } from "./messages/workspaceTask";
import { messages as workspaceDecisionsMessages } from "./messages/workspaceDecisions";
import { messages as standaloneChatMessages } from "./messages/standaloneChat";
import { messages as standaloneDialogMessages } from "./messages/standaloneDialog";
import { messages as sidebarMessages } from "./messages/sidebar";
import { messages as monitorMessages } from "./messages/monitor";
import { messages as workspacePickerMessages } from "./messages/workspacePicker";
import { messages as workspaceAgentsMessages } from "./messages/workspaceAgents";
import { shardMessages as chatMessageShellMessages } from "./messages/chat-message-shell";
import { shardMessages as chatComposerBasicsMessages } from "./messages/chat-composer-basics";
import { shardMessages as chatDelegationInputMessages } from "./messages/chat-delegation-input";
import { shardMessages as chatBranchProviderMessages } from "./messages/chat-branch-provider";
import { shardMessages as chatFollowUpMessages } from "./messages/chat-follow-up";
import { shardMessages as chatGuidanceAttachmentsMessages } from "./messages/chat-guidance-attachments";
import { shardMessages as chatDerivedStateMessages } from "./messages/chat-derived-state";
import { shardMessages as chatToolJobsMessages } from "./messages/chat-tool-jobs";
import { shardMessages as chatApprovalContextMessages } from "./messages/chat-approval-context";
import { shardMessages as chatParticipantResourcesMessages } from "./messages/chat-participant-resources";
import { shardMessages as chatCheckpointMessages } from "./messages/chat-checkpoint";
import { shardMessages as resourcesMessages } from "./messages/resources";
import { shardMessages as resourcesConfigPanelsMessages } from "./messages/resources-config-panels";
import { messages as settingsLlmMessages } from "./messages/settingsLlm";
import { messages as multimodalMessages } from "./messages/multimodal";
import { messages as validationMessages } from "./messages/validation";
import { messages as commonMessages } from "./messages/common";
import { messages as catalogMessages } from "./messages/catalog";
import { messages as loginMessages } from "./messages/login";
import { messages as registerMessages } from "./messages/register";
import { messages as onboardingMessages } from "./messages/onboarding";
import { messages as agentBindingsMessages } from "./messages/agentBindings";
import { messages as agentPrincipalDetailMessages } from "./messages/agentPrincipalDetail";
import { messages as agentTemplatesMessages } from "./messages/agentTemplates";
import { messages as credentialsMessages } from "./messages/credentials";
import { messages as sessionSettingsMessages } from "./messages/sessionSettings";
import { shardMessages as auditPanelsMessages } from "./messages/audit-panels";

// settings / workspace 两个单根大域按语义族切成平铺兄弟分片。
// 分片清单的单一来源是 `./messages/<域>.shards.json`；这里的导入集合必须与清单一致
// （`flattenI18nKeys` 会断言「清单里的分片一个不缺、根键一致」）。
// 运行时合并只需 `shardMessages`：根键由下方 `LocaleSource.root` 字面量给出，
// `i18nRoot` 不参与运行时合并。具名导入避免 `import * as` 造出的模块值命名空间
// （命名空间会把整块导出当值跨层传递，`check-value-namespace` 会判横向耦合）。
import { shardMessages as settingsOverviewMessages } from "./messages/settings-overview";
import { shardMessages as settingsProviderMessages } from "./messages/settings-provider";
import { shardMessages as settingsAgentMessages } from "./messages/settings-agent";
import { shardMessages as settingsLlmProviderMessages } from "./messages/settings-llm";
import { shardMessages as settingsPreferencesMessages } from "./messages/settings-preferences";
import { shardMessages as settingsPresetsMessages } from "./messages/settings-presets";
import { shardMessages as settingsInstanceDataMessages } from "./messages/settings-instance-data";
import { shardMessages as settingsResourcesMessages } from "./messages/settings-resources";
import { shardMessages as settingsMcpProxyMessages } from "./messages/settings-mcp-proxy";
import { shardMessages as settingsObservabilityMessages } from "./messages/settings-observability";
import { shardMessages as workspaceShellMessages } from "./messages/workspace-shell";
import { shardMessages as workspaceFilesMessages } from "./messages/workspace-files";
import { shardMessages as workspaceAgentsShardMessages } from "./messages/workspace-agents";
import { shardMessages as workspaceLifecycleMessages } from "./messages/workspace-lifecycle";
import { shardMessages as workspaceSettingsMessages } from "./messages/workspace-settings";

type LocaleBundle = Record<Locale, I18nTree>;

/** 一条合并来源：普通域自带根键（不填 `root`），平铺分片填自己的 `i18nRoot`。 */
interface LocaleSource {
    root?: string;
    bundle: LocaleBundle;
}

/**
 * 合并顺序决定顶层键顺序：`messagesSplit.spec.ts` 逐键断言该顺序。
 * 分片紧挨所属域的位置插入，保证顶层键顺序不因分片而变。
 */
const MESSAGE_SOURCES: LocaleSource[] = [
    { bundle: errorsMessages },
    { bundle: authErrorsMessages },
    { bundle: userQuestionsMessages },
    { bundle: teamBoardMessages },
    { bundle: steerMessages },
    { bundle: navMessages },
    { bundle: tabsMessages },
    { bundle: filesMessages },
    { bundle: orgMembersMessages },
    { bundle: workspaceNavMessages },
    { bundle: workspaceTaskMessages },
    { bundle: workspaceDecisionsMessages },
    { bundle: standaloneChatMessages },
    { bundle: standaloneDialogMessages },
    { bundle: sidebarMessages },
    { bundle: monitorMessages },
    { bundle: workspacePickerMessages },
    // workspace 域：5 个语义族分片，按清单顺序拼接
    { root: "workspace", bundle: workspaceShellMessages },
    { root: "workspace", bundle: workspaceFilesMessages },
    { root: "workspace", bundle: workspaceAgentsShardMessages },
    { root: "workspace", bundle: workspaceLifecycleMessages },
    { root: "workspace", bundle: workspaceSettingsMessages },
    { bundle: workspaceAgentsMessages },
    // chat 域：11 个语义族分片，按清单顺序拼接

    { root: "chat", bundle: chatMessageShellMessages },
    { root: "chat", bundle: chatComposerBasicsMessages },
    { root: "chat", bundle: chatDelegationInputMessages },
    { root: "chat", bundle: chatBranchProviderMessages },
    { root: "chat", bundle: chatFollowUpMessages },
    { root: "chat", bundle: chatGuidanceAttachmentsMessages },
    { root: "chat", bundle: chatDerivedStateMessages },
    { root: "chat", bundle: chatToolJobsMessages },
    { root: "chat", bundle: chatApprovalContextMessages },
    { root: "chat", bundle: chatParticipantResourcesMessages },
    { root: "chat", bundle: chatCheckpointMessages },
    { root: "resources", bundle: resourcesMessages },
    { root: "resources", bundle: resourcesConfigPanelsMessages },
    // settings 域：10 个语义族分片，按清单顺序拼接
    { root: "settings", bundle: settingsOverviewMessages },
    { root: "settings", bundle: settingsProviderMessages },
    { root: "settings", bundle: settingsAgentMessages },
    { root: "settings", bundle: settingsLlmProviderMessages },
    { root: "settings", bundle: settingsPreferencesMessages },
    { root: "settings", bundle: settingsPresetsMessages },
    { root: "settings", bundle: settingsInstanceDataMessages },
    { root: "settings", bundle: settingsResourcesMessages },
    { root: "settings", bundle: settingsMcpProxyMessages },
    { root: "settings", bundle: settingsObservabilityMessages },
    { bundle: settingsLlmMessages },
    { bundle: multimodalMessages },
    { bundle: validationMessages },
    { bundle: commonMessages },
    { bundle: catalogMessages },
    { bundle: loginMessages },
    { bundle: registerMessages },
    { bundle: onboardingMessages },
    { bundle: agentBindingsMessages },
    { bundle: agentPrincipalDetailMessages },
    { bundle: agentTemplatesMessages },
    { bundle: credentialsMessages },
    { bundle: sessionSettingsMessages },
    { root: "auditPanels", bundle: auditPanelsMessages },
];

function localeMessages(locale: Locale): I18nTree {
    const sources: I18nMessageSource[] = MESSAGE_SOURCES.map((source) => ({
        root: source.root,
        messages: source.bundle[locale],
    }));
    return mergeMessages(sources);
}

// message 根键从 SSOT 派生（`zh-Hans` / `en`），不各写一份字面量。
export const messages = Object.fromEntries(
    SUPPORTED_LOCALES.map((locale) => [locale, localeMessages(locale)]),
) as LocaleBundle;

export const i18n = createI18n({
    legacy: false,
    locale: DEFAULT_LOCALE,
    fallbackLocale: "en",
    messages,
});
