package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import java.util.List;
import java.util.Set;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextPolicyValidatorTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    @Test
    void keepsTheFrozenV1DocumentAndTreatsNullAsClear() throws Exception {
        JsonNode document = json("""
                {"memory":{"enabled":true,"writeMode":"tool","passive":"judge","types":["profile","fact"]}}
                """);
        assertEquals(document, ContextPolicyValidator.validate(document),
                "the frozen document (incl. M1-6 passive) must validate unchanged");
        assertNull(ContextPolicyValidator.validate(null),
                "null means 'clear the column', not 'invalid'");
        assertNull(ContextPolicyValidator.validate(json("null")),
                "an explicit JSON null behaves like an absent document");
    }
    @Test
    void acceptsPartialDocumentsAndAnEmptyDocument() throws Exception {
        for (String accepted : List.of(
                "{}",
                "{\"memory\":{}}",
                "{\"memory\":{\"enabled\":false}}",
                "{\"memory\":{\"enabled\":true}}",
                "{\"memory\":{\"writeMode\":\"off\"}}",
                "{\"memory\":{\"passive\":\"off\"}}",
                "{\"memory\":{\"passive\":\"summary\"}}",
                "{\"memory\":{\"passive\":\"judge\"}}",
                "{\"memory\":{\"enabled\":true,\"passive\":\"summary\",\"types\":[\"fact\"]}}",
                "{\"memory\":{\"types\":[]}}")) {
            JsonNode document = json(accepted);
            assertEquals(document, ContextPolicyValidator.validate(document),
                    "must accept the partial document " + accepted);
        }
    }
    @Test
    void acceptsTheTwoDerivedRunToolSurfaces() throws Exception {
        for (String accepted : List.of(
                "{\"derivedRunToolMode\":\"none\"}",
                "{\"derivedRunToolMode\":\"workspace\"}",
                "{\"derivedRunToolMode\":\" workspace \"}",
                "{\"memory\":{\"enabled\":true},\"derivedRunToolMode\":\"workspace\"}",
                "{}")) {
            JsonNode document = json(accepted);
            assertEquals(document, ContextPolicyValidator.validate(document),
                    "must accept the derived-run document " + accepted);
        }
    }
    @Test
    void rejectsADerivedRunToolSurfaceOutsideTheResolverEnumeration() {
        assertInvalid("{\"derivedRunToolMode\":\"full\"}",
                "contextPolicy.derivedRunToolMode must be \"none\" or \"workspace\"");
        assertInvalid("{\"derivedRunToolMode\":\"workspace, none\"}",
                "contextPolicy.derivedRunToolMode must be \"none\" or \"workspace\"");
        assertInvalid("{\"derivedRunToolMode\":\"\"}",
                "contextPolicy.derivedRunToolMode must be \"none\" or \"workspace\"");
    }
    @Test
    void rejectsANonTextualDerivedRunToolSurface() {
        assertInvalid("{\"derivedRunToolMode\":true}",
                "contextPolicy.derivedRunToolMode must be \"none\" or \"workspace\"");
        assertInvalid("{\"derivedRunToolMode\":1}",
                "contextPolicy.derivedRunToolMode must be \"none\" or \"workspace\"");
    }
    @Test
    void theResolverReadsExactlyTheKeyAndValuesThisGateAccepts() {
        assertEquals("derivedRunToolMode", ContextPolicyValidator.DERIVED_RUN_TOOL_MODE_KEY);
        assertEquals(Set.of("none", "workspace"), ContextPolicyValidator.DERIVED_RUN_TOOL_MODES);
        assertEquals(ContextPolicyValidator.DERIVED_RUN_TOOL_MODE_KEY,
                com.cc01cc.p.xihe.cp.chat.service.DerivedRunToolSurfaceResolver.CONTEXT_POLICY_KEY,
                "the resolver key must be the gate key, not a second literal");
    }
    @Test
    void rejectsUnknownKeysAtBothLevels() {
        assertInvalid("{\"unknown\":1}", "unknown key(s): unknown");
        assertInvalid("{\"memory\":{\"unknown\":true}}", "unknown key(s): unknown");
    }
    @Test
    void rejectsANonObjectMemorySection() {
        assertInvalid("{\"memory\":\"nope\"}", "contextPolicy.memory must be an object");
    }
    @Test
    void rejectsANonBooleanEnabled() {
        assertInvalid("{\"memory\":{\"enabled\":\"yes\"}}", "enabled must be a boolean");
    }
    @Test
    void refusesTheReservedJudgeWriteModeWithTheRoadmapDetail() {
        CpApiException error = invalid("{\"memory\":{\"writeMode\":\"judge\"}}");
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatus());
        assertEquals("INVALID_REQUEST", error.getCode());
        assertTrue(error.getMessage().contains("writeMode judge is not implemented in v1 (planned for M2)"),
                "the v1-reserved value must carry the roadmap detail: " + error.getMessage());
    }
    @Test
    void rejectsAnyWriteModeOutsideOffAndTool() {
        assertInvalid("{\"memory\":{\"writeMode\":\"auto\"}}", "writeMode must be \"off\" or \"tool\"");
        assertInvalid("{\"memory\":{\"writeMode\":42}}", "writeMode must be \"off\" or \"tool\"");
    }
    @Test
    void rejectsAnyPassiveModeOutsideOffSummaryJudge() {
        assertInvalid("{\"memory\":{\"passive\":\"auto\"}}",
                "passive must be \"off\", \"summary\" or \"judge\"");
        assertInvalid("{\"memory\":{\"passive\":\"always\"}}",
                "passive must be \"off\", \"summary\" or \"judge\"");
        assertInvalid("{\"memory\":{\"passive\":true}}",
                "passive must be \"off\", \"summary\" or \"judge\"");
    }
    @Test
    void rejectsANonArrayTypesField() {
        assertInvalid("{\"memory\":{\"types\":\"profile\"}}", "types must be an array");
    }
    @Test
    void rejectsTypesOutsideTheFrozenVocabulary() {
        assertInvalid("{\"memory\":{\"types\":[\"secret\"]}}", "may only contain \"profile\" and \"fact\"");
        assertInvalid("{\"memory\":{\"types\":[\"profile\",1]}}", "may only contain \"profile\" and \"fact\"");
    }
    @Test
    void rejectsANonObjectRoot() {
        assertInvalid("[]", "contextPolicy must be an object");
        assertInvalid("\"memory\"", "contextPolicy must be an object");
    }
    private static JsonNode json(String raw) {
        try {
            return MAPPER.readTree(raw);
        } catch (Exception e) {
            throw new IllegalStateException("fixture JSON is invalid: " + raw, e);
        }
    }
    private static CpApiException invalid(String raw) {
        return assertThrows(CpApiException.class, () -> ContextPolicyValidator.validate(json(raw)),
                "must reject " + raw);
    }
    private static void assertInvalid(String raw, String expectedDetailFragment) {
        CpApiException error = invalid(raw);
        assertEquals(HttpStatus.BAD_REQUEST, error.getStatus(), raw);
        assertEquals("INVALID_REQUEST", error.getCode(), raw);
        assertTrue(error.getMessage().contains(expectedDetailFragment),
                raw + " → expected detail containing '" + expectedDetailFragment
                        + "' but was: " + error.getMessage());
    }
}
