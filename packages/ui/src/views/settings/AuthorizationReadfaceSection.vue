<script setup lang="ts">
import { useRuntimeT, useT } from "@/i18n/useT";
import { Badge } from "../../components/ui/badge";

/** 六来源闭集（CP \policy/GrantSources.java\），顺序即页面顺序。 */
const READFACE_SOURCES = [
    "role",
    "credential_binding",
    "agent_default",
    "plugin_binding",
    "spawn",
    "template",
] as const;
type ReadfaceSource = (typeof READFACE_SOURCES)[number];
type ReadfaceTier = "a" | "b" | "c";

/** 读面三档：a 有读面、b 仅反向读面、c 当前无读面（判据见证据档 §逐来源端点表）。 */
const READFACE_TIER: Record<ReadfaceSource, ReadfaceTier> = {
    role: "a",
    credential_binding: "b",
    agent_default: "b",
    plugin_binding: "b",
    spawn: "c",
    template: "c",
};

const t = useT();
const runtimeT = useRuntimeT();

function tierLabel(tier: ReadfaceTier): string {
    return runtimeT(`settings.authorizationOverview.readface.tier${tier.toUpperCase()}`);
}

function tierVariant(tier: ReadfaceTier): "secondary" | "outline" | "destructive" {
    return tier === "a" ? "secondary" : tier === "b" ? "outline" : "destructive";
}

/** 有入口的来源给链接（不存在的入口不给假链接）。 */
function readfaceLink(source: ReadfaceSource): string | null {
    switch (source) {
        case "role":
            return "/settings/presets";
        case "credential_binding":
            return "/resources/credentials";
        default:
            return null;
    }
}
</script>

<template>
    <section class="space-y-3" data-testid="authorization-readface-section">
        <div class="space-y-1">
            <h2 class="text-sm font-semibold text-foreground">
                {{ t("settings.authorizationOverview.readface.title") }}
            </h2>
            <p class="text-xs text-muted-foreground">
                {{ t("settings.authorizationOverview.readface.hint") }}
            </p>
        </div>
        <ul class="space-y-2">
            <li
                v-for="source in READFACE_SOURCES"
                :key="source"
                class="rounded-md border border-border px-3 py-2"
                :data-testid="`authorization-readface-${source}`"
            >
                <div class="flex flex-wrap items-center gap-2">
                    <code class="font-mono text-xs text-foreground">{{ source }}</code>
                    <Badge :variant="tierVariant(READFACE_TIER[source])">
                        {{ tierLabel(READFACE_TIER[source]) }}
                    </Badge>
                    <router-link
                        v-if="readfaceLink(source)"
                        :to="readfaceLink(source)!"
                        class="text-xs text-primary underline-offset-4 hover:underline"
                        data-testid="authorization-readface-link"
                    >
                        {{ t("settings.authorizationOverview.readface.open") }}
                    </router-link>
                </div>
                <p class="mt-1 text-xs leading-5 text-muted-foreground">
                    {{ t(`settings.authorizationOverview.readface.${source}`) }}
                </p>
            </li>
        </ul>
        <p class="text-xs text-muted-foreground" data-testid="authorization-readface-no-inference">
            {{ t("settings.authorizationOverview.readface.noInference") }}
        </p>
    </section>
</template>
