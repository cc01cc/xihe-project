package com.cc01cc.p.xihe.cp.plugin;

import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginRecordsIndexCastTest {
    private static final UUID BINDING = UUID.fromString("11111111-2222-3333-4444-555555555555");
    private static final String NAME = "pi_contacts_by_tag_0123456789ab";
    private static final String PREDICATE = " WHERE binding_id = '" + BINDING
            + "' AND collection = 'contacts'";
    @Test
    void everyFrozenTypeProducesItsDocumentedExpression() {
        assertEquals("CREATE INDEX IF NOT EXISTS " + NAME
                        + " ON plugin_records ((doc ->> 'tag'))" + PREDICATE,
                statement("string", false), "string: (doc ->> 'f')");
        assertEquals("CREATE INDEX IF NOT EXISTS " + NAME
                        + " ON plugin_records (((doc ->> 'tag')::numeric))" + PREDICATE,
                statement("number", false), "number: ((doc ->> 'f')::numeric)");
        assertEquals("CREATE INDEX IF NOT EXISTS " + NAME
                        + " ON plugin_records (((doc ->> 'tag')::boolean))" + PREDICATE,
                statement("boolean", false), "boolean: ((doc ->> 'f')::boolean)");
        assertEquals("CREATE INDEX IF NOT EXISTS " + NAME
                        + " ON plugin_records ((doc ->> 'tag'))" + PREDICATE,
                statement("date", false), "date: (doc ->> 'f') — no cast, the stored form is canonical"
                        + " fixed-width UTC text");
    }
    @Test
    void aStringAndADateFieldBuildTheSamePhysicalElement() {
        assertEquals(statement("string", false), statement("date", false),
                "date must be indistinguishable from string on the physical side (lane B)");
    }
    @Test
    void uniqueStaysAPartialUniqueIndexOverTheSameExpression() {
        String statement = PluginIndexDdlExecutor.createStatement(BINDING, declaration(
                List.of(new PluginIndexDeclaration.DeclaredField("email", "date")), true), NAME);
        assertEquals("CREATE UNIQUE INDEX IF NOT EXISTS " + NAME
                + " ON plugin_records ((doc ->> 'email'))" + PREDICATE, statement,
                "DP-2 §6.3: a single uncrasted element is the documented unique sample");
        assertTrue(statement.contains("WHERE binding_id = '" + BINDING + "'"),
                "DP-2: the partial predicate is what keeps two workspaces from colliding");
    }
    @Test
    void severalFieldsKeepDeclarationOrderAndTheirOwnExpressions() {
        assertEquals("CREATE INDEX IF NOT EXISTS " + NAME + " ON plugin_records"
                        + " ((doc ->> 'status'), (doc ->> 'created_at'))" + PREDICATE,
                PluginIndexDdlExecutor.createStatement(BINDING, declaration(List.of(
                        new PluginIndexDeclaration.DeclaredField("status", "string"),
                        new PluginIndexDeclaration.DeclaredField("created_at", "date")), false),
                        NAME),
                "one column-list paren wraps elements separated by ', '");
    }
    @Test
    void anUndefinedFieldTypeCannotBecomeADeclaredFieldAtAll() {
        assertThrows(IllegalArgumentException.class, () ->
                new PluginIndexDeclaration.DeclaredField("tag", "text"),
                "a type outside the frozen four has no expression to build, so it may not be declared");
    }
    @Test
    void thePhysicalCastIsComparedPerFieldNotAsASet() {
        String stringThenNumber = "CREATE INDEX pi_x ON public.plugin_records USING btree"
                + " (((doc ->> 'tag'::text)), (((doc ->> 'score'::text))::numeric))";
        String numberThenString = "CREATE INDEX pi_x ON public.plugin_records USING btree"
                + " ((((doc ->> 'tag'::text))::numeric), ((doc ->> 'score'::text)))";
        PluginIndexDeclaration declared = declaration(List.of(
                new PluginIndexDeclaration.DeclaredField("tag", "string"),
                new PluginIndexDeclaration.DeclaredField("score", "number")), false);
        assertTrue(PluginIndexDdlExecutor.physicalCastsMatch(stringThenNumber, declared),
                "the definition the declaration asks for must be accepted");
        assertFalse(PluginIndexDdlExecutor.physicalCastsMatch(numberThenString, declared),
                "same cast set, wrong field: the swap must be seen as a different definition");
        assertFalse(PluginIndexDdlExecutor.physicalCastsMatch(
                "CREATE INDEX pi_x ON public.plugin_records USING btree (((doc ->> 'tag'::text)))",
                declared), "a definition missing one declared element cannot be the declared index");
    }
    @Test
    void aDateFieldRejectsAStaleCastOnItsElement() {
        PluginIndexDeclaration declared = declaration(List.of(
                new PluginIndexDeclaration.DeclaredField("when", "date")), false);
        assertFalse(PluginIndexDdlExecutor.physicalCastsMatch(
                "CREATE INDEX pi_x ON public.plugin_records USING btree"
                        + " ((((doc ->> 'when'::text))::timestamptz))", declared),
                "a cast the date lane no longer asks for is a stale definition");
        assertFalse(PluginIndexDdlExecutor.physicalCastsMatch(
                "CREATE INDEX pi_x ON public.plugin_records USING btree"
                        + " ((((doc ->> 'when'::text))::numeric))", declared),
                "a numeric cast left behind by a number→date upgrade must not survive");
        assertTrue(PluginIndexDdlExecutor.physicalCastsMatch(
                "CREATE INDEX pi_x ON public.plugin_records USING btree"
                        + " (((doc ->> 'when'::text)))", declared),
                "the uncrasted element is the date lane's definition");
    }
    private static String statement(String type, boolean unique) {
        return PluginIndexDdlExecutor.createStatement(BINDING,
                declaration(List.of(new PluginIndexDeclaration.DeclaredField("tag", type)), unique),
                NAME);
    }
    private static PluginIndexDeclaration declaration(
            List<PluginIndexDeclaration.DeclaredField> fields, boolean unique) {
        return new PluginIndexDeclaration("contacts", "by_tag", fields, unique);
    }
}
