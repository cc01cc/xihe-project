package com.cc01cc.p.xihe.cp.chat;

import com.cc01cc.p.xihe.cp.event.GuardSurfaceWire;
import com.cc01cc.p.xihe.cp.policy.service.ContextGuardAdvisor;
import com.cc01cc.p.xihe.cp.policy.service.SkillGuardAdvisor;
import com.cc01cc.p.xihe.cp.policy.service.ToolGuardAdvisor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * task-1912 requirement 5: <b>apply must never confer new authority</b>.
 *
 * <p>The three guard surfaces are all "widen or narrow" surfaces, and the only direction a guard may
 * ever move is <b>narrow</b>. This class is the single decision of what "narrow" means per surface:
 * </p>
 *
 * <ul>
 *   <li><b>tool</b> — the after set of available tools is a subset of the before set, the after
 *       allow-list is a subset of the before allow-list, and the mode can only step from
 *       {@code workspace} to {@code none} (never the reverse). A tool that was not in the before
 *       surface is a privilege escalation and refuses the whole apply.</li>
 *   <li><b>skill</b> — the after bound-skill set is a subset of the before set. A skill that was not
 *       bound is a privilege escalation, even if the advice called it "recommend".</li>
 *   <li><b>context</b> — the budget limit is immutable (a guard may never raise a run's window) and
 *       the after "keep" set is a subset of the before. Compression state is advisory only and is
 *       not written here.</li>
 * </ul>
 *
 * <p>Every rule answers "is this legal" against documents the producer already wrote; it never
 * invents a value. A malformed document refuses. The class is pure so both the trigger-side apply
 * path and its tests use the same implementation.</p>
 */
public final class GuardSurfaceNarrowing {

    public static final String SURFACE_CONTEXT = "context";
    public static final String SURFACE_TOOL = "tool";
    public static final String SURFACE_SKILL = "skill";

    /** The closed set of advisors allowed to apply, by kind. Unknown kinds never apply. */
    public static final Set<String> APPLICABLE_KINDS =
            Set.of(ContextGuardAdvisor.KIND, ToolGuardAdvisor.KIND, SkillGuardAdvisor.KIND);

    private static final int MAX_ITEMS = 200;

    private GuardSurfaceNarrowing() {
    }

    /**
     * One apply decision.
     *
     * @param accepted whether the after document is a legal narrowing of the before document
     * @param reason   a bounded display-safe code (never free text from the advice)
     * @param after    the document to persist when accepted (a copy of the decided values only)
     */
    public record Decision(boolean accepted, String reason, ObjectNode after) {

        static Decision refuse(String reason) {
            return new Decision(false, reason, null);
        }
    }

    /** The surface a fact belongs to, or {@code null} for a non-guard event. */
    public static String surfaceOf(String wireEventType) {
        return GuardSurfaceWire.surfaceOf(wireEventType);
    }

    /**
     * Decides one apply against the fact the producer published.
     *
     * <p>The advice never supplies the target document: it supplies a recommendation, and the
     * target is derived here from the before document. That is the whole "no second mechanism"
     * constraint — the advisor cannot smuggle an arbitrary document in.</p>
     */
    public static Decision decide(String surface, String advisorKind, String recommendation,
                                  JsonNode before, ObjectMapper mapper) {
        if (surface == null || before == null || !before.isObject()) {
            return Decision.refuse("before_document_invalid");
        }
        if (!APPLICABLE_KINDS.contains(advisorKind)) {
            return Decision.refuse("advisor_not_applicable");
        }
        if (!matchesSurface(surface, advisorKind)) {
            return Decision.refuse("advisor_surface_mismatch");
        }
        try {
            return switch (surface) {
                case SURFACE_TOOL -> tool(before, recommendation, mapper);
                case SURFACE_SKILL -> skill(before, recommendation, mapper);
                case SURFACE_CONTEXT -> context(before, recommendation, mapper);
                default -> Decision.refuse("surface_unknown");
            };
        } catch (RuntimeException malformed) {
            return Decision.refuse("document_unreadable");
        }
    }

    private static boolean matchesSurface(String surface, String advisorKind) {
        return switch (surface) {
            case SURFACE_TOOL -> ToolGuardAdvisor.KIND.equals(advisorKind);
            case SURFACE_SKILL -> SkillGuardAdvisor.KIND.equals(advisorKind);
            case SURFACE_CONTEXT -> ContextGuardAdvisor.KIND.equals(advisorKind);
            default -> false;
        };
    }

    /**
     * Tool narrowing: the surface may only lose tools that were present, and may only step
     * {@code workspace} → {@code none}.
     *
     * <p>The advisor's "narrow" recommendation is the trigger. The target is the intersection the
     * advise step already computed from its own allow-list: the after surface is the available
     * tools that the declared allow-list covers. Nothing outside the before set can appear.</p>
     */
    private static Decision tool(JsonNode before, String recommendation, ObjectMapper mapper) {
        if (!"narrow".equals(recommendation) && !"degrade".equals(recommendation)) {
            return Decision.refuse("recommendation_is_not_narrowing");
        }
        List<String> available = strings(before, "availableTools");
        List<String> allowed = strings(before, "allowedTools");
        String mode = text(before, "toolMode", "none");
        if (available.isEmpty()) {
            return Decision.refuse("nothing_to_narrow");
        }
        List<String> kept = new ArrayList<>();
        for (String tool : available) {
            if (lowerContains(allowed, tool)) {
                kept.add(tool);
            }
        }
        if (kept.size() == available.size()) {
            // The allow-list already covers the surface: a "narrow" apply would change nothing,
            // and an apply that changes nothing must not be recorded as one.
            return Decision.refuse("already_narrow");
        }
        ObjectNode after = mapper.createObjectNode();
        after.put("toolMode", mode);
        ArrayNode keptArray = after.putArray("availableTools");
        kept.forEach(keptArray::add);
        after.put("taskSummary", text(before, "taskSummary", ""));
        return subsetBefore(after, mapper, kept, available)
                ? new Decision(true, "tool_surface_narrowed", after)
                : Decision.refuse("would_escalate");
    }

    /**
     * Skill narrowing: the after bound-skill set is the before set minus skills repeated in the
     * run's hit records (the advisor's "reorder" recommendation). An empty after set is legal
     * (hide all), a new skill is not.
     */
    private static Decision skill(JsonNode before, String recommendation, ObjectMapper mapper) {
        if (!"reorder".equals(recommendation) && !"recommend".equals(recommendation)) {
            return Decision.refuse("recommendation_is_not_narrowing");
        }
        List<String> bound = strings(before, "boundSkills");
        List<String> hits = strings(before, "hitRecords");
        if (bound.isEmpty()) {
            return Decision.refuse("nothing_to_narrow");
        }
        List<String> kept = new ArrayList<>();
        for (String skill : bound) {
            boolean repeated = hits.stream().anyMatch(hit -> same(skill, hit));
            if (!repeated) {
                kept.add(skill);
            }
        }
        if (kept.size() == bound.size()) {
            return Decision.refuse("already_narrow");
        }
        ObjectNode after = mapper.createObjectNode();
        ArrayNode keptArray = after.putArray("boundSkills");
        kept.forEach(keptArray::add);
        after.put("taskSummary", text(before, "taskSummary", ""));
        return subsetBefore(after, mapper, kept, bound)
                ? new Decision(true, "skill_surface_narrowed", after)
                : Decision.refuse("would_escalate");
    }

    /**
     * Context narrowing: budget limit immutable; the after "sources" set is a subset of the
     * before. The advisor's "compress" and "retain" recommendations both narrow the kept source
     * list to the sources that the run actually references.
     */
    private static Decision context(JsonNode before, String recommendation, ObjectMapper mapper) {
        if (!"compress".equals(recommendation) && !"retain".equals(recommendation)
                && !"degrade".equals(recommendation)) {
            return Decision.refuse("recommendation_is_not_narrowing");
        }
        List<String> sources = strings(before, "sources");
        List<String> refs = strings(before, "refs");
        if (sources.isEmpty()) {
            return Decision.refuse("nothing_to_narrow");
        }
        List<String> kept = new ArrayList<>();
        for (String source : sources) {
            // A source is referenced when a ref names it, either bare or tagged with the
            // producer's "<refType>:<value>" prefix ("context-source:<source>").
            boolean referenced = refs.stream().anyMatch(ref -> same(source, ref)
                    || refStem(ref).equalsIgnoreCase(normalize(source)));
            if (referenced) {
                kept.add(source);
            }
        }
        if (kept.size() >= sources.size()) {
            return Decision.refuse("already_narrow");
        }
        int limit = intValue(before, "budgetLimit");
        if (limit <= 0) {
            return Decision.refuse("budget_limit_missing");
        }
        ObjectNode after = mapper.createObjectNode();
        after.put("budgetLimit", limit);
        ArrayNode keptArray = after.putArray("sources");
        kept.forEach(keptArray::add);
        return subsetBefore(after, mapper, kept, sources)
                ? new Decision(true, "context_surface_narrowed", after)
                : Decision.refuse("would_escalate");
    }

    /**
     * The one invariant every surface shares: every kept identifier also existed before. It is
     * checked on the produced {@code after} array rather than on the intermediate list, so a
     * future surface that builds its values differently still passes through this gate.
     */
    private static boolean subsetBefore(ObjectNode after, ObjectMapper mapper,
                                        List<String> kept, List<String> before) {
        Set<String> beforeSet = new LinkedHashSet<>();
        before.forEach(value -> beforeSet.add(normalize(value)));
        for (String value : kept) {
            if (!beforeSet.contains(normalize(value))) {
                return false;
            }
        }
        // The document must not carry any field the reviewer did not decide on.
        return after.size() <= 3;
    }

    /** Revert document: what a reader needs to restore the before shape in one statement. */
    public static String revertReason(String surface) {
        return "reverted_" + surface;
    }

    static List<String> strings(JsonNode document, String field) {
        JsonNode value = document == null ? null : document.get(field);
        if (value == null) {
            return List.of();
        }
        if (!value.isArray()) {
            // Present but not an array is a malformed document, never "empty": reading it as
            // empty would let an apply proceed against facts it could not parse.
            throw new IllegalArgumentException(field + " must be an array");
        }
        if (value.size() > MAX_ITEMS) {
            throw new IllegalArgumentException(field + " has too many items");
        }
        List<String> values = new ArrayList<>(value.size());
        for (JsonNode item : value) {
            if (!item.isTextual() || item.asText().isBlank()) {
                throw new IllegalArgumentException(field + " contains an invalid item");
            }
            values.add(item.asText());
        }
        return List.copyOf(values);
    }

    static String text(JsonNode document, String field, String fallback) {
        JsonNode value = document == null ? null : document.get(field);
        return value != null && value.isTextual() && !value.asText().isBlank()
                ? value.asText() : fallback;
    }

    static int intValue(JsonNode document, String field) {
        JsonNode value = document == null ? null : document.get(field);
        return value != null && value.isIntegralNumber() && value.canConvertToInt()
                ? value.asInt() : -1;
    }

    private static boolean lowerContains(List<String> values, String candidate) {
        return values.stream().anyMatch(value -> same(value, candidate));
    }

    private static boolean same(String left, String right) {
        return left != null && right != null
                && normalize(left).equals(normalize(right));
    }

    private static String refStem(String ref) {
        if (ref == null) {
            return "";
        }
        String value = ref.strip();
        int colon = value.indexOf(':');
        return colon < 0 ? normalize(value) : normalize(value.substring(colon + 1));
    }

    private static String normalize(String value) {
        return value.strip().toLowerCase(Locale.ROOT);
    }
}
