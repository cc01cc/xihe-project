/**
 * 配置面板的**保存 / 重置**动作：单域 PUT、context-policy 与 user-preference 的特例、失败回填。
 *
 * <p>从 `ConfigLayerPanels.vue` 抽出（原实现与组件渲染写在同一文件）。判据原样搬家：
 * 空 payload 直接跳过（不发空 PUT）、服务端原文按键回填、错误面走 `presentCauseError` 的
 * toast 分支。组件只提供「当前层 / 当前域的值 / 反馈通道」。</p>
 */
import { toast } from "vue-sonner";
import type { Ref } from "vue";
import { logger } from "../../lib/logger";
import { causeErrorToastText } from "../../lib/errorMessages";
import { DEFAULT_LOCALE } from "../../i18n/locale";
import type { Language } from "../../types";
import type { useConfigStore, ConfigLayer } from "../../stores/config";
import type { useSettingsStore } from "../../stores/settings";
import type { DomainField } from "./ConfigDomainPanel.vue";
import {
    CONTEXT_POLICY_DOMAIN,
    DEFAULTS_KEY,
    DEFAULTS_PREFIX,
    composeDefaults,
    defaultsLeaves,
    parseObjectValue,
    valueToText,
} from "./contextPolicyForm";
import type { Translate } from "./configLayerPanelSchemas";
import { composeContextPolicyPayload } from "./configLayerPanelDerive";

type ConfigStore = ReturnType<typeof useConfigStore>;
type SettingsStore = ReturnType<typeof useSettingsStore>;

interface SaveDeps {
    /** 当前层（getter：保存时读的是最新 props）。 */
    layer: () => ConfigLayer;
    workspaceId: () => string | null | undefined;
    store: () => ConfigStore;
    settings: () => SettingsStore;
    t: Translate;
    /** 当前层的域 → 字段表（json 校验用）。 */
    schemas: () => Record<string, readonly DomainField[]>;
    labelOf: (domain: string) => string;
    /** 保存中标记（域 → 是否在途）。 */
    saving: Ref<Record<string, boolean>>;
    /** 服务端原文按键回填（成功保存时清空该域）。 */
    setServerErrors: (domain: string, mapped: Record<string, string>) => void;
    /** 保存后重拉当前层（调用方负责 workspace 参数）。 */
    reload: () => Promise<void>;
    /** 当前层某域的显式覆盖值。 */
    entriesOf: (domain: string) => Record<string, string>;
}

function validateJsonFields(
    schema: readonly DomainField[] | undefined,
    body: Record<string, string>,
    t: Translate,
): string | null {
    for (const field of schema ?? []) {
        if (field.type !== "json") continue;
        const value = body[field.key];
        if (!value) continue;
        try {
            JSON.parse(value);
        } catch {
            return `${field.label}: ${t("settings.invalidJson")}`;
        }
    }
    return null;
}

function withWorkspace(layer: ConfigLayer, workspaceId: string | null | undefined) {
    return layer === "workspace" ? { workspaceId } : {};
}

