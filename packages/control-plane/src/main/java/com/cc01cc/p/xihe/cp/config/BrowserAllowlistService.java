package com.cc01cc.p.xihe.cp.config;

import tools.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Instance-level browser origin allowlist.
 *
 * <p>The packaged launcher injects a loopback-only environment default. A settings-page save
 * writes one shared JSON file under the runtime state directory; runtime reads that file on every
 * browser navigation, so a save applies without a restart. The saved file wins over the env
 * default, while an empty saved list remains an explicit fail-closed state.</p>
 */
@Service
public class BrowserAllowlistService {

    static final String ENV_ALLOWED_ORIGINS = "XIHE_BROWSER_ALLOWED_ORIGINS";
    static final String ENV_RUNTIME_STATE_DIR = "XIHE_RUNTIME_STATE_DIR";
    private static final String DEFAULT_STATE_DIR = ".xihe-state";
    private static final Path RELATIVE_FILE =
            Path.of("browser-tools", "allowed-origins.json");
    private static final int MAX_ORIGINS = 64;

    public record AllowlistView(List<String> origins, String source, boolean restartRequired) {}

    private record SavedAllowlist(int version, List<String> origins) {}

    private final ObjectMapper mapper;
    private final Path allowlistFile;
    private final String environmentValue;
    private final Object lock = new Object();

    @Autowired
    public BrowserAllowlistService(ObjectMapper mapper) {
        this(mapper, resolveStateDir(), System.getenv(ENV_ALLOWED_ORIGINS));
    }

    BrowserAllowlistService(ObjectMapper mapper, Path stateDir, String environmentValue) {
        this.mapper = mapper;
        this.allowlistFile = stateDir.resolve(RELATIVE_FILE);
        this.environmentValue = environmentValue;
    }

    public AllowlistView current() {
        synchronized (lock) {
            if (Files.isRegularFile(allowlistFile)) {
                return new AllowlistView(readSaved(), "settings", false);
            }
            if (environmentValue != null && !environmentValue.isBlank()) {
                return new AllowlistView(parseOrigins(environmentValue.split(",")), "environment", false);
            }
            return new AllowlistView(List.of(), "unset", false);
        }
    }

    public AllowlistView save(List<String> requested) {
        if (requested == null) {
            throw new IllegalArgumentException("origins is required");
        }
        List<String> normalized = normalizeOrigins(requested);
        synchronized (lock) {
            writeSaved(normalized);
            return new AllowlistView(normalized, "settings", false);
        }
    }

    static String normalizeOrigin(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException("origin must not be blank");
        }
        String trimmed = raw.trim();
        if (trimmed.contains("*")) {
            throw new IllegalArgumentException("wildcards are not allowed: " + trimmed);
        }
        URI uri;
        try {
            uri = new URI(trimmed);
        } catch (URISyntaxException error) {
            throw new IllegalArgumentException("invalid origin: " + trimmed, error);
        }
        String scheme = uri.getScheme();
        if (scheme == null || !Set.of("http", "https").contains(scheme.toLowerCase(Locale.ROOT))) {
            throw new IllegalArgumentException("only http/https origins are allowed: " + trimmed);
        }
        scheme = scheme.toLowerCase(Locale.ROOT);
        if (uri.getRawUserInfo() != null) {
            throw new IllegalArgumentException("userinfo is not allowed in an origin: " + trimmed);
        }
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            throw new IllegalArgumentException("origin must not contain a path: " + trimmed);
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("origin must not contain query/fragment: " + trimmed);
        }
        String host = uri.getHost();
        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("origin has no host: " + trimmed);
        }
        host = stripBrackets(host).toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if (port != -1 && (port < 1 || port > 65535)) {
            throw new IllegalArgumentException("origin port is out of range: " + trimmed);
        }
        // A loopback entry without a port would otherwise read as "this host, any port" once the
        // runtime compares origins. That would let one instance reach another instance's loopback
        // ports, so loopback entries must pin the exact port they are allowed to reach.
        if (isLoopbackHost(host) && port == -1) {
            throw new IllegalArgumentException(
                    "loopback origin requires an explicit port: " + trimmed);
        }
        String renderedHost = host.contains(":") ? "[" + host + "]" : host;
        return port == -1
                ? scheme + "://" + renderedHost
                : scheme + "://" + renderedHost + ":" + port;
    }

    private static boolean isLoopbackHost(String host) {
        return "localhost".equals(host) || "127.0.0.1".equals(host) || "::1".equals(host);
    }

    private static String stripBrackets(String host) {
        if (host.startsWith("[") && host.endsWith("]")) {
            return host.substring(1, host.length() - 1);
        }
        return host;
    }

    private List<String> readSaved() {
        try {
            String raw = Files.readString(allowlistFile, StandardCharsets.UTF_8);
            SavedAllowlist saved = mapper.readValue(raw, SavedAllowlist.class);
            return normalizeOrigins(saved.origins() == null ? List.of() : saved.origins());
        } catch (IOException | IllegalArgumentException error) {
            throw new CpApiException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "BROWSER_ALLOWLIST_CORRUPT",
                    "saved browser allowlist is unreadable; fix or remove " + allowlistFile,
                    error);
        }
    }

    private void writeSaved(List<String> origins) {
        try {
            Path parent = allowlistFile.getParent();
            Files.createDirectories(parent);
            String json = mapper
                    .writerWithDefaultPrettyPrinter()
                    .writeValueAsString(new SavedAllowlist(1, origins))
                    + System.lineSeparator();
            Path tmp = Files.createTempFile(parent, "allowed-origins-", ".tmp");
            try {
                Files.writeString(
                        tmp,
                        json,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.TRUNCATE_EXISTING);
                try {
                    Files.move(
                            tmp,
                            allowlistFile,
                            StandardCopyOption.ATOMIC_MOVE,
                            StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(tmp, allowlistFile, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
        } catch (IOException error) {
            throw new CpApiException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "BROWSER_ALLOWLIST_IO",
                    "failed to persist browser allowlist",
                    error);
        }
    }

    private static List<String> normalizeOrigins(List<String> requested) {
        List<String> raw = new ArrayList<>();
        for (String entry : requested) {
            if (entry != null && !entry.isBlank()) {
                raw.add(entry);
            }
        }
        if (raw.size() > MAX_ORIGINS) {
            throw new IllegalArgumentException("too many origins (max " + MAX_ORIGINS + ")");
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (String entry : raw) {
            deduped.add(normalizeOrigin(entry));
        }
        return List.copyOf(deduped);
    }

    private static List<String> parseOrigins(String[] entries) {
        try {
            return normalizeOrigins(Arrays.asList(entries));
        } catch (IllegalArgumentException error) {
            throw new CpApiException(
                    HttpStatus.INTERNAL_SERVER_ERROR,
                    "BROWSER_ALLOWLIST_INVALID",
                    ENV_ALLOWED_ORIGINS + ": " + error.getMessage(),
                    error);
        }
    }

    private static Path resolveStateDir() {
        String value = System.getenv(ENV_RUNTIME_STATE_DIR);
        return Path.of(value == null || value.isBlank() ? DEFAULT_STATE_DIR : value);
    }
}
