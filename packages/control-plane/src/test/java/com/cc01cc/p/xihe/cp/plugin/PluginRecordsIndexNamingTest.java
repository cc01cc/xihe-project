package com.cc01cc.p.xihe.cp.plugin;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginRecordsIndexNamingTest {
    private static final UUID BINDING = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final UUID OTHER_BINDING =
            UUID.fromString("66666666-7777-8888-9999-aaaaaaaaaaaa");
    @Test
    void theSameIdentityAlwaysYieldsTheSameName() {
        String first = PluginIndexNaming.physicalName(BINDING, "contacts", "by_email");
        String second = PluginIndexNaming.physicalName(BINDING, "contacts", "by_email");
        assertEquals(first, second, "index naming must be deterministic across calls");
        assertTrue(first.startsWith(PluginIndexNaming.PREFIX),
                "the name must carry the plugin-index namespace prefix: " + first);
    }
    @Test
    void aDifferentIdentityYieldsADifferentName() {
        String base = PluginIndexNaming.physicalName(BINDING, "contacts", "by_email");
        assertNotEquals(base,
                PluginIndexNaming.physicalName(OTHER_BINDING, "contacts", "by_email"),
                "two bindings must not share one physical index");
        assertNotEquals(base,
                PluginIndexNaming.physicalName(BINDING, "notes", "by_email"),
                "two collections must not share one physical index");
        assertNotEquals(base,
                PluginIndexNaming.physicalName(BINDING, "contacts", "by_phone"),
                "two declarations must not share one physical index");
    }
    @Test
    void theNameFitsTheServerIdentifierLimitEvenForTheLongestLegalSegments() {
        String collection = "c" + "o".repeat(31);
        String index = "i" + "n".repeat(31);
        String name = PluginIndexNaming.physicalName(BINDING, collection, index);
        assertTrue(name.length() <= PluginIndexNaming.MAX_IDENTIFIER,
                "identifier must fit NAMEDATALEN-1, got " + name.length() + ": " + name);
        assertNotEquals(name, PluginIndexNaming.physicalName(BINDING, collection,
                index.substring(0, index.length() - 1) + "x"));
    }
    @Test
    void theNameIsRecomputableFromIndexRecordColumnsAlone() {
        UUID bindingId = UUID.randomUUID();
        String collection = "contacts";
        String indexName = "by_email";
        String created = PluginIndexNaming.physicalName(bindingId, collection, indexName);
        UUID recomputedFromRecord = bindingId;
        assertEquals(created,
                PluginIndexNaming.physicalName(recomputedFromRecord, collection, indexName),
                "cleanup recomputes the name from the index record, so the inputs must be exactly the"
                        + " index-record key columns");
    }
    @Test
    void anIllegalSegmentIsRejectedInsteadOfEscaped() {
        for (String illegal : List.of("Upper", "1leading", "has-dash", "semi;drop", "",
                "a".repeat(33), "with space")) {
            assertFalse(PluginIndexNaming.isSafeSegment(illegal),
                    "must refuse illegal segment: " + illegal);
        }
        assertThrows(IllegalArgumentException.class,
                () -> PluginIndexNaming.physicalName(BINDING, "contacts", "by email"),
                "an illegal index name must throw instead of being spliced into DDL");
        assertThrows(IllegalArgumentException.class,
                () -> PluginIndexNaming.physicalName(BINDING, "Contacts", "by_email"),
                "an illegal collection must throw as well");
    }
    @Test
    void onlyADeclarableShapeMayReachTheExecutor() {
        assertTrue(PluginIndexNaming.isDeclarable(
                new PluginIndexDeclaration("contacts", "by_email", List.of(field("email")), false)));
        assertFalse(PluginIndexNaming.isDeclarable(
                        new PluginIndexDeclaration("contacts", "by_email", List.of(), false)),
                "an index with no fields is not installable");
        assertFalse(PluginIndexNaming.isDeclarable(new PluginIndexDeclaration("contacts",
                        "by_email", List.of(field("a"), field("b"), field("c"), field("d"),
                                field("e")), false)),
                "QUOTA-8 caps an index at 4 fields");
        assertFalse(PluginIndexNaming.isDeclarable(new PluginIndexDeclaration("contacts",
                        "by_email", List.of(field("Email")), false)),
                "a non-grammar field name must be refused");
    }
    @Test
    void manifestProjectionReadsOnlyDeclaredIndexes() {
        ObjectMapper mapper = new ObjectMapper();
        ObjectNode manifest = mapper.createObjectNode();
        ArrayNode collections = manifest.putObject("storage").putArray("collections");
        ObjectNode contacts = collections.addObject();
        contacts.put("name", "contacts");
        contacts.putArray("fields").addObject().put("name", "email").put("type", "date");
        ObjectNode byEmail = contacts.putArray("indexes").addObject();
        byEmail.put("name", "by_email");
        byEmail.putArray("fields").add("email");
        byEmail.put("unique", true);
        ObjectNode notes = collections.addObject();
        notes.put("name", "notes");
        notes.putArray("fields").addObject().put("name", "title").put("type", "string");
        notes.putArray("indexes");
        List<PluginIndexDeclaration> declarations = PluginIndexDeclaration.from(manifest);
        assertEquals(1, declarations.size(),
                "only indexes that are actually declared become declarations");
        PluginIndexDeclaration declaration = declarations.get(0);
        assertEquals("contacts", declaration.collection());
        assertEquals("by_email", declaration.name());
        assertEquals(List.of("email"), declaration.fieldNames(),
                "the index record stores field names only (DP-3)");
        assertEquals(List.of(new PluginIndexDeclaration.DeclaredField("email", "date")),
                declaration.fields(),
                "the type comes from the collection's declaration, not from the index");
        assertTrue(declaration.unique(), "the unique flag must survive the projection");
        assertEquals(List.of(), PluginIndexDeclaration.from(mapper.createObjectNode()),
                "a manifest without storage declares no indexes");
    }
    private static PluginIndexDeclaration.DeclaredField field(String name) {
        return new PluginIndexDeclaration.DeclaredField(name, "string");
    }
}
