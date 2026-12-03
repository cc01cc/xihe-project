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

    private static Path envPath(String name) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? null : Path.of(value);
    }
}
