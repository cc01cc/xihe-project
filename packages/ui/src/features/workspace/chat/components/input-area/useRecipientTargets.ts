/**
 * composer 的收件人状态：TO 多选、CC 旁听、`@` 自动入抄送与普通消息提示。
 * 来源：InputArea.vue（task-1584 结构拆分，三态 wire 契约与解析规则原样搬迁）。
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
    /**
     * A GUARD is a fixed system asset, not a selectable Agent: its model intent is immutable and
     * its judge path is not a sender-side setting. Offering it as TO creates a chip that can only
     * fail admission (GUARD_MODEL_INTENT_IMMUTABLE); it stays in the roster for attribution.
     */
    const isSelectableTarget = (item: SessionParticipantView): boolean =>
        item.role !== "GUARD" &&
        !item.disabledAt &&
        Boolean(item.displayName) &&
        !isOwnHumanRow(item, deps.currentUserId.value);
    const toTargetCandidates = computed(() =>
        roster().filter(isSelectableTarget),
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
    /** 手动移除过的自动 TO：文本里还挂着这个 @Agent 时不再自动加回。 */
    let toSuppressed = new Set<string>();
    /**
     * 会话默认 TO（`deliveryDefaults` 含 "to" 的启用 AGENT）只用于**预置可见 chip**。
     * 未操作时 payload 仍省略，让 CP 按会话默认 TO 派发；显式清除才发 `[]`。
     */
    const defaultToParticipantIds = computed(() =>
        roster()
            .filter(
                (item) =>
                    item.principalKind === "AGENT" &&
                    !item.disabledAt &&
                    (item.deliveryDefaults ?? []).includes("to"),
            )
            .map((item) => item.participantId),
    );
    let autoSeededIds = new Set<string>();
    let seededSessionId = "";

    function seedDefaultTo(sessionId: string): void {
        if (sessionId !== seededSessionId) {
            seededSessionId = sessionId;
            toTargetIds.value = [];
            toTargetsTouched.value = false;
            toSuppressed = new Set<string>();
            autoSeededIds = new Set<string>();
        }
        if (toTargetsTouched.value) return;
        // 只有当前 chips 仍是上一轮种子（或为空）时才刷新；用户/@ 已加入的其他目标不得被覆盖。
        const pristine = toTargetIds.value.every((id) => autoSeededIds.has(id));
        if (!pristine) return;
        const candidates = new Set(toTargetCandidates.value.map((item) => item.participantId));
        const next = defaultToParticipantIds.value.filter((id) => candidates.has(id));
        toTargetIds.value = next;
        autoSeededIds = new Set(next);
    }

    watch(
        [() => deps.sessionId(), () => deps.participants()],
        ([sessionId]) => seedDefaultTo(sessionId),
        { immediate: true },
    );
    /** 深链「不可满足」的用户可见面（`blocked_unsat` 的落点）。 */
    const unsatRecipients = ref<string[]>([]);

    /** 发送用的 TO 载荷：非空 ⇒ 数组；空但动过 ⇒ **显式 []**；从未动过 ⇒ undefined（省略）。 */
    const toTargetsPayload = computed(() => {
        if (activeToTargetIds.value.length > 0) {
            // 只显示默认 TO 种子时仍省略，避免把 UI 的展示预置变成一次显式收件人选择。
            const onlyDefault =
                !toTargetsTouched.value &&
                activeToTargetIds.value.every((id) => autoSeededIds.has(id));
            return onlyDefault ? undefined : [...activeToTargetIds.value];
        }
        return toTargetsTouched.value ? [] : undefined;
    });

    function onToTargetsFieldChange(ids: string[]): void {
        for (const id of toTargetIds.value) {
            if (!ids.includes(id)) toSuppressed.add(id);
        }
        for (const id of ids) toSuppressed.delete(id);
        toTargetIds.value = [...ids];
        toTargetsTouched.value = true;
    }

    function resetTo(): void {
        toTargetIds.value = [];
        toTargetsTouched.value = false;
        toSuppressed = new Set<string>();
        autoSeededIds = new Set<string>();
        seedDefaultTo(deps.sessionId());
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
    function mentionedParticipants(text: string): SessionParticipantView[] {
        const mentionedRoster = roster().filter(
            (item) =>
                !item.disabledAt &&
                Boolean(item.displayName) &&
                !isSelfPrincipalRow(item, deps.currentUserId.value),
        );
        if (mentionedRoster.length === 0 || !text.includes("@")) return [];
        const found: SessionParticipantView[] = [];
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
            if (
                best !== null &&
                bestTies === 1 &&
                !found.some((item) => item.participantId === best.participantId)
            ) {
                found.push(best);
            }
        }
        return found;
    }

    function mentionedParticipantIds(text: string): string[] {
        return mentionedParticipants(text).map((item) => item.participantId);
    }

    /** `@all` is a real fan-out target even though it never lands in the CC chip list. */
    function hasAllMention(text: string): boolean {
        return /(?:^|\s)@all(?=\s|$)/i.test(text);
    }

    /** Whether the draft mentions a roster participant (or @all) that can receive this message. */
    function hasMentionRecipient(text: string): boolean {
        return hasAllMention(text) || mentionedParticipantIds(text).length > 0;
    }

    /**
     * task-2197: an `@Agent` is a TO target; a human mention keeps the existing notify-only CC
     * meaning. The same token is never added to both: TO wins for Agents.
     */
    function syncMentionsToTargets(text: string): void {
        const mentioned = mentionedParticipants(text);
        const mentionedIds = mentioned.map((item) => item.participantId);
        for (const id of ccSuppressed) {
            if (!mentionedIds.includes(id)) ccSuppressed.delete(id);
        }
        for (const id of toSuppressed) {
            if (!mentionedIds.includes(id)) toSuppressed.delete(id);
        }
        const agentAdditions = mentioned
            .filter((item) => item.principalKind === "AGENT")
            .map((item) => item.participantId)
            .filter((id) => !toTargetIds.value.includes(id) && !toSuppressed.has(id));
        if (agentAdditions.length > 0) {
            toTargetIds.value = [...toTargetIds.value, ...agentAdditions];
        }
        const ccAdditions = mentioned
            .filter((item) => item.principalKind === "HUMAN")
            .map((item) => item.participantId)
            .filter(
                (id) =>
                    !ccIds.value.includes(id) &&
                    !ccSuppressed.has(id) &&
                    !toTargetIds.value.includes(id),
            );
        if (ccAdditions.length > 0) ccIds.value = [...ccIds.value, ...ccAdditions];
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
        toTargetsPayload,
        onToTargetsFieldChange,
        hasMentionRecipient,
        ccIds,
        ccCandidates,
        showCcSection,
        ccBarVisible,
        expandCc,
        collapseCc,
        resetCc,
        resetTo,
        onCcFieldChange,
        syncMentionsToTargets,
        unsuppressCc,
    };
}
