package com.cc01cc.p.xihe.cp.policy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class ResourceCoverageParityTest {
    private static final String ID = "11111111-1111-4111-8111-111111111111";
    private static final String OTHER = "22222222-2222-4222-8222-222222222222";
    private static final List<String> CEILINGS = List.of(
            "*", "skill:" + ID, "skill:*", "workspace:" + ID, "workspace:*",
            "credential:" + ID, "credential:*", "notes/today.md", "src/*.ts", "src/**");
    private static final List<String> CANDIDATES = List.of(
            "skill:" + ID, "skill:" + OTHER, "workspace:" + ID,
            "credential:" + ID, "credential:" + OTHER, "notes/today.md",
            "src/a.ts", "src/nested/a.ts");
    private static final List<String> NON_CREDENTIAL_ACTIONS =
            List.of("read", "write", "skill_read", "exec");
    @Test
    void bothMatchersAgreeForEveryNonCredentialFamilyShape() {
        List<String> divergences = new ArrayList<>();
        for (String action : NON_CREDENTIAL_ACTIONS) {
            for (String ceiling : CEILINGS) {
                for (String candidate : CANDIDATES) {
                    boolean derivation = ToolFaceRegistry.resourceCovers(action, ceiling, candidate);
                    boolean runtime = LayeredPolicyResolver.matches(ceiling, candidate, ToolShape.STRUCTURED);
                    if (derivation != runtime) {
                        divergences.add("action=" + action + " ceiling=" + ceiling + " candidate=" + candidate
                                + " derivation=" + derivation + " runtime=" + runtime);
                    }
                }
            }
        }
        assertEquals(List.of(), divergences, "the derivation face and the runtime evaluator must agree (D-1561)");
    }
    @Test
    void aKindWildcardCeilingCoversAConcreteSchemeValue() {
        assertTrue(ToolFaceRegistry.resourceCovers("read", "skill:*", "skill:" + ID),
                "a skill:* ceiling must cover a concrete skill id on the derivation face too");
        assertTrue(ToolFaceRegistry.resourceCovers("skill_read", "skill:*", "skill:" + ID));
        assertFalse(ToolFaceRegistry.resourceCovers("read", "skill:" + ID, "skill:" + OTHER),
                "an exact ceiling still covers only its own id");
    }
    @Test
    void theCredentialFamilyKeepsItsOwnStricterRule() {
        assertTrue(ToolFaceRegistry.resourceCovers("credential_use", "credential:*", "credential:" + ID));
        assertTrue(ToolFaceRegistry.resourceCovers("credential_use", "credential:" + ID, "credential:" + ID));
        assertFalse(ToolFaceRegistry.resourceCovers("credential_use", "credential:" + OTHER, "credential:" + ID),
                "an exact ceiling covers only its own id");
        assertTrue(ToolFaceRegistry.resourceCovers("credential_use", "credential:*", "credential:ab*"),
                "the wide credential ceiling covers every credential-prefixed candidate");
        assertFalse(ToolFaceRegistry.resourceCovers("credential_use", "credential:ab*", "credential:abc"),
                "the credential namespace never admits a partial glob as a ceiling");
        assertTrue(LayeredPolicyResolver.matches("credential:ab*", "credential:abc", ToolShape.STRUCTURED),
                "pin: the shared matcher WOULD glob it — the credential family is deliberately stricter");
    }
}
