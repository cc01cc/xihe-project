package com.cc01cc.p.xihe.cp.support;

import com.cc01cc.p.xihe.cp.integration.WorkspaceFixture;
import java.io.IOException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.CodeSource;
import java.util.stream.Stream;

public final class TestClasspathGuard {
    private static final Object LOCK = new Object();
    private static Fingerprint baseline;
    private static boolean reported;
    private TestClasspathGuard() {
    }
    public static void reportIfClasspathChanged() {
        synchronized (LOCK) {
            Fingerprint current = fingerprint();
            if (baseline == null) {
                baseline = current;
                return;
            }
            if (reported || current.equals(baseline) || baseline.equals(UNSTABLE)) {
                return;
            }
            reported = true;
            System.err.println(banner(baseline, current));
            System.out.println(banner(baseline, current));
        }
    }
    private static String banner(Fingerprint expected, Fingerprint current) {
        return """

                ================================================================================
                [cp-classpath-guard] target/test-classes was REWRITTEN while this JVM was running
                  at first context : %d files, %d bytes, newest %d
                  now              : %d files, %d bytes, newest %d
                ================================================================================
                A Maven build compiled this module into the same target/ directory while the suite
                was running (`mvn test` / `test-compile` deletes target/test-classes and refills it,
                which takes seconds). Because the JVM loads classes and scans components from that
                directory lazily, the damage looks like a test bug and moves around:

                  * component scan finds no test-source @Component  ->  "No qualifying bean of
                    type WorkspaceFixture" (every test of that class errors)
                  * not-yet-loaded class / inner class              ->  NoClassDefFoundError

                Failures from this point are measurement artifacts, not regressions. Rerun with one
                Maven build per output directory (separate worktree), or give each lane its own
                directory on the same checkout:
                  -Dxihe.target.dir=<abs-path>     (absolute, any volume; preferred)
                  -Dxihe.build.suffix=-b           (relative: target-b/)
                See packages/control-plane/AGENTS.md, L2 section.
                ================================================================================
                """.formatted(expected.files(), expected.bytes(), expected.newestMillis(),
                current.files(), current.bytes(), current.newestMillis());
    }
    private static Fingerprint fingerprint() {
        Path root = testClassesRoot();
        if (root == null || !Files.isDirectory(root)) {
            return UNSTABLE;
        }
        int files = 0;
        long bytes = 0L;
        long newest = 0L;
        try (Stream<Path> walk = Files.walk(root)) {
            for (Path path : walk.toList()) {
                if (!Files.isRegularFile(path)) {
                    continue;
                }
                files++;
                bytes += Files.size(path);
                newest = Math.max(newest, Files.getLastModifiedTime(path).toMillis());
            }
        } catch (IOException failure) {
            return UNSTABLE;
        }
        return new Fingerprint(files, bytes, newest);
    }
    private static Path testClassesRoot() {
        CodeSource source = WorkspaceFixture.class.getProtectionDomain().getCodeSource();
        if (source == null) {
            return null;
        }
        try {
            return Path.of(source.getLocation().toURI());
        } catch (URISyntaxException failure) {
            return null; // not a directory URL: nothing to watch
        }
    }
    private static final Fingerprint UNSTABLE = new Fingerprint(-1, -1L, -1L);
    private record Fingerprint(int files, long bytes, long newestMillis) {
    }
}
