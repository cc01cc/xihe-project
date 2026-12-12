package com.cc01cc.p.xihe.cp.policy;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PathKeyDriveRootCouplingTest {
    private static final String WS = "11111111-2222-3333-4444-555555555555";
    @Test
    void driveRootDerivesTheRealRelativePath() {
        assertEquals("fs:" + WS + "/ws/a.txt",
                FsResourceKeys.declarationKey(WS, "C:\\", "C:\\ws\\a.txt"));
        assertEquals("fs:" + WS + "/a.txt",
                FsResourceKeys.declarationKey(WS, "C:\\", "C:\\a.txt"));
        assertEquals("fs:" + WS + "/ws/one",
                FsResourceKeys.declarationKey(WS, "H:\\", "H:\\ws\\one"));
    }
    @Test
    void lexicalKeepsTheDriveRootInvariantUnchanged() {
        assertEquals("c:", PathKey.lexical("C:\\"));
        assertEquals("c:", PathKey.lexical("c:/"));
        assertEquals("h:", PathKey.lexical("H:\\"));
        for (String value : new String[] {"C:\\", "c:/", "H:\\", "C:\\ws", "/tmp/ws/", "ws/a"}) {
            String canonical = PathKey.lexical(value);
            assertTrue(canonical.equals("/") || !canonical.endsWith("/"),
                    "`" + value + "` must not gain a trailing separator: " + canonical);
        }
    }
    @Test
    void runtimeHostPathEmitsAnAbsoluteDriveRoot() {
        assertEquals("c:/", PathKey.runtimeHostPath(PathKey.lexical("C:\\")));
        assertEquals("h:/", PathKey.runtimeHostPath(PathKey.lexical("H:\\")));
        assertEquals("c:/ws", PathKey.runtimeHostPath("c:/ws"));
        assertEquals("/", PathKey.runtimeHostPath("/"));
        assertEquals("c:/windows/system32", PathKey.runtimeHostPath("c:/windows/system32"));
        assertEquals("ws/a", PathKey.runtimeHostPath("ws/a"));
        assertEquals(null, PathKey.runtimeHostPath(null));
        assertEquals("ab", PathKey.runtimeHostPath("ab"));
        assertEquals("1:", PathKey.runtimeHostPath("1:"));
    }
    @Test
    void nestedPathsKeepTheNoTrailingSeparatorInvariant() {
        for (String value : new String[] {"C:\\ws", "H:/ws/", "C:\\ws\\a\\"}) {
            String canonical = PathKey.lexical(value);
            assertTrue(canonical != null && !canonical.endsWith("/"),
                    "canonical form of `" + value + "` must not end in a separator: " + canonical);
            assertTrue(canonical.indexOf("//") < 0,
                    "canonical form of `" + value + "` must not contain //: " + canonical);
        }
    }
    @Test
    void distinctDirectoriesUnderADriveRootDoNotCollide() {
        String first = FsResourceKeys.declarationKey(WS, "C:\\", "C:\\ws\\a.txt");
        String second = FsResourceKeys.declarationKey(WS, "C:\\", "C:\\xs\\a.txt");
        assertNotEquals(first, second,
                "two different first-level directories must never share one grant key");
        assertNotEquals("fs:" + WS + "/s/a.txt", first,
                "the derivation must not skip into the first segment (root.length() + 1)");
    }
    @Test
    void driveRootContainmentIsIntact() {
        assertEquals("fs:" + WS, FsResourceKeys.declarationKey(WS, "C:\\", "C:\\"));
        assertTrue(PathKey.withinLexical("C:\\ws\\a.txt", "C:\\"));
        assertTrue(PathKey.withinLexical("C:\\", "C:\\"));
        assertEquals(null, FsResourceKeys.declarationKey(WS, "C:\\", "D:\\other\\a.txt"));
    }
    @Test
    void crossAtomFamilyShapeMatrix() {
        assertEquals("c:/windows/system32", PathKey.lexical("C:\\Windows\\System32"));
        assertEquals("h:/ws/one", PathKey.lexical("H:\\ws\\one"));
        assertEquals("/", PathKey.lexical("/"));
        assertEquals("ws/a", PathKey.lexical("WS/A/"));
        assertEquals("credential:abc", PathKey.lexical("credential:abc/"));
        assertEquals("skill:5f2f6a1b", PathKey.lexical("SKILL:5F2F6A1B"));
        assertEquals("fs:6f1a/ws/a", PathKey.lexical("fs:6f1a/ws/a"));
        assertEquals("c:/ws/*", PathKey.lexicalPattern("C:\\ws\\*"));
        assertEquals("h:/ws/*", PathKey.lexicalPattern("H:\\ws\\*"));
        assertEquals("ws/**/a.ts", PathKey.lexicalPattern("ws/**/a.ts"));
        assertEquals("*", PathKey.lexicalPattern("*"));
        assertNull(PathKey.lexical("C:/ws/../secrets"));
        assertNull(PathKey.lexical("C:/ws/./a"));
        assertNull(PathKey.lexical("\\\\server\\share\\a"));
        assertNull(PathKey.lexical("\\\\?\\C:\\ws"));
        assertNull(PathKey.lexical("\\\\.\\pipe\\x"));
        assertNull(PathKey.lexical("credential:abc/../b"));
        assertNull(PathKey.lexicalPattern("\\\\?\\C:\\ws\\*"));
    }
    @Test
    void pathAndPatternBranchesAgreeWherePathOfAcceptsTheValue() {
        for (String value : new String[] {"ws/a", "WS/A/", "ws\\a\\", "H:/ws/a", "notes/today.md",
                "C:\\ws", "C:\\Windows\\System32"}) {
            assertEquals(PathKey.lexical(value), PathKey.lexicalPattern(value),
                    "both branches must agree on `" + value + "`");
        }
    }
}
