package com.cc01cc.p.xihe.cp.skill;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillCatalogRenderFixtureTest {
    private static final Path FIXTURE = Path.of("..", "..", "spec", "fixtures",
            "skill-catalog-render.json");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static JsonNode fixture() throws IOException {
        assertTrue(Files.isRegularFile(FIXTURE),
                "shared fixture is missing: " + FIXTURE.toAbsolutePath());
        return MAPPER.readTree(Files.readString(FIXTURE));
    }
    private static JsonNode cases(JsonNode root) {
        JsonNode cases = root.path("cases");
        assertTrue(cases.isArray() && !cases.isEmpty(),
                "the shared contract needs at least one case");
        return cases;
    }
    @Test
    void cpRendersExactlyTheComponentViewTheAgentFixtureWasFrozenFrom() throws IOException {
        JsonNode root = fixture();
        for (JsonNode testCase : cases(root)) {
            SkillCatalogSourceService.ComponentView actual =
                    SkillCatalogSourceService.view(listingOf(testCase.path("listing")));
            JsonNode expected = testCase.path("componentView");
            assertEquals(expected.path("source").asText(), actual.source(),
                    testCase.path("name").asText() + ": source drifted");
            assertEquals(toJson(actual), expected,
                    testCase.path("name").asText() + ": the CP renderer drifted from the shared"
                            + " contract in spec/fixtures/skill-catalog-render.json");
            assertEquals(expected.path("items").size(), actual.items().size(),
                    testCase.path("name").asText() + ": item count drifted");
            assertEquals(expected.path("status").asText(), actual.status(),
                    testCase.path("name").asText() + ": status drifted");
            assertEquals(expected.path("truncated").asBoolean(), actual.truncated(),
                    testCase.path("name").asText() + ": truncated flag drifted");
            assertEquals(texts(expected.path("diagnostics")), actual.diagnostics(),
                    testCase.path("name").asText() + ": diagnostics drifted");
            assertEquals(expected.path("items").size(),
                    testCase.path("agent").path("items").asInt(),
                    testCase.path("name").asText() + ": the Agent fixture expects a different"
                            + " number of items than CP renders");
        }
    }
    @Test
    void cpNeverOwnsTheFraming() throws IOException {
        JsonNode root = fixture();
        String header = root.path("header").asText();
        String note = root.path("truncationNote").asText();
        String separator = root.path("separator").asText();
        assertFalse(header.isEmpty(), "the fixture must pin the header wording");
        assertFalse(note.isEmpty(), "the fixture must pin the truncation wording");
        assertFalse(separator.isEmpty(), "the fixture must pin the name/description separator");
        for (JsonNode testCase : cases(root)) {
            String name = testCase.path("name").asText();
            SkillCatalogSourceService.ComponentView view =
                    SkillCatalogSourceService.view(listingOf(testCase.path("listing")));
            for (String item : view.items()) {
                assertFalse(item.contains(note),
                        name + ": CP embedded the Agent's truncation sentence into a listing line"
                                + " (D28-41 says that wording belongs to the final renderer)");
                assertFalse(item.startsWith(header),
                        name + ": CP added the Agent's framing header to a listing line");
            }
            List<String> items = view.items();
            boolean includeDescriptions =
                    testCase.path("listing").path("includeDescriptions").asBoolean(true);
            for (int index = 0; index < items.size(); index++) {
                String description = expectedRenderedDescription(
                        testCase.path("listing").path("items").path(index), includeDescriptions);
                if (description == null) {
                    assertFalse(items.get(index).contains(separator), name
                            + ": an item without a description must render the display name alone"
                            + " (a dangling separator reads as a description that is missing)");
                } else {
                    String skillId = testCase.path("listing").path("items").path(index)
                            .path("skillId").asText("");
                    String suffix = skillId.isEmpty() ? "" : " [skillId=" + skillId + "]";
                    assertTrue(items.get(index).endsWith(separator + description + suffix), name
                            + ": item " + index + " is not `display + separator + description + skillId`");
                }
            }
        }
    }
    @Test
    void everyRenderedItemIsOneLineWithoutEdgeWhitespace() throws IOException {
        JsonNode root = fixture();
        String separator = root.path("separator").asText();
        for (JsonNode testCase : cases(root)) {
            String name = testCase.path("name").asText();
            SkillCatalogSourceService.ComponentView view =
                    SkillCatalogSourceService.view(listingOf(testCase.path("listing")));
            for (String item : view.items()) {
                assertEquals(item.strip(), item, name + ": item carries leading/trailing whitespace"
                        + " — the Agent strips each line, so the two languages would disagree on"
                        + " the same skill");
                assertFalse(item.indexOf('\n') >= 0 || item.indexOf('\r') >= 0, name + ": item spans"
                        + " more than one line — the model would read one skill as two");
                assertFalse(item.endsWith(separator), name + ": item ends with a dangling"
                        + " separator (a description that is absent must remove the separator too)");
            }
        }
    }
    @Test
    void everyLineTheAgentKeepsIsAByteIdenticalCpRenderedLine() throws IOException {
        JsonNode root = fixture();
        String header = root.path("header").asText();
        String note = root.path("truncationNote").asText();
        for (JsonNode testCase : cases(root)) {
            String name = testCase.path("name").asText();
            SkillCatalogSourceService.ComponentView view =
                    SkillCatalogSourceService.view(listingOf(testCase.path("listing")));
            String content = testCase.path("agent").path("expectedContent").asText();
            boolean expectedTruncated = testCase.path("agent").path("expectedTruncated")
                    .asBoolean();
            if (content.isEmpty()) {
                assertTrue(view.items().isEmpty(), name
                        + ": an empty slot is only legal for an empty listing");
                continue;
            }
            String[] lines = content.split("\n", -1);
            assertEquals(header, lines[0], name + ": the Agent's first line must be the header");
            int last = lines.length;
            if (last > 1 && note.equals(lines[last - 1])) {
                last--;
            }
            assertEquals(expectedTruncated, content.endsWith(note), name
                    + ": the truncation sentence must appear exactly when the listing is"
                    + " incomplete (D28-31)");
            assertEquals(expectedTruncated, lines.length > last, name
                    + ": the truncation sentence is present but the case is not truncated");
            int rendered = last - 1;
            assertTrue(rendered <= view.items().size(), name
                    + ": the Agent rendered more lines than CP produced");
            for (int index = 0; index < rendered; index++) {
                assertEquals(view.items().get(index), lines[index + 1], name
                        + ": line " + index + " was re-worded between CP and the Agent; the Agent"
                        + " may drop a tail but must not rewrite a line");
            }
        }
    }
    @Test
    void theSnapshotPathRendersTheSameLinesAsTheLivePath() throws IOException {
        JsonNode root = fixture();
        for (JsonNode testCase : cases(root)) {
            String name = testCase.path("name").asText();
            SkillCatalogSourceService.Listing listing = listingOf(testCase.path("listing"));
            ObjectNode snapshot = MAPPER.createObjectNode();
            snapshot.put("status", listing.status());
            snapshot.put("truncated", listing.truncated());
            snapshot.put("maxSkills", listing.maxSkills());
            snapshot.set("diagnostics", MAPPER.valueToTree(listing.diagnostics()));
            snapshot.set("items", MAPPER.valueToTree(snapshotItems(testCase.path("listing"))));
            SkillCatalogSourceService.Request request = new SkillCatalogSourceService.Request(
                    null, null, null, listing.maxSkills(), listing.includeDescriptions(),
                    SkillCatalogSourceService.SORT_BINDING);
            assertEquals(SkillCatalogSourceService.view(listing).items(),
                    SkillCatalogSourceService.renderFromSnapshot(snapshot, request).items(),
                    name + ": the frozen-snapshot renderer drifted from the live renderer"
                            + " (D28-39 says they are the same lines)");
        }
    }
    @Test
    void theFixtureKeepsCoveringTheScenariosTheContractNeeds() throws IOException {
        JsonNode root = fixture();
        Set<String> statuses = new LinkedHashSet<>();
        Set<String> diagnostics = new LinkedHashSet<>();
        Set<String> names = new LinkedHashSet<>();
        boolean collision = false;
        boolean withoutDescriptions = false;
        boolean truncated = false;
        for (JsonNode testCase : cases(root)) {
            JsonNode listing = testCase.path("listing");
            names.add(testCase.path("name").asText());
            statuses.add(listing.path("status").asText());
            diagnostics.addAll(texts(listing.path("diagnostics")));
            collision |= listing.path("collision").asBoolean(false);
            withoutDescriptions |= !listing.path("includeDescriptions").asBoolean(true);
            truncated |= listing.path("truncated").asBoolean(false);
        }
        assertTrue(statuses.contains(SkillCatalogSourceService.STATUS_READY), "ready case missing");
        assertTrue(statuses.contains(SkillCatalogSourceService.STATUS_TRUNCATED),
                "truncated case missing");
        assertTrue(statuses.contains(SkillCatalogSourceService.STATUS_EMPTY), "empty case missing");
        assertTrue(statuses.contains(SkillCatalogSourceService.STATUS_FAILED), "failed case missing");
        assertTrue(truncated, "no case exercises the CP-side maxSkills cut");
        assertTrue(collision, "no case exercises the qualified (three-segment) name");
        assertTrue(withoutDescriptions, "no case exercises includeDescriptions=false");
        assertTrue(diagnostics.contains(SkillCatalogSourceService.DIAG_MAX_SKILLS),
                "no case reports the maxSkills diagnostic");
        assertTrue(diagnostics.contains(SkillCatalogSourceService.DIAG_COLLISION),
                "no case reports the name-collision diagnostic");
        assertTrue(diagnostics.contains(SkillCatalogSourceService.DIAG_EMPTY),
                "no case reports the empty-listing diagnostic");
        assertTrue(diagnostics.contains(SkillCatalogSourceService.DIAG_RESOLVE_FAILED),
                "no case reports the resolve-failure diagnostic");
        assertTrue(names.containsAll(Set.of("dirty-description-whitespace",
                        "dirty-description-blank", "dirty-description-multiline")),
                "the dirty-description cases (whitespace / blank / multiline) are missing: " + names);
    }
    private static SkillCatalogSourceService.Listing listingOf(JsonNode listing) {
        List<SkillCatalogSourceService.Item> items = new ArrayList<>();
        for (JsonNode entry : listing.path("items")) {
            JsonNode tier = entry.path("tier");
            JsonNode description = entry.path("description");
            items.add(new SkillCatalogSourceService.Item(
                    UUID.fromString(entry.path("skillId").asText()),
                    entry.path("qualifiedName").asText(""),
                    entry.path("name").asText(""),
                    description.isNull() ? null : description.asText(""),
                    1,
                    "",
                    false,
                    tier.path("subjectType").asText(""),
                    tier.path("scopeType").asText(""),
                    tier.path("definitionScopeType").asText("")));
        }
        return new SkillCatalogSourceService.Listing(
                listing.path("status").asText(""),
                List.copyOf(items),
                listing.path("truncated").asBoolean(false),
                List.copyOf(texts(listing.path("diagnostics"))),
                listing.path("maxSkills").asInt(SkillCatalogSourceService.DEFAULT_MAX_SKILLS),
                listing.path("includeDescriptions").asBoolean(true),
                listing.path("collision").asBoolean(false));
    }
    private static ArrayNode snapshotItems(JsonNode listing) {
        ArrayNode items = MAPPER.createArrayNode();
        for (JsonNode entry : listing.path("items")) {
            ObjectNode item = items.addObject();
            item.put("skillId", entry.path("skillId").asText());
            item.put("qualifiedName", entry.path("qualifiedName").asText());
            item.put("name", entry.path("name").asText());
            item.set("description", entry.path("description"));
            item.put("version", 1);
            item.put("contentHash", "");
            item.put("oversize", false);
            item.set("tier", entry.path("tier"));
        }
        return items;
    }
    private static String expectedRenderedDescription(JsonNode entry, boolean includeDescriptions) {
        if (!includeDescriptions) {
            return null;
        }
        if (entry.has("descriptionRendered")) {
            JsonNode rendered = entry.path("descriptionRendered");
            return rendered.isNull() ? null : rendered.asText();
        }
        JsonNode description = entry.path("description");
        return description.isNull() ? null : description.asText();
    }
    private static List<String> texts(JsonNode array) {
        List<String> values = new ArrayList<>();
        for (JsonNode node : array) {
            values.add(node.asText());
        }
        return List.copyOf(values);
    }
    private static JsonNode toJson(SkillCatalogSourceService.ComponentView view) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("status", view.status());
        node.put("source", view.source());
        node.set("items", MAPPER.valueToTree(view.items()));
        node.put("truncated", view.truncated());
        node.set("diagnostics", MAPPER.valueToTree(view.diagnostics()));
        return node;
    }
}
