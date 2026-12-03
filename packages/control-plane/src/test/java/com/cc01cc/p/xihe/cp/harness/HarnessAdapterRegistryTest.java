package com.cc01cc.p.xihe.cp.harness;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HarnessAdapterRegistryTest {

    @TempDir
    Path temp;

    @Test
    void exposesTwoAvailableKindsAndExplicitSkipReasonsForTheRest() throws Exception {
        Files.createDirectories(temp.resolve("codex/sessions"));
        Files.createDirectories(temp.resolve("pi/sessions"));
        HarnessAdapterRegistry registry = new HarnessAdapterRegistry(List.of(
                new CodexHarnessSourceAdapter(temp.resolve("codex")),
                new PiHarnessSourceAdapter(temp.resolve("pi"))));

        assertEquals(6, registry.statuses().size());
        assertTrue(registry.status("codex").orElseThrow().available());
        assertTrue(registry.status("pi").orElseThrow().available());
        assertFalse(registry.status("kilo").orElseThrow().available());
        assertEquals("SQLITE_READER_NOT_INTEGRATED",
                registry.status("kilo").orElseThrow().reason());
        assertEquals("ZSTD_READER_NOT_INTEGRATED",
                registry.status("dsh").orElseThrow().reason());
        assertEquals(2, registry.availableAdapters().size());
    }
}
