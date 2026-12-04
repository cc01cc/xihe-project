package com.cc01cc.p.xihe.cp.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * Browser origin allowlist contract.
 *
 * <p>Loopback entries must pin the exact port. A portless {@code http://127.0.0.1} used to be
 * accepted and later read as "every local port", which let one instance's browser surface reach
 * another instance's loopback services. The save path and the environment fallback both fail
 * closed now.</p>
 */
class BrowserAllowlistServiceTest {

    private static final Path RELATIVE_FILE = Path.of("browser-tools", "allowed-origins.json");

    @TempDir
    Path stateDir;

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void normalizeOriginKeepsLoopbackExactPort() {
        assertEquals("http://127.0.0.1:12640", BrowserAllowlistService.normalizeOrigin("http://127.0.0.1:12640/"));
        assertEquals("http://localhost:12641", BrowserAllowlistService.normalizeOrigin("HTTP://LOCALHOST:12641/"));
        assertEquals("http://[::1]:12642", BrowserAllowlistService.normalizeOrigin("http://[::1]:12642/"));
        // Hosts stay distinct on purpose: localhost is not a wildcard alias for 127.0.0.1 / ::1.
        assertEquals("http://localhost:12640", BrowserAllowlistService.normalizeOrigin("http://localhost:12640"));
    }

    @Test
    void normalizeOriginRejectsLoopbackWithoutExplicitPort() {
        for (String raw : List.of(
                "http://127.0.0.1",
                "http://localhost",
                "http://[::1]",
                "http://127.0.0.1:")) {
            assertThrows(IllegalArgumentException.class,
                    () -> BrowserAllowlistService.normalizeOrigin(raw), raw);
        }
    }

    @Test
    void normalizeOriginRejectsZeroAndInvalidPorts() {
        for (String raw : List.of(
                "http://127.0.0.1:0",
                "http://127.0.0.1:65536",
                "http://127.0.0.1:-1")) {
            assertThrows(IllegalArgumentException.class,
                    () -> BrowserAllowlistService.normalizeOrigin(raw), raw);
        }
    }

    @Test
    void normalizeOriginKeepsNonLoopbackDefaultPortSemantics() {
        assertEquals("https://example.com", BrowserAllowlistService.normalizeOrigin("https://example.com"));
        assertEquals("https://example.com:8443", BrowserAllowlistService.normalizeOrigin("https://example.com:8443/"));
    }

    @Test
    void saveRejectsPortlessLoopbackAndWritesNothing() {
        BrowserAllowlistService service = new BrowserAllowlistService(mapper, stateDir, null);
        for (String raw : List.of("http://127.0.0.1", "http://localhost", "http://[::1]")) {
            assertThrows(IllegalArgumentException.class, () -> service.save(List.of(raw)), raw);
        }
        assertFalse(Files.exists(stateDir.resolve(RELATIVE_FILE)));
    }

    @Test
    void savePersistsExactPortsAndDeduplicates() {
        BrowserAllowlistService service = new BrowserAllowlistService(mapper, stateDir, null);
        BrowserAllowlistService.AllowlistView saved = service.save(List.of(
                "http://127.0.0.1:12640",
                "http://localhost:12641",
                "http://127.0.0.1:12640"));

        assertEquals(List.of("http://127.0.0.1:12640", "http://localhost:12641"), saved.origins());
        assertEquals("settings", saved.source());
        // The saved file round-trips as exact origins; no wildcard or portless loopback survives.
        assertEquals(saved.origins(), service.current().origins());
        assertEquals("settings", service.current().source());
    }

    @Test
    void environmentDefaultWithPortlessLoopbackFailsClosed() {
        BrowserAllowlistService service = new BrowserAllowlistService(
                mapper, stateDir, "http://127.0.0.1,http://127.0.0.1:12640");

        CpApiException error = assertThrows(CpApiException.class, service::current);
        assertEquals("BROWSER_ALLOWLIST_INVALID", error.getCode());
    }

    @Test
    void twoInstancesKeepDisjointLoopbackPorts() {
        Path instanceA = stateDir.resolve("instances/a");
        Path instanceB = stateDir.resolve("instances/b");
        BrowserAllowlistService serviceA = new BrowserAllowlistService(mapper, instanceA, null);
        BrowserAllowlistService serviceB = new BrowserAllowlistService(mapper, instanceB, null);

        serviceA.save(List.of("http://127.0.0.1:12640"));
        serviceB.save(List.of("http://127.0.0.1:12641"));

        assertEquals(List.of("http://127.0.0.1:12640"), serviceA.current().origins());
        assertEquals(List.of("http://127.0.0.1:12641"), serviceB.current().origins());
    }
}
