<script setup lang="ts">
import { useI18n } from "vue-i18n";
import { Pencil, Radar, Trash2 } from "@lucide/vue";
import Loader2 from "@/components/MotionStateIcon.vue";

import type { InstanceMcpServer } from "../../services/instanceResources";
import type { createInstanceMcpLabels } from "./instanceMcpLabels";
import { Badge } from "../ui/badge";
import { Button } from "../ui/button";
import { Card, CardContent } from "../ui/card";
import ResourceDetailLink from "../resources/ResourceDetailLink.vue";

defineProps<{
    servers: InstanceMcpServer[];
    probingId: string | null;
    labels: ReturnType<typeof createInstanceMcpLabels>;
}>();

const { t } = useI18n();

const emit = defineEmits<{
    edit: [server: InstanceMcpServer];
    remove: [server: InstanceMcpServer];
    probe: [server: InstanceMcpServer];
}>();
</script>

<template>
    <Card v-if="servers.length">
        <CardContent class="pt-4">
            <div class="overflow-x-auto">
                <table class="w-full text-left text-sm" data-testid="instance-mcp-table">
                    <thead class="text-xs text-muted-foreground">
                        <tr>
                            <th class="py-1.5">
                                {{ t("settings.instanceResources.columnName") }}
                            </th>
                            <th class="py-1.5">
                                {{ t("settings.instanceResources.mcp.columnTransport") }}
                            </th>
                            <th class="py-1.5">
                                {{ t("settings.instanceResources.mcp.columnUrl") }}
                            </th>
                            <th class="py-1.5">
                                {{ t("settings.instanceResources.mcp.columnTools") }}
                            </th>
                            <th class="py-1.5">
                                {{ t("settings.instanceResources.mcp.columnCredential") }}
                            </th>
                            <th class="py-1.5 text-right">
                                {{ t("settings.instanceResources.columnActions") }}
                            </th>
                        </tr>
                    </thead>
                    <tbody>
                        <tr
                            v-for="server in servers"
                            :key="server.id"
                            :data-testid="`instance-mcp-row-${server.id}`"
                            class="border-t border-border"
                        >
                            <td class="py-2">
                                <div class="flex flex-wrap items-center gap-1.5">
                                    <span class="font-medium">{{ server.name }}</span>
                                    <Badge
                                        v-if="!server.enabled"
                                        variant="outline"
                                        class="font-normal"
                                    >
                                        {{ t("settings.instanceResources.mcp.disabled") }}
                                    </Badge>
                                    <ResourceDetailLink
                                        resource-id="mcp"
                                        layer="INSTANCE"
                                        :pk="server.id"
                                        :name="server.name"
                                        :test-id="`instance-mcp-detail-${server.id}`"
                                    />
                                </div>
                            </td>
                            <td class="py-2 text-xs text-muted-foreground">
                                {{ labels.transportLabel(server.transport) }}
                            </td>
                            <td
                                class="max-w-xs truncate py-2 font-mono text-xs text-muted-foreground"
                                :title="server.url ?? ''"
                            >
                                {{ server.url ?? "—" }}
                            </td>
                            <td class="py-2 text-xs text-muted-foreground">
                                {{ labels.toolsLabel(server) }}
                            </td>
                            <td class="max-w-40 truncate py-2 text-xs text-muted-foreground">
                                <div class="flex flex-wrap items-center gap-1">
                                    <span class="truncate">
                                        {{ labels.credentialLabel(server.credentialId) }}
                                    </span>
                                    <ResourceDetailLink
                                        v-if="server.credentialId"
                                        resource-id="credentials"
                                        layer="INSTANCE"
                                        :pk="server.credentialId"
                                        :name="labels.credentialLabel(server.credentialId)"
                                        :test-id="`instance-mcp-credential-detail-${server.id}`"
                                    />
                                </div>
                            </td>
                            <td class="py-2 text-right">
                                <div class="flex items-center justify-end gap-1">
                                    <Badge
                                        v-if="labels.probeState(server)"
                                        :variant="labels.probeVariant(server)"
                                        class="font-normal"
                                        :title="labels.probeTitle(server)"
                                    >
                                        {{ labels.probeLabel(server) }}
                                    </Badge>
                                    <Button
                                        variant="ghost"
                                        size="icon-sm"
                                        :data-testid="`instance-mcp-probe-${server.id}`"
                                        :title="labels.probeTitle(server)"
                                        :disabled="probingId === server.id"
                                        @click="emit('probe', server)"
                                    >
                                        <Loader2
                                            v-if="probingId === server.id"
                                            class="size-3.5"
                                            aria-hidden="true"
                                        />
                                        <Radar v-else class="size-3.5" aria-hidden="true" />
                                    </Button>
                                    <Button
                                        variant="ghost"
                                        size="icon-sm"
                                        :data-testid="`instance-mcp-edit-${server.id}`"
                                        :title="t('settings.instanceResources.mcp.edit')"
                                        @click="emit('edit', server)"
                                    >
                                        <Pencil class="size-3.5" aria-hidden="true" />
                                    </Button>
                                    <Button
                                        variant="ghost"
                                        size="icon-sm"
                                        :data-testid="`instance-mcp-delete-${server.id}`"
                                        :title="t('settings.instanceResources.delete')"
                                        @click="emit('remove', server)"
                                    >
                                        <Trash2 class="size-3.5" aria-hidden="true" />
                                    </Button>
                                </div>
                            </td>
                        </tr>
                    </tbody>
                </table>
            </div>
        </CardContent>
    </Card>
</template>
