package com.cc01cc.p.xihe.cp.workspace.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

class WorkspaceAbsoluteRootPathTest {
    @Test
    void driveRootDeclaredRootLeavesAsAnAbsoluteDriveRoot() {
        String outbound = WorkspaceService.absoluteRootPath("c:", "d:");
        assertEquals("d:/", outbound);
        assertTrue(Path.of(outbound).isAbsolute(),
                "the Runtime rejects a bare drive letter (Path::is_absolute() is false): " + outbound);
    }
    @Test
    void relativeDeclaredRootUnderADriveRootResolvesAgainstTheDriveRoot() {
        String outbound = WorkspaceService.absoluteRootPath("c:", "sub\\dir");
        assertEquals("c:/sub/dir", outbound);
        assertTrue(Path.of(outbound).isAbsolute(),
                "a drive-relative result is resolved against the process cwd, not the declared root: "
                        + outbound);
    }
    @Test
    void resolvedValueIsNeverDriveRelative() {
        for (String relative : new String[] {"sub", "sub\\dir", "sub/dir/deeper"}) {
            String outbound = WorkspaceService.absoluteRootPath("c:", relative);
            assertTrue(Path.of(outbound).isAbsolute(), outbound + " must be absolute");
            assertEquals("c:/", outbound.substring(0, 3), "must hang off the drive root: " + outbound);
        }
    }
    @Test
    void nonDriveRootWorkspaceKeepsItsResolvedShape() {
        for (String[] pair : new String[][] {
                {"c:/ws/one", "vendor\\lib"}, {"C:\\ws\\one", "vendor\\lib"}, {"c:/ws/one", "D:\\data"}}) {
            assertEquals(preFixResult(pair[0], pair[1]), WorkspaceService.absoluteRootPath(pair[0], pair[1]),
                    "non-drive-root resolution must be byte-identical to the pre-fix result for "
                            + pair[0] + " + " + pair[1]);
        }
    }
    private static String preFixResult(String primaryPath, String rootPath) {
        java.nio.file.Path candidate = java.nio.file.Path.of(rootPath);
        if (candidate.isAbsolute()) {
            return candidate.normalize().toString();
        }
        return java.nio.file.Path.of(primaryPath).resolve(candidate).normalize().toString();
    }
    @Test
    void absoluteDriveRootGainsItsSeparatorWhateverThePrimaryIs() {
        assertEquals("c:/", WorkspaceService.absoluteRootPath("c:", "C:\\"));
        assertEquals("d:/", WorkspaceService.absoluteRootPath("c:/ws/one", "d:"));
        assertEquals("d:/", WorkspaceService.absoluteRootPath("c:/ws/one", "D:\\"));
    }
    @Test
    void blankOrMissingInputsYieldNull() {
        assertNull(WorkspaceService.absoluteRootPath("c:", null));
        assertNull(WorkspaceService.absoluteRootPath("c:", "   "));
        assertNull(WorkspaceService.absoluteRootPath(null, "sub\\dir"));
        assertNull(WorkspaceService.absoluteRootPath("  ", "sub\\dir"));
    }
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
    private static String comparable(String value) {
        return value.replace('\\', '/').replaceAll("/+", "/").toLowerCase(java.util.Locale.ROOT);
    }
}
