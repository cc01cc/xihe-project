import { createI18n } from "vue-i18n";

import { mergeMessages, type I18nMessageSource, type I18nTree } from "./shard-merge.ts";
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
import { messages as standaloneChatMessages } from "./messages/standaloneChat";
import { messages as standaloneDialogMessages } from "./messages/standaloneDialog";
import { messages as sidebarMessages } from "./messages/sidebar";
import { messages as monitorMessages } from "./messages/monitor";
import { messages as workspacePickerMessages } from "./messages/workspacePicker";
import { messages as workspaceAgentsMessages } from "./messages/workspaceAgents";
import { messages as chatMessages } from "./messages/chat";
import { messages as resourcesMessages } from "./messages/resources";
import { messages as knowledgeMessages } from "./messages/knowledge";
import { messages as settingsLlmMessages } from "./messages/settingsLlm";
import { messages as multimodalMessages } from "./messages/multimodal";
import { messages as validationMessages } from "./messages/validation";
import { messages as commonMessages } from "./messages/common";
import { messages as loginMessages } from "./messages/login";
import { messages as registerMessages } from "./messages/register";
import { messages as onboardingMessages } from "./messages/onboarding";
import { messages as agentBindingsMessages } from "./messages/agentBindings";
import { messages as agentPrincipalsMessages } from "./messages/agentPrincipals";
import { messages as agentPrincipalDetailMessages } from "./messages/agentPrincipalDetail";
import { messages as credentialsMessages } from "./messages/credentials";
import { messages as sessionSettingsMessages } from "./messages/sessionSettings";

// task-1062：settings / workspace 两个单根大域已按语义族切成平铺兄弟分片。
// 分片清单的单一来源是 `./messages/<域>.shards.json`；这里的导入集合必须与清单一致
// （`flattenI18nKeys` 会断言「清单里的分片一个不缺、根键一致」）。
import * as settingsOverviewMessages from "./messages/settings-overview";
import * as settingsProviderMessages from "./messages/settings-provider";
import * as settingsAgentMessages from "./messages/settings-agent";
import * as settingsLlmProviderMessages from "./messages/settings-llm";
import * as settingsPreferencesMessages from "./messages/settings-preferences";
import * as settingsPresetsMessages from "./messages/settings-presets";
import * as settingsInstanceDataMessages from "./messages/settings-instance-data";
import * as settingsObservabilityMessages from "./messages/settings-observability";
import * as workspaceShellMessages from "./messages/workspace-shell";
import * as workspaceFilesMessages from "./messages/workspace-files";
import * as workspaceAgentsShardMessages from "./messages/workspace-agents";
import * as workspaceLifecycleMessages from "./messages/workspace-lifecycle";
import * as workspaceSettingsMessages from "./messages/workspace-settings";

type Locale = "zh-CN" | "en-US";
type LocaleBundle = Record<Locale, I18nTree>;

/** 一条合并来源：普通域自带根键（不填 `root`），平铺分片填自己的 `i18nRoot`。 */
interface LocaleSource {
    root?: string;
    bundle: LocaleBundle;
}

/**
 * 合并顺序 = 拆分前的 32 个顶层域顺序（`messagesSplit.spec.ts` 逐键断言）。
 * 分片紧挨原域位置插入，保证顶层键顺序不因分片而变化。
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
    { bundle: standaloneChatMessages },
    { bundle: standaloneDialogMessages },
    { bundle: sidebarMessages },
    { bundle: monitorMessages },
    { bundle: workspacePickerMessages },
    // workspace（原单文件域）→ 5 个语义族分片，位置不变
    { root: "workspace", bundle: workspaceShellMessages.shardMessages },
    { root: "workspace", bundle: workspaceFilesMessages.shardMessages },
    { root: "workspace", bundle: workspaceAgentsShardMessages.shardMessages },
    { root: "workspace", bundle: workspaceLifecycleMessages.shardMessages },
    { root: "workspace", bundle: workspaceSettingsMessages.shardMessages },
    { bundle: workspaceAgentsMessages },
    { bundle: chatMessages },
    { bundle: resourcesMessages },
    { bundle: knowledgeMessages },
    // settings（原单文件域）→ 8 个语义族分片，位置不变
    { root: "settings", bundle: settingsOverviewMessages.shardMessages },
    { root: "settings", bundle: settingsProviderMessages.shardMessages },
    { root: "settings", bundle: settingsAgentMessages.shardMessages },
    { root: "settings", bundle: settingsLlmProviderMessages.shardMessages },
    { root: "settings", bundle: settingsPreferencesMessages.shardMessages },
    { root: "settings", bundle: settingsPresetsMessages.shardMessages },
    { root: "settings", bundle: settingsInstanceDataMessages.shardMessages },
    { root: "settings", bundle: settingsObservabilityMessages.shardMessages },
    { bundle: settingsLlmMessages },
    { bundle: multimodalMessages },
    { bundle: validationMessages },
    { bundle: commonMessages },
    { bundle: loginMessages },
    { bundle: registerMessages },
    { bundle: onboardingMessages },
    { bundle: agentBindingsMessages },
    { bundle: agentPrincipalsMessages },
    { bundle: agentPrincipalDetailMessages },
    { bundle: credentialsMessages },
    { bundle: sessionSettingsMessages },
];

function localeMessages(locale: Locale): I18nTree {
    const sources: I18nMessageSource[] = MESSAGE_SOURCES.map((source) => ({
        root: source.root,
        messages: source.bundle[locale],
    }));
    return mergeMessages(sources);
}

export const messages = {
    "zh-CN": localeMessages("zh-CN"),
    "en-US": localeMessages("en-US"),
};

export const i18n = createI18n({
    legacy: false,
    locale: "zh-CN",
    fallbackLocale: "en-US",
    messages,
});
