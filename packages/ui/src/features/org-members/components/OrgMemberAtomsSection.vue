<script setup lang="ts">
import { useRuntimeT, useT } from "@/i18n/useT";
import { Badge } from "../../../components/ui/badge";
import { formatPermissionAtom } from "../../../lib/permissionAtomLabels";

/**
 * 工作区行里的**三段式权限小表**。
 *
 * <p>三段是三份**服务端数据**，本组件只排版、不求交集：</p>
 * <ol>
 *   <li>自身权限 = 实例投影里的 `instanceCapabilities` / `instancePermissions`（来源徽标「实例」）；</li>
 *   <li>工作区上限 = 该工作区权限包的 `atoms`（来源徽标「工作区」）；</li>
 *   <li>有效权限 = 同一投影里该工作区的 `permissions`（来源徽标「服务端」）。</li>
 * </ol>
 *
 * <p>智能体只保留「有效权限」一列：它的上限由工作区绑定与主体授予在服务端求值，
 * 本页不替它拆两段（智能体不出现权限原子段）。</p>
 */
type PermissionAtomRow = {
    actionClass: string;
    resource?: string;
    /** 预设原子自带的服务端显示名；缺省时按 canonical 名本地化。 */
    label?: string;
    /** 服务端按 locale 解析的权限说明。 */
    description?: string;
};

defineProps<{
    kind: "human" | "agent_principal";
    selfAtoms: PermissionAtomRow[] | null;
    ceilingAtoms: PermissionAtomRow[] | null;
    effectiveAtoms: PermissionAtomRow[] | null;
}>();

const t = useT();
const runtimeT = useRuntimeT();

/**
 * 展示名 + 原始码：`check-atom-display` 只认 `atomDisplayLabel(` 这个本地化入口。
 *
 * <p>未登记词表的原子本地化结果就是原始码本身，再拼一次括号就成了
 * `instance:admin (instance:admin)` 这种双写。显示名与技术名相同 ⇒ 只印一次。</p>
 */
function atomDisplayLabel(code: string): string {
    const display = formatPermissionAtom(code, runtimeT);
    return display === code ? display : `${display} (${code})`;
}

function atomLabel(atom: PermissionAtomRow): string {
    return atom.label || atomDisplayLabel(atom.actionClass);
}

/** 行内完整文本：窄列下会被截断，`title` 保留原文供悬停查看。 */
function atomTitle(atom: PermissionAtomRow): string {
    const label = atomLabel(atom);
    const parts = [label];
    if (atom.description) parts.push(atom.description);
    if (atom.resource && atom.resource !== "*") parts.push(`@ ${atom.resource}`);
    return parts.join(" · ");
}
</script>

<template>
    <div class="grid min-w-0 gap-2" :class="kind === 'human' ? 'sm:grid-cols-3' : ''">
        <section
            v-if="kind === 'human'"
            class="min-w-0 rounded-md border p-2"
            data-testid="org-member-detail-perm-self"
        >
            <p class="flex items-center gap-1 text-xs font-medium">
                {{ t("orgMembers.detailPermSelf") }}
                <Badge variant="outline">{{ t("orgMembers.detailPermSelfBadge") }}</Badge>
            </p>
            <p class="mt-1 text-xs text-muted-foreground">
                {{
                    selfAtoms === null
                        ? t("orgMembers.detailPermUnavailable")
                        : t("orgMembers.detailPermCount", { count: selfAtoms.length })
                }}
            </p>
            <details v-if="selfAtoms && selfAtoms.length" class="mt-1">
                <summary class="cursor-pointer text-xs text-muted-foreground">
                    {{ t("orgMembers.detailPermShowAtoms") }}
                </summary>
                <ul class="mt-1 flex min-w-0 flex-col gap-0.5">
                    <li
                        v-for="atom in selfAtoms"
                        :key="'self-' + atom.actionClass + (atom.resource ?? '')"
                        class="flex min-w-0 items-baseline gap-1 text-[11px]"
                        :title="atomTitle(atom)"
                    >
                        <span class="min-w-0 truncate">{{ atomLabel(atom) }}</span>
                        <span
                            v-if="atom.resource && atom.resource !== '*'"
                            class="shrink-0 text-muted-foreground"
                        >
                            @ {{ atom.resource }}
                        </span>
                    </li>
                </ul>
            </details>
        </section>

        <section
            v-if="kind === 'human'"
            class="min-w-0 rounded-md border p-2"
            data-testid="org-member-detail-perm-ceiling"
        >
            <p class="flex items-center gap-1 text-xs font-medium">
                {{ t("orgMembers.detailPermCeiling") }}
                <Badge variant="outline">{{ t("orgMembers.detailPermCeilingBadge") }}</Badge>
            </p>
            <p class="mt-1 text-xs text-muted-foreground">
                {{
                    ceilingAtoms === null
                        ? t("orgMembers.detailPermUnavailable")
                        : t("orgMembers.detailPermCount", { count: ceilingAtoms.length })
                }}
            </p>
            <details v-if="ceilingAtoms && ceilingAtoms.length" class="mt-1">
                <summary class="cursor-pointer text-xs text-muted-foreground">
                    {{ t("orgMembers.detailPermShowAtoms") }}
                </summary>
                <ul class="mt-1 flex min-w-0 flex-col gap-0.5">
                    <li
                        v-for="atom in ceilingAtoms"
                        :key="'ceil-' + atom.actionClass + (atom.resource ?? '')"
                        class="min-w-0 truncate text-[11px]"
                        :title="atomTitle(atom)"
                    >
                        {{ atomLabel(atom) }}
                    </li>
                </ul>
            </details>
        </section>

        <section
            class="min-w-0 rounded-md border p-2"
            data-testid="org-member-detail-perm-effective"
        >
            <p class="flex items-center gap-1 text-xs font-medium">
                {{ t("orgMembers.detailPermEffective") }}
                <Badge variant="outline">{{ t("orgMembers.detailPermEffectiveBadge") }}</Badge>
            </p>
            <p class="mt-1 text-xs text-muted-foreground">
                {{
                    effectiveAtoms === null
                        ? t("orgMembers.detailPermUnavailable")
                        : t("orgMembers.detailPermCount", { count: effectiveAtoms.length })
                }}
            </p>
            <p v-if="kind === 'agent_principal'" class="mt-1 text-[11px] text-muted-foreground">
                {{ t("orgMembers.detailPermAgentHint") }}
            </p>
            <details v-if="effectiveAtoms && effectiveAtoms.length" class="mt-1">
                <summary class="cursor-pointer text-xs text-muted-foreground">
                    {{ t("orgMembers.detailPermShowAtoms") }}
                </summary>
                <ul class="mt-1 flex min-w-0 flex-col gap-0.5">
                    <li
                        v-for="atom in effectiveAtoms"
                        :key="'eff-' + atom.actionClass + (atom.resource ?? '')"
                        class="flex min-w-0 items-baseline gap-1 text-[11px]"
                        :title="atomTitle(atom)"
                    >
                        <span class="min-w-0 truncate">{{ atomLabel(atom) }}</span>
                        <span
                            v-if="atom.resource && atom.resource !== '*'"
                            class="shrink-0 text-muted-foreground"
                        >
                            @ {{ atom.resource }}
                        </span>
                    </li>
                </ul>
            </details>
        </section>
        <p class="text-[11px] text-muted-foreground" data-testid="org-member-detail-perm-hint">
            {{ t("orgMembers.detailPermAtomHint") }}
        </p>
    </div>
</template>
