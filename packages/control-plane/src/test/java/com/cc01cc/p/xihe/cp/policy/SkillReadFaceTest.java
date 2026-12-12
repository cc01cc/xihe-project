package com.cc01cc.p.xihe.cp.policy;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SkillReadFaceTest {
    private static final int BUILTIN_ACTION_CLASS_COUNT = 64;
    @Test
    void skillReadResolvesToTheExistingReadFace() {
        ToolFaceRegistry registry = new ToolFaceRegistry();
        assertTrue(registry.known("skill_read"), "the tool must be classified, not UNCLASSIFIED/OPAQUE");
        ToolFaceRegistry.Face face = registry.faceOf("skill_read");
        assertEquals(ToolFaceRegistry.ACTION_READ, face.actionClass());
        assertEquals(ToolShape.STRUCTURED, face.shape());
    }
    @Test
    void builtinAtomCountIsUnchanged() {
        assertEquals(BUILTIN_ACTION_CLASS_COUNT, ToolFaceRegistry.builtinActionClasses().size(),
                "skill_read must live inside `read`, not add an atom");
        assertFalse(ToolFaceRegistry.builtinActionClasses().contains("skill_read"),
                "a tool name is not an action class");
    }
    @Test
    void skillResourceSpellingMirrorsTheCredentialNamespace() {
        assertEquals("skill:", ToolFaceRegistry.SKILL_RESOURCE_PREFIX);
    }
}
