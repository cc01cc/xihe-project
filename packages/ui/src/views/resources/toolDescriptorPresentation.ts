import { useI18n } from "vue-i18n";

import {
    formatEffectiveValue,
    parameterProperties,
    type ToolBound,
    type ToolDescriptorView,
    type ToolLayer,
    type ToolParameterProperty,
} from "../../services/toolDescriptors";
import {
    localizedToolName,
    toolLoadPolicy,
    toolNamespace,
    toolRisk,
    type ToolLoadPolicy,
    type ToolRiskLevel,
} from "../../services/toolCatalog";

/**
 * Presentation helpers shared by the descriptor list/detail and the per-parameter form.
 * They deliberately take the descriptor schema as input; no tool name or parameter name is
 * hard-coded here.
 */
export function useToolDescriptorPresentation() {
    const { t } = useI18n();

    const toolNameKeys: Record<string, string> = {
        read_file: "resources.toolDescriptors.tools.read_file.name",
        write_file: "resources.toolDescriptors.tools.write_file.name",
        execute_command: "resources.toolDescriptors.tools.execute_command.name",
        start_background_process: "resources.toolDescriptors.tools.start_background_process.name",
        web_fetch: "resources.toolDescriptors.tools.web_fetch.name",
        browser_navigate: "resources.toolDescriptors.tools.browser_navigate.name",
        browser_snapshot: "resources.toolDescriptors.tools.browser_snapshot.name",
        browser_click: "resources.toolDescriptors.tools.browser_click.name",
        browser_take_screenshot: "resources.toolDescriptors.tools.browser_take_screenshot.name",
        read_command_output: "resources.toolDescriptors.tools.read_command_output.name",
        terminal_start: "resources.toolDescriptors.tools.terminal_start.name",
        terminal_write: "resources.toolDescriptors.tools.terminal_write.name",
        terminal_read: "resources.toolDescriptors.tools.terminal_read.name",
        terminal_resize: "resources.toolDescriptors.tools.terminal_resize.name",
        terminal_close: "resources.toolDescriptors.tools.terminal_close.name",
        terminal_wait: "resources.toolDescriptors.tools.terminal_wait.name",
    };
    const toolDescriptionKeys: Record<string, string> = {
        read_file: "resources.toolDescriptors.tools.read_file.description",
        write_file: "resources.toolDescriptors.tools.write_file.description",
        execute_command: "resources.toolDescriptors.tools.execute_command.description",
        start_background_process:
            "resources.toolDescriptors.tools.start_background_process.description",
        web_fetch: "resources.toolDescriptors.tools.web_fetch.description",
        browser_navigate: "resources.toolDescriptors.tools.browser_navigate.description",
        browser_snapshot: "resources.toolDescriptors.tools.browser_snapshot.description",
        browser_click: "resources.toolDescriptors.tools.browser_click.description",
        browser_take_screenshot:
            "resources.toolDescriptors.tools.browser_take_screenshot.description",
        read_command_output: "resources.toolDescriptors.tools.read_command_output.description",
        terminal_start: "resources.toolDescriptors.tools.terminal_start.description",
        terminal_write: "resources.toolDescriptors.tools.terminal_write.description",
        terminal_read: "resources.toolDescriptors.tools.terminal_read.description",
        terminal_resize: "resources.toolDescriptors.tools.terminal_resize.description",
        terminal_close: "resources.toolDescriptors.tools.terminal_close.description",
        terminal_wait: "resources.toolDescriptors.tools.terminal_wait.description",
    };
    const parameterLabelKeys: Record<string, string> = {
        timeout: "resources.toolDescriptors.parameters.timeout.label",
        truncate_limit: "resources.toolDescriptors.parameters.truncate_limit.label",
        format: "resources.toolDescriptors.parameters.format.label",
        limit: "resources.toolDescriptors.parameters.limit.label",
        stream: "resources.toolDescriptors.parameters.stream.label",
        waitMs: "resources.toolDescriptors.parameters.waitMs.label",
    };
    const parameterDescriptionKeys: Record<string, string> = {
        timeout: "resources.toolDescriptors.parameters.timeout.description",
        truncate_limit: "resources.toolDescriptors.parameters.truncate_limit.description",
        format: "resources.toolDescriptors.parameters.format.description",
        limit: "resources.toolDescriptors.parameters.limit.description",
        stream: "resources.toolDescriptors.parameters.stream.description",
        waitMs: "resources.toolDescriptors.parameters.waitMs.description",
    };
    const capabilityKeys: Record<string, string> = {
        "action:read": "resources.toolDescriptors.capabilities.read",
        "action:write": "resources.toolDescriptors.capabilities.write",
        "action:delete": "resources.toolDescriptors.capabilities.delete",
        "action:exec": "resources.toolDescriptors.capabilities.exec",
        "action:network": "resources.toolDescriptors.capabilities.network",
        "action:credential_use": "resources.toolDescriptors.capabilities.credentialUse",
    };

    const layerLabelKeys: Record<ToolLayer, string> = {
        instance: "resources.toolDescriptors.layerInstance",
        workspace: "resources.toolDescriptors.layerWorkspace",
        session: "resources.toolDescriptors.layerSession",
    };

    const valueSourceKeys: Record<string, string> = {
        instanceDefault: "resources.toolDescriptors.sourceInstanceDefault",
        instanceValue: "resources.toolDescriptors.sourceInstanceValue",
        workspaceDefault: "resources.toolDescriptors.sourceWorkspaceDefault",
        sessionValue: "resources.toolDescriptors.sourceSessionValue",
    };

    function parameterName(property: ToolParameterProperty): string {
        return property.name ?? "";
    }

    function toolDisplayName(descriptor: ToolDescriptorView): string {
        const catalogName = localizedToolName(descriptor);
        if (catalogName !== descriptor.id) return catalogName;
        const key = toolNameKeys[descriptor.id];
        if (key) return t(key);
        return t("resources.toolDescriptors.toolFallbackName", { id: descriptor.id });
    }

    function toolDescription(descriptor: ToolDescriptorView): string {
        const zh =
            typeof descriptor.descriptionI18n?.zh === "string"
                ? descriptor.descriptionI18n.zh.trim()
                : "";
        if (zh) return zh;
        const key = toolDescriptionKeys[descriptor.id];
        if (key) return t(key);
        if (descriptor.description) return descriptor.description;
        if (descriptor.source === "MCP") {
            return t("resources.toolDescriptors.mcpToolDescription");
        }
        return t("resources.toolDescriptors.runtimeToolDescription");
    }

    function parameterLabel(property: ToolParameterProperty): string {
        const key = parameterLabelKeys[parameterName(property)];
        return key ? t(key) : property.title || parameterName(property);
    }

    function parameterDescription(property: ToolParameterProperty): string {
        const key = parameterDescriptionKeys[parameterName(property)];
        return key ? t(key) : (property.description ?? "");
    }

    function capabilityLabel(atom: string): string {
        const key = capabilityKeys[atom];
        return key ? t(key) : atom;
    }

    function namespaceLabel(descriptor: ToolDescriptorView): string {
        return toolNamespace(descriptor);
    }

    function loadPolicy(descriptor: ToolDescriptorView): ToolLoadPolicy {
        return toolLoadPolicy(descriptor);
    }

    function riskLevel(descriptor: ToolDescriptorView): ToolRiskLevel | "unknown" {
        return toolRisk({ risk: descriptor.risk });
    }

    function sourceLabel(value: string): string {
        const key = valueSourceKeys[value];
        return key ? t(key) : value;
    }

    function boundLabel(bound: ToolBound | undefined): string {
        if (!bound) return "";
        const parts: string[] = [];
        if (bound.min != null) parts.push(`≥ ${bound.min}`);
        if (bound.max != null) parts.push(`≤ ${bound.max}`);
        if (bound.allowed?.length) parts.push(bound.allowed.join(" / "));
        if (bound.unit) parts.push(bound.unit);
        return parts.join(" · ");
    }

    function hardBound(descriptor: ToolDescriptorView, parameter: string): ToolBound | undefined {
        return descriptor.hardBounds[parameter];
    }

    function effectiveLabel(
        descriptor: ToolDescriptorView,
        property: ToolParameterProperty,
    ): string {
        const value = descriptor.effectiveValues[parameterName(property)];
        return value ? formatEffectiveValue(value) : "—";
    }

    function effectiveSource(
        descriptor: ToolDescriptorView,
        property: ToolParameterProperty,
    ): string | null {
        return descriptor.effectiveValues[parameterName(property)]?.valueSource ?? null;
    }

    return {
        t,
        layerLabelKeys,
        parameterProperties,
        parameterName,
        parameterLabel,
        parameterDescription,
        toolDisplayName,
        toolDescription,
        capabilityLabel,
        namespaceLabel,
        loadPolicy,
        riskLevel,
        sourceLabel,
        boundLabel,
        hardBound,
        effectiveLabel,
        effectiveSource,
    };
}
