package com.cc01cc.p.xihe.cp.policy;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1164: the drive-root defect and the coupling that blocks the obvious fix.
 *
 * <p><b>Defect (open, product-level):</b> {@link PathKey#lexical(String)} collapses {@code C:\}
 * to {@code c:}. The Runtime rejects that form — {@code PathBuf::from("c:").is_absolute()} is false
 * on Windows — with {@code 400 INVALID_REQUEST "hostPath must be an absolute path"}, and CP maps
 * it to {@code 502 RUNTIME_UNAVAILABLE}. Evidence and the full matrix:
 * {@code internal/A03-xihe/evidence/2026-11-26-cp-pathkey-drive-root/}.</p>
 *
 * <p><b>Why {@code lexical()} cannot be changed in isolation:</b> the canonical form carries an
 * implicit invariant — <i>it never ends in a separator</i> — and four call sites derive relative
 * paths from it with {@code candidate.substring(root.length() + 1)}
 * ({@link FsResourceKeys#declarationKey}, {@code WorkspaceController.workspaceRelativeRootPath},
 * {@code WorkspaceService.auditRootPath}, {@code LegacySliceBoundary}). Changing a drive root to
 * {@code c:/} makes that {@code + 1} eat the first character of the first real segment, so
 * {@code C:\ws\a.txt} and {@code C:\xs\a.txt} both derive {@code fs:<ws>/s/a.txt} — two different
 * directories colliding into one authorization key. The tests below pin the <b>contract the
 * callers depend on</b> (correct, distinct relative derivation) rather than the current canonical
 * spelling, so they stay green under the correct fix and go red under the partial one.</p>
 */
class PathKeyDriveRootCouplingTest {

    private static final String WS = "11111111-2222-3333-4444-555555555555";

    /**
     * The contract, stated without hard-coding either spelling: whatever the canonical form of a
     * drive root is, the declaration key of a file under it must name the real relative path.
     */
    @Test
    void driveRootDerivesTheRealRelativePath() {
        assertEquals("fs:" + WS + "/ws/a.txt",
                FsResourceKeys.declarationKey(WS, "C:\\", "C:\\ws\\a.txt"));
        assertEquals("fs:" + WS + "/a.txt",
                FsResourceKeys.declarationKey(WS, "C:\\", "C:\\a.txt"));
        assertEquals("fs:" + WS + "/zeogit/one",
                FsResourceKeys.declarationKey(WS, "H:\\", "H:\\zeogit\\one"));
    }

    /**
     * task-1164 requirement 3: the fix is an OUTBOUND adapter, so the invariant itself must not
     * move. If {@code lexical()} starts emitting a trailing separator for drive roots, the four
     * {@code substring(root.length() + 1)} derivations above shift by one character and the
     * authorization keys collide — this test is what catches that.
     */
    @Test
    void lexicalKeepsTheDriveRootInvariantUnchanged() {
        assertEquals("c:", PathKey.lexical("C:\\"));
        assertEquals("c:", PathKey.lexical("c:/"));
        assertEquals("h:", PathKey.lexical("H:\\"));
        // the whole canonical surface still never ends in a separator, except the POSIX root
        for (String value : new String[] {"C:\\", "c:/", "H:\\", "C:\\ws", "/tmp/ws/", "ws/a"}) {
            String canonical = PathKey.lexical(value);
            assertTrue(canonical.equals("/") || !canonical.endsWith("/"),
                    "`" + value + "` must not gain a trailing separator: " + canonical);
        }
    }

    /** The outbound adapter restores the separator the Runtime's path grammar requires. */
    @Test
    void runtimeHostPathEmitsAnAbsoluteDriveRoot() {
        assertEquals("c:/", PathKey.runtimeHostPath(PathKey.lexical("C:\\")));
        assertEquals("h:/", PathKey.runtimeHostPath(PathKey.lexical("H:\\")));
        // everything else is passed through untouched
        assertEquals("c:/ws", PathKey.runtimeHostPath("c:/ws"));
        assertEquals("/", PathKey.runtimeHostPath("/"));
        assertEquals("c:/windows/system32", PathKey.runtimeHostPath("c:/windows/system32"));
        assertEquals("ws/a", PathKey.runtimeHostPath("ws/a"));
        assertEquals(null, PathKey.runtimeHostPath(null));
        // a bare 2-char non-drive value must not be rewritten
        assertEquals("ab", PathKey.runtimeHostPath("ab"));
        assertEquals("1:", PathKey.runtimeHostPath("1:"));
    }

    /** Non-root paths are unaffected by the drive-root rule and must stay as they are. */
    @Test
    void nestedPathsKeepTheNoTrailingSeparatorInvariant() {
        for (String value : new String[] {"C:\\zeogit", "H:/zeogit/", "C:\\ws\\a\\"}) {
            String canonical = PathKey.lexical(value);
            assertTrue(canonical != null && !canonical.endsWith("/"),
                    "canonical form of `" + value + "` must not end in a separator: " + canonical);
            assertTrue(canonical.indexOf("//") < 0,
                    "canonical form of `" + value + "` must not contain //: " + canonical);
        }
    }

    /**
     * The security-critical half: two directories under a drive root must never share one grant
     * key. This is the exact regression a drive root ending in a separator introduces unless the
     * four derivation sites are changed together — the substring then starts inside the first
     * segment ({@code ws/a.txt} and {@code xs/a.txt} both reduce to {@code s/a.txt}).
     */
    @Test
    void distinctDirectoriesUnderADriveRootDoNotCollide() {
        String first = FsResourceKeys.declarationKey(WS, "C:\\", "C:\\ws\\a.txt");
        String second = FsResourceKeys.declarationKey(WS, "C:\\", "C:\\xs\\a.txt");
        assertNotEquals(first, second,
                "two different first-level directories must never share one grant key");
        assertNotEquals("fs:" + WS + "/s/a.txt", first,
                "the derivation must not skip into the first segment (root.length() + 1)");
    }

    /** The root itself is the bare key, and containment still holds for a drive root. */
    @Test
    void driveRootContainmentIsIntact() {
        assertEquals("fs:" + WS, FsResourceKeys.declarationKey(WS, "C:\\", "C:\\"));
        assertTrue(PathKey.withinLexical("C:\\ws\\a.txt", "C:\\"));
        assertTrue(PathKey.withinLexical("C:\\", "C:\\"));
        assertEquals(null, FsResourceKeys.declarationKey(WS, "C:\\", "D:\\other\\a.txt"));
    }

    /**
     * D-1556 cross-atom-family shape matrix, current behaviour. A normaliser change must keep
     * every one of these rows, not only the path family.
     */
    @Test
    void crossAtomFamilyShapeMatrix() {
        // path family
        assertEquals("c:/windows/system32", PathKey.lexical("C:\\Windows\\System32"));
        assertEquals("h:/zeogit", PathKey.lexical("H:\\zeogit"));
        assertEquals("/", PathKey.lexical("/"));
        assertEquals("ws/a", PathKey.lexical("WS/A/"));
        // scheme:value family (must NOT be treated as a path)
        assertEquals("credential:abc", PathKey.lexical("credential:abc/"));
        assertEquals("skill:5f2f6a1b", PathKey.lexical("SKILL:5F2F6A1B"));
        assertEquals("fs:6f1a/ws/a", PathKey.lexical("fs:6f1a/ws/a"));
        // glob family — lexicalPattern only, Path.of would reject `*` on Windows
        assertEquals("c:/ws/*", PathKey.lexicalPattern("C:\\ws\\*"));
        assertEquals("h:/zeogit/*", PathKey.lexicalPattern("H:\\zeogit\\*"));
        assertEquals("ws/**/a.ts", PathKey.lexicalPattern("ws/**/a.ts"));
        // wildcard family
        assertEquals("*", PathKey.lexicalPattern("*"));
        // fail-closed family: dot segments, UNC, extended-length
        assertNull(PathKey.lexical("C:/ws/../secrets"));
        assertNull(PathKey.lexical("C:/ws/./a"));
        assertNull(PathKey.lexical("\\\\server\\share\\a"));
        assertNull(PathKey.lexical("\\\\?\\C:\\ws"));
        assertNull(PathKey.lexical("\\\\.\\pipe\\x"));
        assertNull(PathKey.lexical("credential:abc/../b"));
        assertNull(PathKey.lexicalPattern("\\\\?\\C:\\ws\\*"));
    }

    /** The two branches must keep agreeing wherever {@code Path.of} accepts the value. */
    @Test
    void pathAndPatternBranchesAgreeWherePathOfAcceptsTheValue() {
        for (String value : new String[] {"ws/a", "WS/A/", "ws\\a\\", "H:/ws/a", "notes/today.md",
                "C:\\zeogit", "C:\\Windows\\System32"}) {
            assertEquals(PathKey.lexical(value), PathKey.lexicalPattern(value),
                    "both branches must agree on `" + value + "`");
        }
    }
}
