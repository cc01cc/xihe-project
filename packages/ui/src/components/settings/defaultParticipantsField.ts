/**
 * Adds the friendly `defaultParticipants` field to the agent-config form when absent, and upgrades
 * an existing generated `json` entry to the friendly editor.
 *
 * <p>The catalog is a generated mirror of the CP schema, where an array still flattens to `json`.
 * Replacing it at render time keeps the generated file untouched while the settings page always
 * offers names, TO/CC/mention_only choices and payload-preserving edits.</p>
 */
export function withDefaultParticipantsField<T extends { key: string }>(
    domain: string,
    fields: T[],
    label: string,
): T[] {
    if (domain !== "agent-config") {
        return fields;
    }
    const index = fields.findIndex((field) => field.key === "defaultParticipants");
    if (index < 0) {
        return [
            ...fields,
            { key: "defaultParticipants", label, type: "participants" } as unknown as T,
        ];
    }
    const existing = fields[index]!;
    if ((existing as { type?: string }).type === "participants") return fields;
    const upgraded = {
        ...existing,
        label: (existing as { label?: string }).label || label,
        type: "participants",
    } as unknown as T;
    return [...fields.slice(0, index), upgraded, ...fields.slice(index + 1)];
}
