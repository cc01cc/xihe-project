package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Opt-in probe against real local Codex/Pi data roots; never reads credentials. */
class RealHarnessSourceProbeTest {

    @Test
    void probesARealCodexRootWhenConfigured() throws Exception {
        Path root = envPath("XH_HARNESS_REAL_CODEX_ROOT");
        Assumptions.assumeTrue(root != null && Files.isDirectory(root.resolve("sessions")),
                "XH_HARNESS_REAL_CODEX_ROOT is not configured");
        CodexHarnessSourceAdapter adapter = new CodexHarnessSourceAdapter(root);

        var sessions = adapter.listSessions();

        assertFalse(sessions.isEmpty());
        var first = sessions.getFirst();
        assertFalse(first.sourceSessionId().isBlank());
        assertTrue(adapter.preview(first.sourceSessionId()).eventCount() >= 0);
    }

    @Test
    void probesARealPiRootWhenConfigured() throws Exception {
        Path root = envPath("XH_HARNESS_REAL_PI_ROOT");
        Assumptions.assumeTrue(root != null && Files.isDirectory(root.resolve("sessions")),
                "XH_HARNESS_REAL_PI_ROOT is not configured");
        PiHarnessSourceAdapter adapter = new PiHarnessSourceAdapter(root);

        var sessions = adapter.listSessions();

        assertFalse(sessions.isEmpty());
        assertFalse(sessions.getFirst().sourceSessionId().isBlank());
    }

    @Test
    void probesARealKiloRootWhenConfigured() throws Exception {
        Path db = database("XH_HARNESS_REAL_KILO_ROOT", "kilo.db");
        Assumptions.assumeTrue(db != null, "XH_HARNESS_REAL_KILO_ROOT is not configured");
        KiloHarnessSourceAdapter adapter = new KiloHarnessSourceAdapter(db);

        var sessions = adapter.listSessions();

        assertFalse(sessions.isEmpty());
        assertTrue(adapter.preview(sessions.getFirst().sourceSessionId())
                .eventCount() >= 0);
    }

    @Test
    void probesARealMiMoRootWhenConfigured() throws Exception {
        Path db = database("XH_HARNESS_REAL_MIMO_ROOT", "mimocode.db");
        Assumptions.assumeTrue(db != null, "XH_HARNESS_REAL_MIMO_ROOT is not configured");
        MiMoHarnessSourceAdapter adapter = new MiMoHarnessSourceAdapter(db);

        var sessions = adapter.listSessions();

        assertFalse(sessions.isEmpty());
    }

    @Test
    void probesARealOpenCodeRootWhenConfigured() throws Exception {
        Path db = database("XH_HARNESS_REAL_OPENCODE_ROOT", "opencode.db");
        Assumptions.assumeTrue(db != null,
                "XH_HARNESS_REAL_OPENCODE_ROOT is not configured");
        OpenCodeHarnessSourceAdapter adapter = new OpenCodeHarnessSourceAdapter(db);

        var sessions = adapter.listSessions();

        assertFalse(sessions.isEmpty());
    }

    @Test
    void probesARealDshRootWhenConfigured() throws Exception {
        Path root = envPath("XH_HARNESS_REAL_DSH_ROOT");
        Assumptions.assumeTrue(root != null && Files.isDirectory(root.resolve("sessions")),
                "XH_HARNESS_REAL_DSH_ROOT is not configured");
        DshHarnessSourceAdapter adapter = new DshHarnessSourceAdapter(root);

        var sessions = adapter.listSessions();

        assertFalse(sessions.isEmpty());
        assertFalse(sessions.getFirst().sourceSessionId().isBlank());
    }

    private static Path database(String name, String filename) {
        Path root = envPath(name);
        if (root == null) {
            return null;
        }
        Path direct = Files.isDirectory(root) ? root.resolve(filename) : root;
        return Files.isRegularFile(direct) ? direct : null;
    }

    private static Path envPath(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? null : Path.of(value);
    }
}
