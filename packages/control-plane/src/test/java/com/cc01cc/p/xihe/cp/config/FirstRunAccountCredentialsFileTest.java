package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * task-1668: the machine-readable credential is a delivery file below the existing data root.
 * These cases pin the two easy regressions: adding a new environment variable, or reading the
 * credential from a second location that the launcher never writes.
 */
class FirstRunAccountCredentialsFileTest {

    @Test
    void credentialsDirDerivesFromTheWorkspaceHostRoot() {
        Function<String, String> env = key -> switch (key) {
            case "XIHE_WORKSPACE_HOST_ROOT" ->
                    "C:/Users/test/AppData/Local/Xihe/data/workspaces";
            case "LOCALAPPDATA" -> "C:/Users/test/AppData/Local";
            default -> null;
        };

        assertEquals(
                Path.of("C:/Users/test/AppData/Local/Xihe/secrets")
                        .toAbsolutePath()
                        .normalize(),
                FirstRunAccountService.credentialsDir(env));
    }

    @Test
    void credentialsDirFallsBackToLocalAppDataOnly() {
        Function<String, String> env = key ->
                "LOCALAPPDATA".equals(key) ? "C:/Users/test/AppData/Local" : null;

        assertEquals(
                Path.of("C:/Users/test/AppData/Local/Xihe/secrets")
                        .toAbsolutePath()
                        .normalize(),
                FirstRunAccountService.credentialsDir(env));
    }

    @Test
    void readsTheLauncherContractFromTheGivenDirectory(@TempDir Path dir) throws Exception {
        Files.writeString(
                dir.resolve(FirstRunAccountService.ADMIN_CREDENTIALS_FILE),
                "{\"version\":1,\"email\":\"admin@xihe.local\",\"username\":\"adminabc123\","
                        + "\"password\":\"example-value\",\"loginUrl\":\"http://127.0.0.1:12641/\","
                        + "\"generatedAt\":\"2026-12-01T00:00:00Z\"}",
                StandardCharsets.UTF_8);

        var credentials = FirstRunAccountService.readLauncherCredentials(dir);

        assertTrue(credentials.isPresent());
        assertEquals(1, credentials.get().version());
        assertEquals("adminabc123", credentials.get().username());
        assertEquals("example-value", credentials.get().password());
    }

    @Test
    void ignoresAnUnreadableFileInsteadOfInventingCredentials(@TempDir Path dir) throws Exception {
        Files.writeString(
                dir.resolve(FirstRunAccountService.ADMIN_CREDENTIALS_FILE),
                Map.of("unexpected", "shape").toString(),
                StandardCharsets.UTF_8);

        assertFalse(FirstRunAccountService.readLauncherCredentials(dir).isPresent());
    }
}
