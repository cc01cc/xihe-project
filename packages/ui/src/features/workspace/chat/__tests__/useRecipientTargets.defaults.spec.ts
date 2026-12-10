import { describe, expect, it } from "vitest";
import { computed, nextTick, ref } from "vue";
import { useRecipientTargets } from "../components/input-area/useRecipientTargets";
import type { SessionParticipantView } from "../../../../types/participant";

function participant(
    participantId: string,
    principalId: string,
    kind: "AGENT" | "HUMAN",
    displayName: string,
    deliveryDefaults: string[] | null = null,
): SessionParticipantView {
    return {
        participantId,
        principalKind: kind,
        principalId,
        displayName,
        role: kind === "HUMAN" ? "MEMBER" : "MEMBER",
        orderIndex: 10,
        wakePolicy: "MENTION",
        respondPolicy: "WHEN_MENTIONED",
        deliveryDefaults,
    };
}

/**
 * task-2197: an untouched composer omits `toParticipantIds` so CP applies the Session's default TO
 * (never a role); an explicit clear is `[]`, and an `@Agent` token enters TO.
 */
describe("useRecipientTargets default TO", () => {
    function harness() {
        const sessionId = ref("session-1");
        const participants = ref<SessionParticipantView[] | null>(null);
        const targets = useRecipientTargets({
            sessionId: () => sessionId.value,
            participants: () => participants.value,
            currentUserId: computed(() => "user-1"),
        });
        return { sessionId, participants, targets };
    }

    it("preloads the default TO chip but still omits TO until the user changes it", async () => {
        const { participants, targets } = harness();
        participants.value = [
            participant("agent-a", "principal-a", "AGENT", "Alice", ["to"]),
            participant("agent-b", "principal-b", "AGENT", "Bob", ["cc"]),
            participant("human-1", "user-1", "HUMAN", "Me", ["to"]),
        ];
        await nextTick();
        // The chip is visible so the composer names the default responder, but the payload stays
        // omitted: CP owns the default-TO decision until the user actually changes the selection.
        expect(targets.toTargetIds.value).toEqual(["agent-a"]);
        // Omission is the signal that CP should apply the stored default TO; sending an explicit
        // list here would union UI defaults with the user's choice (the 5-Agent regression).
        expect(targets.toTargetsPayload.value).toBeUndefined();

        targets.onToTargetsFieldChange([]);
        expect(targets.toTargetsPayload.value).toEqual([]);
        expect(targets.toTargetIds.value).toEqual([]);

        // A later session-list refresh must not resurrect a default the user cleared.
        participants.value = [...participants.value];
        await nextTick();
        expect(targets.toTargetsPayload.value).toEqual([]);
    });

    it("an @Agent enters TO while a human mention stays in CC", async () => {
        const { participants, targets } = harness();
        participants.value = [
            participant("agent-a", "principal-a", "AGENT", "Alice", ["to"]),
            participant("agent-b", "principal-b", "AGENT", "Bob"),
            participant("human-2", "user-2", "HUMAN", "Carol"),
        ];
        await nextTick();

        targets.syncMentionsToTargets("hello @Bob and @Carol");

        // The visible default chip and the explicit mention are both recipients, so the payload
        // names both instead of silently dropping the chip the user can see.
        expect(targets.toTargetIds.value).toEqual(["agent-a", "agent-b"]);
        expect(targets.toTargetsPayload.value).toEqual(["agent-a", "agent-b"]);
        expect(targets.ccIds.value).toEqual(["human-2"]);
    });

    it("resetting for a new session restores the omitted-TO state", async () => {
        const { sessionId, participants, targets } = harness();
        participants.value = [participant("agent-a", "principal-a", "AGENT", "Alice", ["to"])];
        await nextTick();
        targets.onToTargetsFieldChange([]);
        expect(targets.toTargetsPayload.value).toEqual([]);

        targets.resetTo();
        sessionId.value = "session-2";
        participants.value = [participant("agent-c", "principal-c", "AGENT", "Cara", ["to"])];
        await nextTick();

        expect(targets.toTargetIds.value).toEqual(["agent-c"]);
        expect(targets.toTargetsPayload.value).toBeUndefined();
    });

    it("an empty default TO does not invent a responder", async () => {
        const { participants, targets } = harness();
        participants.value = [
            participant("agent-a", "principal-a", "AGENT", "Alice", ["cc"]),
            participant("agent-b", "principal-b", "AGENT", "Bob"),
        ];
        await nextTick();

        expect(targets.toTargetIds.value).toEqual([]);
        expect(targets.toTargetsPayload.value).toBeUndefined();
    });

    it("never offers a GUARD as a TO target", async () => {
        const { participants, targets } = harness();
        participants.value = [
            participant("agent-a", "principal-a", "AGENT", "Alice", ["to"]),
            {
                ...participant("guard-1", "principal-g", "AGENT", "DecisionGuard", ["to"]),
                role: "GUARD",
            },
        ];
        await nextTick();

        expect(targets.toTargetCandidates.value.map((item) => item.participantId)).toEqual([
            "agent-a",
        ]);
        expect(targets.toTargetIds.value).toEqual(["agent-a"]);
    });
});
