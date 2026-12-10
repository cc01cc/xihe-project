/** Adds the friendly `defaultParticipants` field to the agent-config form when absent. */
export function withDefaultParticipantsField<T extends { key: string }>(
    domain: string,
    fields: T[],
    label: string,
): T[] {
    if (domain !== "agent-config" || fields.some((field) => field.key === "defaultParticipants")) {
        return fields;
    }
    return [...fields, { key: "defaultParticipants", label, type: "participants" } as unknown as T];
}
