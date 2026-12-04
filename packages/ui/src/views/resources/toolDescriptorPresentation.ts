import { useI18n } from "vue-i18n";

import {
    formatEffectiveValue,
    parameterProperties,
    type ToolBound,
    type ToolDescriptorView,
    type ToolLayer,
    type ToolParameterProperty,
} from "../../services/toolDescriptors";

/**
 * Presentation helpers shared by the descriptor list/detail and the per-parameter form.
 * They deliberately take the descriptor schema as input; no tool name or parameter name is
 * hard-coded here.
 */
export function useToolDescriptorPresentation() {
    const { t } = useI18n();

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

    function parameterLabel(property: ToolParameterProperty): string {
        return property.title || parameterName(property);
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
        sourceLabel,
        boundLabel,
        hardBound,
        effectiveLabel,
        effectiveSource,
    };
}