export function useConfigLayerPanelsSave(deps: SaveDeps) {
    /**
     * @param quiet 专用面板自己给反馈时置 true（模板/智能体模板面板）；通用表单照旧由这里 toast。
     *  并域后 `model-config` / `agent-config` 同时承载「专用面板 + 通用表单」，
     *  不能再用「按域白名单」判断谁负责反馈 —— 那会让通用表单的保存静默无反馈。
     */
    async function handleSave(domain: string, body: Record<string, string>, quiet = false) {
        const panelOwnsFeedback = quiet;
        const jsonError = validateJsonFields(deps.schemas()[domain], body, deps.t);
        if (jsonError) {
            if (panelOwnsFeedback) throw new Error(jsonError);
            toast.error(jsonError);
            return;
        }
        // user-preference.language 走 setLanguage（唯一
        // 状态机），从 CP payload 剥离 —— 双写必然漂移（启动只读 localStorage，CP 值是死水）。
        let payload = body;
        const layer = deps.layer();
        const store = deps.store();
        if (domain === CONTEXT_POLICY_DOMAIN)
            payload = composeContextPolicyPayload(deps.entriesOf(domain), body);
        if (domain === "user-preference" && "language" in body) {
            const { language, ...rest } = body;
            if (language) deps.settings().setLanguage(language as Language);
            payload = rest;
        }
        deps.saving.value[domain] = true;
        try {
            // `model-config` 的逐字段表单在「什么都没改」时 payload 会是空对象
            // （`composeDefaults` 深度相等就返回 null ⇒ 不放 defaults；models 子表 unchanged 直接不 emit）。
            // 这种情况必须**静默返回**：既不发空 PUT（有清库语义风险），也不报「已保存」——
            // 报成功而实际一个请求都没发，就是把「跳过」伪装成「通过」。
            if (Object.keys(payload).length === 0 && domain !== "user-preference") return;
            // 只剩 language 被剥离时可能为空 —— 空 PUT 有清库语义风险，跳过（语言已成功应用）。
            if (Object.keys(payload).length > 0) {
                await store.putLayerConfig(
                    layer,
                    domain,
                    payload,
                    withWorkspace(layer, deps.workspaceId()),
                );
            }
            deps.setServerErrors(domain, {});
            await deps.reload();
            if (!panelOwnsFeedback) {
                toast.success(`${deps.labelOf(domain)} ${deps.t("common.saved")}`);
            }
        } catch (e) {
            // 英文 detail 只进诊断日志，用户面走本地化文案 + 错误码。
            logger.warn("Failed to save config layer", e);
            const message = e instanceof Error ? e.message : String(e);
            const mapped: Record<string, string> = {};
            for (const key of Object.keys(payload))
                if (message.includes(key)) mapped[key] = message;
            deps.setServerErrors(domain, mapped);
            if (!panelOwnsFeedback) {
                toast.error(
                    causeErrorToastText(deps.t, e, `${deps.t("settings.saveFailed")} ${domain}`),
                );
            }
            if (panelOwnsFeedback) throw e;
        } finally {
            deps.saving.value[domain] = false;
        }
    }

    async function handleReset(domain: string, key: string) {
        const layer = deps.layer();
        const store = deps.store();
        try {
            // language 的重置 = 回默认语言（走同一状态机），不写 CP。
            if (domain === "user-preference" && key === "language") {
                deps.settings().setLanguage(DEFAULT_LOCALE);
                await deps.reload();
                toast.success(`${key} ${deps.t("common.reset")}`);
                return;
            }
            // `defaults.<leaf>` 不是服务端的独立行，「重置」只能整键重写 —— 把该键从
            // `defaults` 对象里去掉后写回；去掉后对象为空且是实例层 ⇒ 直接删掉 `defaults` 整行，
            // 恢复「整域继承」，而不是把一个空对象钉在实例层。
            if (domain === CONTEXT_POLICY_DOMAIN && key.startsWith(DEFAULTS_PREFIX)) {
                const leaf = key.slice(DEFAULTS_PREFIX.length);
                const entries = deps.entriesOf(domain);
                const obj = parseObjectValue(entries[DEFAULTS_KEY]);
                const drafts: Record<string, string> = {};
                for (const field of defaultsLeaves()) {
                    drafts[field.key] = field.key === leaf ? "" : valueToText(obj[field.key]);
                }
                const text = composeDefaults(entries[DEFAULTS_KEY], drafts);
                if (text !== null) {
                    const empty = Object.keys(parseObjectValue(text)).length === 0;
                    if (layer === "instance" && empty) {
                        await store.deleteInstanceKey(domain, DEFAULTS_KEY);
                    } else {
                        await store.putLayerConfig(
                            layer,
                            domain,
                            { [DEFAULTS_KEY]: text },
                            withWorkspace(layer, deps.workspaceId()),
                        );
                    }
                }
                await deps.reload();
                toast.success(`${key} ${deps.t("common.reset")}`);
                return;
            }
            if (layer === "instance") {
                await store.deleteInstanceKey(domain, key);
            } else {
                await store.putLayerConfig(
                    layer,
                    domain,
                    { [key]: "" },
                    withWorkspace(layer, deps.workspaceId()),
                );
            }
            await deps.reload();
            toast.success(`${key} ${deps.t("common.reset")}`);
        } catch (e) {
            logger.warn("Failed to reset config key", e);
            // 重置失败不再借用「保存失败」文案（P1-1 同类语义错位），错误码照常附上。
            toast.error(causeErrorToastText(deps.t, e, deps.t("settings.resetFailed")));
        }
    }

    return { handleSave, handleReset };
}
