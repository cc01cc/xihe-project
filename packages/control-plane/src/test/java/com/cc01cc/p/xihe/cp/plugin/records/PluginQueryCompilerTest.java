package com.cc01cc.p.xihe.cp.plugin.records;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginQueryCompilerTest {
    private static final PluginRecordSchema.Collection NOTES = new PluginRecordSchema.Collection(
            "notes", Set.of("status", "name", "n", "updated_by"), null, List.of());
    @Test
    void equalityUsesTheDeclaredTextExpression() {
        PluginQueryCompiler.Plan plan = compile("eq(status,\"active\")");
        assertEquals("doc->>'status' = ?", plan.whereSql());
        assertEquals(List.of("active"), plan.whereArgs());
    }
    @Test
    void comparisonOperatorsMapToTheirSqlForms() {
        assertEquals("doc->>'n' <> ?", compile("ne(n,\"1\")").whereSql());
        assertEquals("doc->>'n' > ?", compile("gt(n,\"1\")").whereSql());
        assertEquals("doc->>'n' >= ?", compile("gte(n,\"1\")").whereSql());
        assertEquals("doc->>'n' < ?", compile("lt(n,\"1\")").whereSql());
        assertEquals("doc->>'n' <= ?", compile("lte(n,\"1\")").whereSql());
    }
    @Test
    void prefixEscapesLikeMetacharacters() {
        PluginQueryCompiler.Plan plan = compile("prefix(name,\"a%b_c\\\\d\")");
        assertEquals("doc->>'name' LIKE ? ESCAPE '\\'", plan.whereSql());
        assertEquals(List.of("a\\%b\\_c\\\\d%"), plan.whereArgs());
    }
    @Test
    void inBindsOnePlaceholderPerValue() {
        PluginQueryCompiler.Plan plan = compile("in(status,[\"draft\",\"live\",\"done\"])");
        assertEquals("doc->>'status' IN (?, ?, ?)", plan.whereSql());
        assertEquals(List.of("draft", "live", "done"), plan.whereArgs());
    }
    @Test
    void conjunctionsAreAndOnlyAndCaseInsensitive() {
        PluginQueryCompiler.Plan lower = compile("eq(status,\"live\") and gt(n,\"3\")");
        PluginQueryCompiler.Plan upper = compile("eq(status,\"live\") And gt(n,\"3\")");
        assertEquals("doc->>'status' = ? AND doc->>'n' > ?", lower.whereSql());
        assertEquals(lower.whereSql(), upper.whereSql());
        assertEquals(List.of("live", "3"), lower.whereArgs());
    }
    @Test
    void undeclaredFieldIsRefused() {
        assertInvalidFilter("eq(secret,\"x\")");
        assertInvalidFilter("prefix(secret,\"x\")");
        assertInvalidFilter("in(secret,[\"x\"])");
    }
    @Test
    void booleanOperatorsAndPathsAreRefused() {
        assertInvalidFilter("eq(status,\"live\") OR eq(status,\"done\")");
        assertInvalidFilter("not(eq(status,\"live\"))");
        assertInvalidFilter("eq(status,\"live\") and not(eq(n,\"1\"))");
        assertInvalidFilter("eq(owner.name,\"x\")");
        assertInvalidFilter("eq(status->>name,\"x\")");
    }
    @Test
    void malformedFiltersAreRefused() {
        assertInvalidFilter("eq(status)");
        assertInvalidFilter("eq(status,)");
        assertInvalidFilter("eq(status,\"live\"");
        assertInvalidFilter("(status,\"live\")");
        assertInvalidFilter("like(status,\"live\")");
        assertInvalidFilter("eq(status,{\"a\":1})");
        assertInvalidFilter("eq(status,[\"a\"])");
        assertInvalidFilter("in(status,\"live\")");
        assertInvalidFilter("in(status,[])");
        assertInvalidFilter("in(status,[null])");
        assertInvalidFilter("in(status,[[\"a\"]])");
        assertInvalidFilter("eq(status,\"live\") eq(n,\"1\")");
    }
    @Test
    void blankFilterMeansNoFilter() {
        for (String blank : new String[] {null, "", "   "}) {
            PluginQueryCompiler.Plan plan = PluginQueryCompiler.compile(NOTES, blank, null, null, null);
            assertEquals("TRUE", plan.whereSql(), "blank filter must not add a predicate");
            assertTrue(plan.whereArgs().isEmpty());
        }
    }
    @Test
    void nullComparisonsAreIsNullForms() {
        assertEquals("doc->>'status' IS NULL", compile("eq(status,null)").whereSql());
        assertTrue(compile("eq(status,null)").whereArgs().isEmpty());
        assertEquals("doc->>'status' IS NOT NULL", compile("ne(status,null)").whereSql());
        assertTrue(compile("ne(status,null)").whereArgs().isEmpty());
        for (String operator : List.of("gt", "gte", "lt", "lte", "prefix")) {
            assertInvalidFilter(operator + "(status,null)");
        }
    }
    @Test
    void hostileValuesStayBindArguments() {
        String hostile = "x' OR 1=1; DROP TABLE plugin_records; --";
        PluginQueryCompiler.Plan plan = compile("eq(status," + quote(hostile) + ")");
        assertEquals("doc->>'status' = ?", plan.whereSql());
        assertEquals(List.of(hostile), plan.whereArgs());
        assertNoSecondStatement(plan);
    }
    @Test
    void defaultSortIsIdAscending() {
        PluginQueryCompiler.Plan plan = compile(null);
        assertEquals("ORDER BY id ASC", plan.orderSql());
        assertEquals("id", plan.sort().field());
        assertFalse(plan.sort().descending());
        assertEquals("id", plan.sortKeySql());
    }
    @Test
    void declaredFieldSortAppendsIdTieBreaker() {
        PluginQueryCompiler.Plan plan = PluginQueryCompiler.compile(NOTES, null, "name desc", null,
                null);
        assertEquals("ORDER BY doc->>'name' DESC, id DESC", plan.orderSql());
        assertEquals("doc->>'name'", plan.sortKeySql());
        PluginQueryCompiler.Plan ascending =
                PluginQueryCompiler.compile(NOTES, null, "name", null, null);
        assertEquals("ORDER BY doc->>'name' ASC, id ASC", ascending.orderSql());
    }
    @Test
    void colonSortSpellingMatchesSpaceSpelling() {
        PluginQueryCompiler.Plan colon =
                PluginQueryCompiler.compile(NOTES, null, "name:desc", null, null);
        PluginQueryCompiler.Plan space =
                PluginQueryCompiler.compile(NOTES, null, "name desc", null, null);
        assertEquals(space.orderSql(), colon.orderSql());
        assertEquals("name:desc", colon.sort().wire());
        assertEquals(colon.orderSql(),
                PluginQueryCompiler.compile(NOTES, null, "name:DESC", null, null).orderSql());
    }
    @Test
    void undecodableSortsAreRefused() {
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, "name,status", null, null));
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, "name status", null, null));
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, "secret", null, null));
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, "name sideways", null,
                null));
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, "doc->>'name'", null,
                null));
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, "name:", null, null));
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, ":desc", null, null));
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, "name:desc:extra", null,
                null));
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, "secret:desc", null,
                null));
    }
    @Test
    void idIsSortableExplicitly() {
        PluginQueryCompiler.Plan plan = PluginQueryCompiler.compile(NOTES, null, "id desc", null,
                null);
        assertEquals("ORDER BY id DESC", plan.orderSql());
        assertTrue(plan.sort().descending());
    }
    @Test
    void limitIsBoundedAndDefaultsToTheCeiling() {
        assertEquals(PluginRecordsLimits.DEFAULT_PAGE_LIMIT, compile(null).limit());
        assertEquals(200, PluginRecordsLimits.MAX_PAGE_LIMIT);
        assertEquals(1, PluginQueryCompiler.compile(NOTES, null, null, 1, null).limit());
        assertEquals(200, PluginQueryCompiler.compile(NOTES, null, null, 200, null).limit());
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, null, 0, null));
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, null, 201, null));
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, null, null, -5, null));
    }
    @Test
    void compiledQueryIsOneDmlFragment() {
        PluginQueryCompiler.Plan plan = compile(
                "eq(status,\"live\") and in(name,[\"a\",\"b\"])");
        assertNoSecondStatement(plan);
        assertFalse(plan.whereSql().contains("--"));
        assertFalse(plan.whereSql().contains("/*"));
        assertFalse(plan.orderSql().contains("OFFSET"));
        assertFalse(plan.orderSql().contains(";"));
    }
    @Test
    void keysetAnchorIsARowComparison() {
        PluginQueryCompiler.Plan ascending = PluginQueryCompiler.compile(NOTES, null, "name",
                10, new PluginQueryCompiler.Anchor("m", "id-3"));
        assertTrue(ascending.whereSql().contains("(doc->>'name', id) > (?, ?)"));
        assertEquals(List.of("m", "id-3"), ascending.whereArgs());
        PluginQueryCompiler.Plan descending = PluginQueryCompiler.compile(NOTES, null, "name desc",
                10, new PluginQueryCompiler.Anchor("m", "id-3"));
        assertTrue(descending.whereSql().contains("(doc->>'name', id) < (?, ?)"));
        PluginQueryCompiler.Plan byId = PluginQueryCompiler.compile(NOTES, null, "id", 10,
                new PluginQueryCompiler.Anchor(null, "id-3"));
        assertTrue(byId.whereSql().contains("id > ?"));
        assertEquals(List.of("id-3"), byId.whereArgs());
    }
    private static PluginQueryCompiler.Plan compile(String filter) {
        return PluginQueryCompiler.compile(NOTES, filter, null, null, null);
    }
    private static String quote(String raw) {
        return "\"" + raw.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }
    private static void assertInvalidFilter(String filter) {
        assertInvalidFilter(() -> PluginQueryCompiler.compile(NOTES, filter, null, null, null));
    }
    private static void assertInvalidFilter(Executable call) {
        CpApiException e = assertThrows(CpApiException.class, call);
        assertEquals(HttpStatus.BAD_REQUEST, e.getStatus());
        assertEquals(PluginQueryCompiler.CODE_INVALID_FILTER, e.getCode());
    }
    private static void assertNoSecondStatement(PluginQueryCompiler.Plan plan) {
        String compiled = plan.whereSql() + " " + plan.orderSql();
        assertFalse(compiled.contains(";"));
        assertFalse(compiled.contains("--"));
        assertFalse(compiled.contains("/*"));
        for (String forbidden : List.of("SELECT", "JOIN", "UNION", "GROUP BY", "INTERSECT", "OFFSET")) {
            assertFalse(compiled.toUpperCase(java.util.Locale.ROOT).contains(forbidden), forbidden);
        }
    }
}
