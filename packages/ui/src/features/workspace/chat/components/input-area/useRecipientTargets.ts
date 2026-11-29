/**
 * composer 的收件人状态：TO 多选、CC 旁听、`@` 自动入抄送、显式空 TO 的一次性提示。
 * 来源：InputArea.vue（task-1584 结构拆分，三态 wire 契约与解析规则原样搬迁，无行为变更）。
 */
import { computed, ref, watch, type ComputedRef } from "vue";
import type { SessionParticipantView } from "../../../../../types/participant";
import { useComposerPreferences } from "../../composables/useComposerPreferences";

/**
 * CP 的本人判定（`ChatController.isSelfPrincipal` 同形）：按 `principalId` 比、不看 kind。
 * 两处（候选剔除 / 提及名册）共用这一个比较，避免同一份数据两套本人判定。
 */
export function isSelfPrincipalRow(item: SessionParticipantView, currentUserId: string): boolean {
    return Boolean(currentUserId) && item.principalId === currentUserId;
}

/** TO/CC 候选里的「自己的真人行」：在上面加 kind 断言当绊网（AGENT 行的 id 本就不等于 user id）。 */
function isOwnHumanRow(item: SessionParticipantView, currentUserId: string): boolean {
    return item.principalKind === "HUMAN" && isSelfPrincipalRow(item, currentUserId);
}

