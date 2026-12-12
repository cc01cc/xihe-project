package com.cc01cc.p.xihe.cp.plugin.kv;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.plugin.PluginManifest;
import com.cc01cc.p.xihe.cp.plugin.PluginManifestValidator;
import org.junit.jupiter.api.Test;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PluginKvSelftestFixtureTest {
    private static final String FIXTURE_DIR = "plugins/official/official.kv-selftest";
    private static final Pattern CLIENT_STEP = Pattern.compile("\"step\"\\s*:\\s*\"([a-z][a-z0-9-]+)\"");
    private static final Pattern SERVER_STEP = Pattern.compile("record\\(\"([a-z][a-z0-9-]+)\"");
    @Test
    void theFixtureManifestIsAnInstallableBuiltinPackage() throws IOException {
        PluginManifest manifest = PluginManifestValidator.validate(
                Files.readAllBytes(fixtureDir().resolve("manifest.json")), "builtin");
        assertEquals("official.kv-selftest", manifest.id());
        assertEquals("builtin", manifest.source());
        assertEquals("1", manifest.manifestVersion());
        assertEquals("mcp-http", manifest.raw().path("runtime").path("kind").asText());
        assertEquals(List.of("plugin:invoke", "plugin:data"), manifest.requestedAtoms());
        assertEquals(1, manifest.actions().size());
        assertEquals("kv_selftest", manifest.actions().getFirst().name());
        assertEquals("write", manifest.actions().getFirst().actionClass());
        assertEquals(List.of("selftest"), textList(manifest.raw().path("storage").path("kv")
                .path("namespaces")));
        assertEquals(200, manifest.raw().path("storage").path("kv").path("maxKeys").asInt());
        assertEquals(8192, manifest.raw().path("storage").path("kv").path("maxValueBytes").asInt());
        assertEquals(3600, manifest.raw().path("storage").path("kv").path("ttlSecondsMax").asInt());
        assertEquals(PluginManifestValidator.computeDigest(manifest.raw()), manifest.digest(),
                "manifest.json digest is stale: recompute it after any field change");
    }
    @Test
    void aTamperedCopyOfTheFixtureIsRejected() throws IOException {
        String original = Files.readString(fixtureDir().resolve("manifest.json"), StandardCharsets.UTF_8);
        String tampered = original.replace("\"maxKeys\": 200", "\"maxKeys\": 201");
        assertNotEquals(original, tampered, "the fixture no longer declares maxKeys: 200");
        CpApiException rejected = assertThrows(CpApiException.class, () -> PluginManifestValidator
                .validate(tampered.getBytes(StandardCharsets.UTF_8), "builtin"));
        assertEquals(422, rejected.getStatus().value());
        assertEquals(PluginManifestValidator.ERROR_CODE, rejected.getCode());
        assertTrue(rejected.getMessage().contains("digest mismatch"), rejected.getMessage());
    }
    @Test
    void theFixtureNeverReachesTheDatabase() throws IOException {
        String server = Files.readString(fixtureDir().resolve("server.py"), StandardCharsets.UTF_8)
                .toLowerCase(Locale.ROOT);
        List<String> forbidden = List.of("psycopg", "pg8000", "sqlalchemy", "jdbc", "create table",
                "create schema", "insert into", "sqlite3", "flyway");
        List<String> found = forbidden.stream().filter(server::contains).toList();
        assertTrue(found.isEmpty(), "a plugin must not touch the database; server.py contains " + found);
        assertTrue(server.contains("/internal/v1/plugin-bindings/"),
                "the fixture's only store must be CP's plugin KV data plane");
        assertFalse(server.contains("curl "), "no shelling out to curl: keep the probe in-process");
    }
    @Test
    void theDeclarativeClientAndTheServerDescribeTheSameSteps() throws IOException {
        List<String> declared = AllowedSteps.of(CLIENT_STEP, Files.readString(
                fixtureDir().resolve("client.json"), StandardCharsets.UTF_8));
        List<String> recorded = AllowedSteps.of(SERVER_STEP, Files.readString(
                fixtureDir().resolve("server.py"), StandardCharsets.UTF_8));
        assertFalse(declared.isEmpty(), "client.json declares no steps");
        assertEquals(declared.size(), new LinkedHashSet<>(declared).size(),
                "client.json step names must be unique: " + declared);
        assertEquals(declared, recorded,
                "client.json and server.py disagree about the probe; keep them in the same order");
    }
    private static List<String> textList(tools.jackson.databind.JsonNode node) {
        List<String> values = new ArrayList<>();
        node.forEach(element -> values.add(element.asText()));
        return values;
    }
    private static Path fixtureDir() throws IOException {
        Path current = Paths.get("").toAbsolutePath();
        for (Path candidate = current; candidate != null; candidate = candidate.getParent()) {
            Path manifest = candidate.resolve(FIXTURE_DIR).resolve("manifest.json");
            if (Files.isRegularFile(manifest)) {
                return manifest.getParent();
            }
        }
        throw new IOException("cannot locate " + FIXTURE_DIR
                + " by walking up from " + current + "; the fixture is part of this task's deliverable");
    }
    private static final class AllowedSteps {
        private AllowedSteps() {
        }
        static List<String> of(Pattern pattern, String text) {
            List<String> steps = new ArrayList<>();
            Matcher matcher = pattern.matcher(text);
            while (matcher.find()) {
                steps.add(matcher.group(1));
            }
            return steps;
        }
    }
}
