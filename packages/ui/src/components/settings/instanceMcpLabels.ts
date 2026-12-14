import type { Ref } from "vue";
import type { TypedTranslate } from "../../i18n/useT";
import type {
    InstanceCredential,
    InstanceMcpProbeResult,
    InstanceMcpServer,
} from "../../services/instanceResources";

/**
 * Instance MCP 列表/探测的展示文案。抽成纯函数后，面板与拆出的表格共用同一套映射，
 * 避免两处各写一份 label 漂移。
 */
export function createInstanceMcpLabels(
    t: TypedTranslate,
    credentialOptions: Ref<InstanceCredential[]>,
    probeResults: Ref<Record<string, InstanceMcpProbeResult>>,
) {
    function transportLabel(transport: string): string {
        if (transport === "sse") return t("settings.instanceResources.mcp.transportSse");
        if (transport === "stdio") return t("settings.instanceResources.mcp.transportStdio");
        return t("settings.instanceResources.mcp.transportHttp");
    }

    function credentialLabel(credentialId: string | null): string {
        if (!credentialId) return t("settings.instanceResources.mcp.credentialUnbound");
        const match = credentialOptions.value.find((option) => option.id === credentialId);
        return match ? match.label : t("settings.instanceResources.mcp.credentialBound");
    }

    function toolsLabel(server: InstanceMcpServer): string {
        if (!server.toolAllowlist || server.toolAllowlist.length === 0) {
            return t("settings.instanceResources.mcp.toolsAll");
        }
        return t("settings.instanceResources.mcp.toolsCount", {
            count: server.toolAllowlist.length,
        });
    }

    function probeState(server: InstanceMcpServer): InstanceMcpProbeResult["result"] | null {
        return probeResults.value[server.id]?.result ?? null;
    }

    function probeLabel(server: InstanceMcpServer): string {
        const state = probeState(server);
        if (state === "ready") return t("settings.instanceResources.mcp.probeReady");
        if (state === "credential_required") {
            return t("settings.instanceResources.mcp.probeCredentialRequired");
        }
        if (state === "unreachable") return t("settings.instanceResources.mcp.probeUnreachable");
        return t("settings.instanceResources.mcp.probe");
    }

    function probeVariant(server: InstanceMcpServer): "default" | "outline" | "destructive" {
        const state = probeState(server);
        if (state === "ready") return "default";
        if (state === "credential_required") return "outline";
        return "destructive";
    }

    function probeTitle(server: InstanceMcpServer): string {
        const result = probeResults.value[server.id];
        if (!result) return t("settings.instanceResources.mcp.probeHint");
        const parts = [probeLabel(server)];
        if (result.status !== null) parts.push(`HTTP ${result.status}`);
        if (result.detail) parts.push(result.detail);
        return parts.join(" · ");
    }

    return {
        transportLabel,
        credentialLabel,
        toolsLabel,
        probeState,
        probeLabel,
        probeVariant,
        probeTitle,
    };
}
