package com.cc01cc.p.xihe.cp.workspace.service;


import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * task-1167: the two residuals task-1164 left in {@code absoluteRootPath} — both are pure string
 * arithmetic, so they are pinned here without starting Spring or touching the filesystem.
 *
 * <p>The defect is not "the output looks odd". A drive-relative value ({@code "c:sub\dir"}) is
 * resolved by Windows against <b>that drive's current directory</b>, i.e. the process cwd, so the
 * Runtime silently reads a different tree instead of reporting an error. That is why the assertions
 * below check {@link Path#isAbsolute()} — the property the Runtime's {@code is_absolute()} gate
 * actually reads — and not just the spelling.</p>
 */
class WorkspaceAbsoluteRootPathTest {

    /**
     * Residual 1: a declared root that IS a drive root left as {@code "d:"}, which fails
     * {@code Path::is_absolute()} on the Runtime side ⇒ registration answered 400.
     */
    @Test
    void driveRootDeclaredRootLeavesAsAnAbsoluteDriveRoot() {
        String outbound = WorkspaceService.absoluteRootPath("c:", "d:");
        assertEquals("d:/", outbound);
        assertTrue(Path.of(outbound).isAbsolute(),
                "the Runtime rejects a bare drive letter (Path::is_absolute() is false): " + outbound);
    }

    /**
     * Residual 2: {@code Path.of("c:").resolve("sub\dir")} is {@code "c:sub\dir"} — drive-relative,
     * cwd-dependent — instead of the real child of {@code C:\}.
     */
    @Test
    void relativeDeclaredRootUnderADriveRootResolvesAgainstTheDriveRoot() {
        String outbound = WorkspaceService.absoluteRootPath("c:", "sub\\dir");
        assertEquals("c:/sub/dir", outbound);
        assertTrue(Path.of(outbound).isAbsolute(),
                "a drive-relative result is resolved against the process cwd, not the declared root: "
                        + outbound);
    }

    /** The same shape one level down: the cwd-dependence is what makes this silent, not cosmetic. */
    @Test
    void resolvedValueIsNeverDriveRelative() {
        for (String relative : new String[] {"sub", "sub\\dir", "sub/dir/deeper"}) {
            String outbound = WorkspaceService.absoluteRootPath("c:", relative);
            assertTrue(Path.of(outbound).isAbsolute(), outbound + " must be absolute");
            assertEquals("c:/", outbound.substring(0, 3), "must hang off the drive root: " + outbound);
        }
    }

    /**
     * Control (requirement 3): a non-drive-root workspace must come out in exactly the shape it
     * already had — placed under a NON-root primary, the relative branch keeps the native
     * {@code \} separator it has always produced, so this card changes nothing for real workspaces.
     *
     * <p>The expectation is computed with the pre-fix formula rather than written as a literal,
     * because Windows' {@link Path} rewrites the drive-letter case ({@code h:} → {@code H:}). Pinning
     * the literal would assert a spelling this card never touched.</p>
     */
    @Test
    void nonDriveRootWorkspaceKeepsItsResolvedShape() {
        for (String[] pair : new String[][] {
                {"c:/ws/one", "vendor\\lib"}, {"C:\\ws\\one", "vendor\\lib"}, {"c:/ws/one", "D:\\data"}}) {
            assertEquals(preFixResult(pair[0], pair[1]), WorkspaceService.absoluteRootPath(pair[0], pair[1]),
                    "non-drive-root resolution must be byte-identical to the pre-fix result for "
                            + pair[0] + " + " + pair[1]);
        }
    }

    /** The implementation as it stood before this card, kept as the "unchanged" oracle. */
    private static String preFixResult(String primaryPath, String rootPath) {
        java.nio.file.Path candidate = java.nio.file.Path.of(rootPath);
        if (candidate.isAbsolute()) {
            return candidate.normalize().toString();
        }
        return java.nio.file.Path.of(primaryPath).resolve(candidate).normalize().toString();
    }

    /** A declared root that IS a drive root gains the separator the Runtime's grammar requires. */
    @Test
    void absoluteDriveRootGainsItsSeparatorWhateverThePrimaryIs() {
        assertEquals("c:/", WorkspaceService.absoluteRootPath("c:", "C:\\"));
        assertEquals("d:/", WorkspaceService.absoluteRootPath("c:/ws/one", "d:"));
        assertEquals("d:/", WorkspaceService.absoluteRootPath("c:/ws/one", "D:\\"));
    }

    /** Fail-closed on the inputs the callers already guard against. */
    @Test
    void blankOrMissingInputsYieldNull() {
        assertNull(WorkspaceService.absoluteRootPath("c:", null));
        assertNull(WorkspaceService.absoluteRootPath("c:", "   "));
        assertNull(WorkspaceService.absoluteRootPath(null, "sub\\dir"));
        assertNull(WorkspaceService.absoluteRootPath("  ", "sub\\dir"));
    }

    /**
     * The spec route had its own copy of this function; it must now name the SAME directory as the
     * registration route, otherwise the two routes hand the Runtime different roots for one
     * workspace.
     *
     * <p>They agree on the <b>path</b>, not on the bytes: the spec route returns {@link
     * com.cc01cc.p.xihe.cp.policy.PathKey#lexical} form on purpose (task-517 — it must match the
     * stored root[0] shape), while the registration route returns the Runtime's outbound form.
     * That difference predates this card and is not what this card changes.</p>
     */
    @Test
    void specRouteNamesTheSameDirectoryAsTheRegistrationRoute() {
        for (String[] pair : new String[][] {
                {"c:", "d:"}, {"c:", "sub\\dir"}, {"c:/ws/one", "vendor\\lib"},
                {"c:/ws/one", "D:\\data"}, {"c:", "C:\\"}}) {
            String registration = WorkspaceService.absoluteRootPath(pair[0], pair[1]);
            String spec = WorkspaceExecutionSpecService.absoluteRootPath(pair[0], pair[1]);
            assertEquals(comparable(registration), comparable(spec),
                    "both routes must name the same directory for primary=" + pair[0]
                            + " root=" + pair[1] + " (registration=" + registration + ", spec=" + spec + ")");
            assertTrue(Path.of(spec).isAbsolute(), "spec route must also be absolute: " + spec);
        }
    }

    /** Directory identity across the two spellings ({@code \} vs {@code /}, letter case). */
    private static String comparable(String value) {
        return value.replace('\\', '/').replaceAll("/+", "/").toLowerCase(java.util.Locale.ROOT);
    }
}
