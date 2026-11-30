package com.cc01cc.p.xihe.cp.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * task-1676: the {@code mcp-manifest.json} at the root of an installable MCP package.
 *
 * <p>The manifest deliberately has no env map. stdio MCP v1 rejects env (task-1666), so seeing an
 * {@code env} key anywhere in the manifest is an install error, not a silently ignored field.</p>
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public record McpPackageManifest(
        String id,
        String name,
        String version,
        String description,
        String transport,
        Server server,
        Runtime runtime,
        List<String> toolAllowlist,
        String homepage,
        String license) {

    public static final String FILE_NAME = "mcp-manifest.json";
    public static final String ERROR_CODE = "MCP_PACKAGE_MANIFEST_INVALID";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern PACKAGE_ID = Pattern.compile("[a-z0-9][a-z0-9._-]{1,127}");
    private static final Pattern VERSION = Pattern.compile("[0-9A-Za-z][0-9A-Za-z.+-]{0,63}");
    private static final int MAX_COMMAND_LENGTH = 512;
    private static final int MAX_ARG_LENGTH = 1024;
    private static final int MAX_ARGS = 128;
    private static final int MAX_TOOL_NAME_LENGTH = 128;

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Server(String command, List<String> args, String cwd) {}

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record Runtime(String kind, String minVersion) {}

    public static McpPackageManifest parse(byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            throw invalid("manifest is empty");
        }
        JsonNode raw;
        try {
            raw = JSON.readTree(bytes);
        } catch (Exception e) {
            throw invalid("manifest is not valid JSON");
        }
        if (raw == null || !raw.isObject()) {
            throw invalid("manifest must be a JSON object");
        }
        if (raw.has("env") || raw.path("server").has("env")) {
            throw invalid("env is not supported for stdio MCP packages (task-1666)");
        }
        McpPackageManifest manifest;
        try {
            manifest = JSON.treeToValue(raw, McpPackageManifest.class);
        } catch (Exception e) {
            throw invalid("manifest fields are invalid: " + e.getMessage());
        }
        manifest.validate();
        return manifest;
    }

    public void validate() {
        if (id == null || !PACKAGE_ID.matcher(id).matches()) {
            throw invalid("id must match [a-z0-9][a-z0-9._-]{1,127}");
        }
        if (version == null || !VERSION.matcher(version).matches()) {
            throw invalid("version must match [0-9A-Za-z][0-9A-Za-z.+-]{0,63}");
        }
        if (transport == null || !"stdio".equals(transport.toLowerCase(Locale.ROOT))) {
            throw invalid("v1 packages support transport=stdio only");
        }
        if (server == null || server.command() == null || server.command().isBlank()) {
            throw invalid("server.command is required");
        }
        requireSingleLine("server.command", server.command());
        if (server.command().length() > MAX_COMMAND_LENGTH) {
            throw invalid("server.command is too long");
        }
        if (server.args() != null) {
            if (server.args().size() > MAX_ARGS) {
                throw invalid("server.args has too many entries");
            }
            for (int index = 0; index < server.args().size(); index++) {
                String arg = server.args().get(index);
                if (arg == null) {
                    throw invalid("server.args[" + index + "] must be a string");
                }
                if (arg.length() > MAX_ARG_LENGTH) {
                    throw invalid("server.args[" + index + "] is too long");
                }
                requireSingleLine("server.args[" + index + "]", arg);
            }
        }
        if (server.cwd() != null && !server.cwd().isBlank()) {
            requireSingleLine("server.cwd", server.cwd());
            if (server.cwd().length() > 1024) {
                throw invalid("server.cwd is too long");
            }
            String normalized = server.cwd().replace('\\', '/');
            if (normalized.startsWith("/") || normalized.matches("^[A-Za-z]:.*")) {
                throw invalid("server.cwd must be relative to the package directory");
            }
            for (String segment : normalized.split("/")) {
                if ("..".equals(segment)) {
                    throw invalid("server.cwd must not escape the package directory");
                }
            }
        }
        if (toolAllowlist != null) {
            for (String tool : toolAllowlist) {
                if (tool == null || tool.isBlank() || tool.length() > MAX_TOOL_NAME_LENGTH) {
                    throw invalid("toolAllowlist entries must be nonblank and at most "
                            + MAX_TOOL_NAME_LENGTH + " characters");
                }
            }
        }
    }

    public String displayName() {
        return name == null || name.isBlank() ? id : name.trim();
    }

    public List<String> argv() {
        return server == null || server.args() == null ? List.of() : List.copyOf(server.args());
    }

    public String workingDirectory() {
        return server == null || server.cwd() == null || server.cwd().isBlank()
                ? "." : server.cwd().trim();
    }

    private static void requireSingleLine(String field, String value) {
        if (value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw invalid(field + " must be a single line without NUL characters");
        }
    }

    static com.cc01cc.p.xihe.cp.config.CpApiException invalid(String detail) {
        return new com.cc01cc.p.xihe.cp.config.CpApiException(
                org.springframework.http.HttpStatus.UNPROCESSABLE_ENTITY, ERROR_CODE, detail);
    }
}