export function useRecipientTargets(deps: {
    sessionId: () => string;
    participants: () => SessionParticipantView[] | null;
    currentUserId: ComputedRef<string>;
}) {
    const roster = (): SessionParticipantView[] => deps.participants() ?? [];

    const toTargetIds = ref<string[]>([]);
    const toTargetCandidates = computed(() =>
        roster().filter(
            (item) =>
                !item.disabledAt &&
                Boolean(item.displayName) &&
                !isOwnHumanRow(item, deps.currentUserId.value),
        ),
    );
    const showToTargets = computed(() => toTargetCandidates.value.length > 0);
    const activeToTargetIds = computed(() =>
        toTargetIds.value.filter((id) =>
            toTargetCandidates.value.some((item) => item.participantId === id),
        ),
    );
    const activeToTargetNames = computed(() =>
        toTargetCandidates.value
            .filter((c) => activeToTargetIds.value.includes(c.participantId))
            .map((c) => c.displayName),
    );
    // task-450（D-1273）：清空 chips 必须显式发 []（省略该键 = 旧单响应者路径，CP 会照常 fanOut）。
    const toTargetsTouched = ref(false);
    /** 深链「不可满足」的用户可见面（`blocked_unsat` 的落点）。 */
    const unsatRecipients = ref<string[]>([]);

    const showToEmptyHint = ref(false);
    /** 一次性：整个组件生命周期只提示一次（跨会话也不重复打扰；换会话只清可见性，不复位它）。 */
    const toEmptyHintUsed = ref(false);

    /** 发送用的 TO 载荷：非空 ⇒ 数组；空但动过 ⇒ **显式 []**；从未动过 ⇒ undefined（省略）。 */
    const toTargetsPayload = computed(() => {
        if (activeToTargetIds.value.length > 0) return [...activeToTargetIds.value];
        return toTargetsTouched.value ? [] : undefined;
    });

    function onToTargetsFieldChange(ids: string[]): void {
        toTargetIds.value = [...ids];
        toTargetsTouched.value = true;
        // task-17：一旦重新选了收件人，上一条留下的「谁都不通知」提示就不再成立，必须立刻消失。
        if (ids.length > 0) showToEmptyHint.value = false;
    }

    /**
     * 发送时判一次「显式空 TO」。判据故意与 `toTargetsPayload` 同源（`[]` 才提示），
     * 而不是另算一遍 `touched && empty` —— 两种算法迟早会漂。
     */
    function markEmptyToHint(): void {
        if (toEmptyHintUsed.value) return;
        const payload = toTargetsPayload.value;
        if (!Array.isArray(payload) || payload.length > 0) return;
        toEmptyHintUsed.value = true;
        showToEmptyHint.value = true;
    }

    const ccIds = ref<string[]>([]);
    /** 手动移除过的自动 cc：文本里还挂着这个 @ 时不再自动加回。非响应式（只在 watch 内读写）。 */
    let ccSuppressed = new Set<string>();

    const ccCandidates = computed(() =>
        roster().filter(
            (item) =>
                !item.disabledAt &&
                Boolean(item.displayName) &&
                !isOwnHumanRow(item, deps.currentUserId.value) &&
                !activeToTargetIds.value.includes(item.participantId),
        ),
    );

    /** 有抄送可选项（或已有 chips）时才出现抄送入口（与旧的 showCcBar 门一致）。 */
    const showCcSection = computed(() => ccCandidates.value.length > 0 || ccIds.value.length > 0);

    /**
     * 抄送栏默认收起为「抄送 +」小按钮；展开只有两条路（已有 chips / 用户手动点开）；
     * 手动选择按会话记忆（composerPreferences，模块级 Map 不落 localStorage，刷新回默认收起）。
     */
    const composerPreferences = useComposerPreferences();
    const ccExpanded = ref(false);
    const ccBarVisible = computed(
        () => showCcSection.value && (ccExpanded.value || ccIds.value.length > 0),
    );

    watch(
        () => deps.sessionId(),
        (sessionId) => {
            ccExpanded.value = sessionId ? composerPreferences.isCcExpanded(sessionId) : false;
            // task-17：换了会话就不该继续看到上一条的提示；一次性额度不复位。
            showToEmptyHint.value = false;
        },
        { immediate: true },
    );

    // ① chips 出现（@ 自动加入 / 手动选）→ 自动展开；这是事件驱动，不写"手动记忆"。
    watch(
        ccIds,
        (ids) => {
            if (ids.length > 0) ccExpanded.value = true;
        },
        { immediate: true },
    );

    function expandCc(): void {
        ccExpanded.value = true;
        composerPreferences.setCcExpanded(deps.sessionId(), true);
    }

    /** 只有 chips 清空后才允许收起（有 chips 时收起会让名字不可见，必须留在展开态）。 */
    function collapseCc(): void {
        if (ccIds.value.length > 0) return;
        ccExpanded.value = false;
        composerPreferences.setCcExpanded(deps.sessionId(), false);
    }

    function resetCc(): void {
        ccIds.value = [];
        ccSuppressed = new Set<string>();
    }

    /** 手动移除的条目仍进 `ccSuppressed`（同一个 @ 不再自动加回），手动加回的则解除压制。 */
    function onCcFieldChange(ids: string[]): void {
        for (const id of ccIds.value) {
            if (!ids.includes(id)) ccSuppressed.add(id);
        }
        for (const id of ids) ccSuppressed.delete(id);
        ccIds.value = [...ids];
    }

    /**
     * T5b.2「@ 自动入抄送」：解析草稿里的 @token（规则镜像 CP 的 `MentionParser`——@ 前必须是
     * 词边界、名称贪婪最长匹配、后跟空白/结尾、重名歧义不落座、`@all` 不收），命中且未停用
     * 的参与者自动加入抄送 chips；文本里 @ 的用法不受影响。
     *
     * <p>task-115：**镜像面不止解析算法，还包括喂给算法的名册**。CP 在 `ChatController.mentionRoster`
     * 里先剔掉调用者自己那一行（`isSelfPrincipal`）。所以这里对齐的是**输入名册**：匹配规则
     * 一行未动，也不在结果上打补丁。</p>
     */
    function mentionedParticipantIds(text: string): string[] {
        const mentionedRoster = roster().filter(
            (item) =>
                !item.disabledAt &&
                Boolean(item.displayName) &&
                !isSelfPrincipalRow(item, deps.currentUserId.value),
        );
        if (mentionedRoster.length === 0 || !text.includes("@")) return [];
        const ids: string[] = [];
        let index = 0;
        while (index < text.length) {
            const at = text.indexOf("@", index);
            if (at < 0) break;
            index = at + 1;
            // '@' 粘在前一个词后面（如邮箱地址）不是提及。
            if (at > 0 && !/\s/.test(text.charAt(at - 1))) continue;
            // @all 是保留 token：由 mention fan-out 处理，不自动入抄送。
            if (
                text.slice(at + 1, at + 4).toLowerCase() === "all" &&
                (at + 4 >= text.length || /\s/.test(text.charAt(at + 4)))
            ) {
                continue;
            }
            let best: (typeof mentionedRoster)[number] | null = null,
                bestTies = 0;
            for (const item of mentionedRoster) {
                const name = item.displayName!;
                if (!text.startsWith(name, at + 1)) continue;
                const boundary = at + 1 + name.length;
                if (boundary < text.length && !/\s/.test(text.charAt(boundary))) continue;
                if (best === null || name.length > best.displayName!.length) {
                    best = item;
                    bestTies = 1;
                } else if (name.length === best.displayName!.length) {
                    bestTies += 1;
                }
            }
            if (best !== null && bestTies === 1 && !ids.includes(best.participantId)) {
                ids.push(best.participantId);
            }
        }
        return ids;
    }

    // 草稿变化时把 @命中 的参与者放进抄送 chips；文本不再含某个 @ 时解除它的手动移除压制。
    function syncMentionsToCc(text: string): void {
        const mentioned = mentionedParticipantIds(text);
        for (const id of ccSuppressed) {
            if (!mentioned.includes(id)) ccSuppressed.delete(id);
        }
        const additions = mentioned.filter(
            (id) => !ccIds.value.includes(id) && !ccSuppressed.has(id),
        );
        if (additions.length > 0) ccIds.value = [...ccIds.value, ...additions];
    }

    /** 深链预填一处 cc 时解除这些 id 的手动移除压制（预填优先于用户上一次的手动选择）。 */
    function unsuppressCc(ids: string[]): void {
        for (const id of ids) ccSuppressed.delete(id);
    }

    return {
        toTargetIds,
        toTargetCandidates,
        showToTargets,
        activeToTargetIds,
        activeToTargetNames,
        unsatRecipients,
        showToEmptyHint,
        toTargetsPayload,
        onToTargetsFieldChange,
        markEmptyToHint,
        ccIds,
        ccCandidates,
        showCcSection,
        ccBarVisible,
        expandCc,
        collapseCc,
        resetCc,
        onCcFieldChange,
        syncMentionsToCc,
        unsuppressCc,
    };
}
