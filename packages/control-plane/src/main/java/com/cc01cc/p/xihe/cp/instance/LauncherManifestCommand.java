package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * task-2031: the only control-plane-to-launcher bridge for the instance manifest.
 *
 * <p>This class never reads or writes instance.json itself. It invokes the packaged launcher with
 * a bounded subprocess and consumes the launcher's stable {@code __XIHE_JSON__} read protocol.</p>
 */
@Component
public class LauncherManifestCommand {

    static final String JSON_MARKER = "__XIHE_JSON__ ";
    private static final int MAX_OUTPUT_BYTES = 64 * 1024;
    private static final String MAIN_CLASS = "com.cc01cc.xihe.pkg.Launcher";
    private static final String UNAVAILABLE = "INSTANCE_MANIFEST_UNAVAILABLE";
    private static final String TIMEOUT = "INSTANCE_MANIFEST_TIMEOUT";
    private static final String CONFLICT = "INSTANCE_MANIFEST_CONFLICT";

    private final ObjectMapper objectMapper;
    private final Path launcherJar;
    private final Path installDir;
    private final Path dataRoot;
    private final Path managerDb;
    private final Path runtimeCacheRoot;
    private final long timeoutSeconds;

    public LauncherManifestCommand(
            ObjectMapper objectMapper,
            @Value("${xihe.launcher.jar:}") String launcherJar,
            @Value("${xihe.install.dir:}") String installDir,
            @Value("${xihe.data.dir:}") String dataRoot,
            @Value("${xihe.manager.db:}") String managerDb,
            @Value("${xihe.runtime.cache.root:}") String runtimeCacheRoot,
            @Value("${xihe.launcher.timeout-seconds:30}") long timeoutSeconds) {
        this.objectMapper = objectMapper;
        this.launcherJar = resolvePath(launcherJar);
        this.installDir = resolvePath(installDir);
        this.dataRoot = resolvePath(dataRoot);
        this.managerDb = resolvePath(managerDb);
        this.runtimeCacheRoot = resolvePath(runtimeCacheRoot);
        this.timeoutSeconds = Math.max(1, Math.min(timeoutSeconds, 120));
    }

    /** Reads the current manifest through {@code instance edit --json}. */
    public InstanceManifestWire.View read() {
        return read(null);
    }

    /** Reads with the launcher's existing CAS expectation; a stale token is rejected before write. */
    public InstanceManifestWire.View read(String expected) {
        requireConfiguration();
        List<String> command = new ArrayList<>(List.of(
                javaExecutable().toString(),
                "-cp", launcherJar.toString(),
                MAIN_CLASS, "instance", "edit",
                "--install", installDir.toString(),
                "--data-root", dataRoot.toString(),
                "--json",
                "--no-browser",
                "--quiet"));
        if (expected != null && !expected.isBlank()) {
            command.add("--expect");
            command.add(expected);
        }
        ProcessOutput output = run(command, "read instance manifest");
        if (output.exitCode() != 0) {
            throw mapFailure(output, false);
        }
        return parseView(output.stdout());
    }

    /**
     * Applies the launcher's existing whitelist flags, then reads the committed manifest back.
     * The launcher remains the CAS and atomic-write owner; this method only translates a typed
     * patch into flags and requires {@code --expect}.
     */
    public InstanceManifestWire.View write(WriteRequest request) {
        requireConfiguration();
        if (request.expected() == null || request.expected().isBlank()) {
            throw new CpApiException(HttpStatus.CONFLICT, CONFLICT,
                    "A launcher expectation is required for a manifest write");
        }
        List<String> command = new ArrayList<>(List.of(
                javaExecutable().toString(),
                "-cp", launcherJar.toString(),
                MAIN_CLASS, "instance", "edit",
                "--install", installDir.toString(),
                "--data-root", dataRoot.toString(),
                "--expect", request.expected(),
                "--no-browser",
                "--quiet"));
        if (request.description() != null) {
            command.add("--description");
            command.add(request.description());
        }
        if (request.purpose() != null) {
            command.add("--purpose");
            command.add(request.purpose());
        }
        for (String rootId : request.storageRootRemoves()) {
            command.add("--remove-storage-root");
            command.add(rootId);
        }
        for (String root : request.storageRootAdds()) {
            command.add("--storage-root");
            command.add(root);
        }
        for (String label : request.labelsAdd()) {
            command.add("--label");
            command.add(label);
        }
        for (String label : request.labelsRemove()) {
            command.add("--remove-label");
            command.add(label);
        }
        for (String note : request.notesAdd()) {
            command.add("--note");
            command.add(note);
        }
        for (String note : request.notesUpdate()) {
            command.add("--update-note");
            command.add(note);
        }
        for (String noteId : request.notesRemove()) {
            command.add("--remove-note");
            command.add(noteId);
        }
        ProcessOutput output = run(command, "write instance manifest");
        if (output.exitCode() != 0) {
            throw mapFailure(output, true);
        }
        return read();
    }

    Path dataRoot() {
        return dataRoot;
    }

    Path installDir() {
        return installDir;
    }

    private InstanceManifestWire.View parseView(String output) {
        String json = markerPayload(output);
        JsonNode root;
        try {
            root = objectMapper.readTree(json);
        } catch (tools.jackson.core.JacksonException error) {
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE,
                    "Launcher emitted an unreadable instance manifest");
        }
        if (root == null || !root.isObject()) {
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE,
                    "Launcher emitted a non-object instance manifest");
        }
        JsonNode errorNode = root.get("error");
        if (errorNode != null) {
            String detail = errorNode.path("detail").asText("instance manifest read failed");
            throw failureFromPayload(errorNode.path("code").asText(UNAVAILABLE), detail);
        }
        try {
            return new InstanceManifestWire.View(
                    root.path("schemaVersion").asInt(),
                    UUID.fromString(root.path("instanceId").asText()),
                    root.path("purpose").asText(),
                    root.path("description").asText(""),
                    root.path("dataRoot").asText(),
                    parseVersions(root.path("versions")),
                    parsePorts(root.path("ports")),
                    parseStorageRoots(root.path("storageRoots")),
                    parseLabels(root.path("labels")),
                    parseNotes(root.path("notes")),
                    root.path("revision").asLong(),
                    root.path("sha256").asText(),
                    root.path("createdAt").asText(""),
                    root.path("updatedAt").asText(""));
        } catch (RuntimeException incomplete) {
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE,
                    "Launcher manifest fields are incomplete");
        }
    }

    private static InstanceManifestWire.Versions parseVersions(JsonNode node) {
        return new InstanceManifestWire.Versions(
                node.path("app").asText(), node.path("pg").asText(),
                node.path("node").asText(), node.path("mxc").asText());
    }

    private static InstanceManifestWire.Ports parsePorts(JsonNode node) {
        return new InstanceManifestWire.Ports(
                node.path("ui").asInt(), node.path("cp").asInt(), node.path("agent").asInt(),
                node.path("runtime").asInt(), node.path("pg").asInt());
    }

    private static List<InstanceManifestWire.StorageRoot> parseStorageRoots(JsonNode node) {
        List<InstanceManifestWire.StorageRoot> roots = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                roots.add(new InstanceManifestWire.StorageRoot(
                        item.path("rootId").asText(),
                        item.path("kind").asText(),
                        item.path("path").asText(),
                        item.path("quotaBytes").asLong(),
                        item.path("priority").asInt(),
                        item.path("enabled").asBoolean()));
            }
        }
        return roots;
    }

    private static Map<String, String> parseLabels(JsonNode node) {
        Map<String, String> labels = new java.util.LinkedHashMap<>();
        if (node != null && node.isObject()) {
            node.properties().forEach(entry -> labels.put(entry.getKey(), entry.getValue().asText()));
        }
        return labels;
    }

    private static List<InstanceManifestWire.Note> parseNotes(JsonNode node) {
        List<InstanceManifestWire.Note> notes = new ArrayList<>();
        if (node != null && node.isArray()) {
            for (JsonNode item : node) {
                notes.add(new InstanceManifestWire.Note(
                        item.path("id").asText(),
                        item.has("path") && !item.get("path").isNull()
                                ? item.get("path").asText() : null,
                        item.path("text").asText(),
                        item.path("author").asText(),
                        item.path("createdAt").asText()));
            }
        }
        return notes;
    }

    private static String markerPayload(String output) {
        int marker = output.indexOf(JSON_MARKER);
        if (marker < 0) {
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE,
                    "Launcher did not emit the instance-manifest JSON marker");
        }
        return output.substring(marker + JSON_MARKER.length()).trim();
    }

    private ProcessOutput run(List<String> command, String operation) {
        Process process = null;
        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(installDir.toFile());
            builder.redirectErrorStream(false);
            Map<String, String> environment = builder.environment();
            environment.clear();
            for (String key : List.of("SYSTEMROOT", "WINDIR", "TEMP", "TMP", "LOCALAPPDATA",
                    "USERPROFILE", "XIHE_MANAGER_DB", "XIHE_RUNTIME_CACHE_ROOT")) {
                String value = System.getenv(key);
                if (value != null && !value.isBlank()) {
                    environment.put(key, value);
                }
            }
            if (managerDb != null) {
                environment.put("XIHE_MANAGER_DB", managerDb.toString());
            }
            if (runtimeCacheRoot != null) {
                environment.put("XIHE_RUNTIME_CACHE_ROOT", runtimeCacheRoot.toString());
            }
            process = builder.start();
            Process processRef = process;
            CompletableFuture<String> stdout = CompletableFuture.supplyAsync(
                    () -> readBounded(processRef.getInputStream()));
            CompletableFuture<String> stderr = CompletableFuture.supplyAsync(
                    () -> readBounded(processRef.getErrorStream()));
            if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                process.destroyForcibly();
                throw new CpApiException(HttpStatus.GATEWAY_TIMEOUT, TIMEOUT,
                        "Launcher manifest " + operation + " timed out");
            }
            return new ProcessOutput(process.exitValue(), stdout.get(5, TimeUnit.SECONDS),
                    stderr.get(5, TimeUnit.SECONDS));
        } catch (CpApiException error) {
            destroy(process);
            throw error;
        } catch (IOException error) {
            destroy(process);
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE,
                    "Launcher manifest " + operation + " could not start", error);
        } catch (Exception error) {
            destroy(process);
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE,
                    "Launcher manifest " + operation + " failed");
        }
    }

    private CpApiException mapFailure(ProcessOutput output, boolean write) {
        String combined = output.stdout() + "\n" + output.stderr();
        String marked = output.stdout().contains(JSON_MARKER) ? output.stdout() : output.stderr();
        int marker = marked.indexOf(JSON_MARKER);
        if (marker >= 0) {
            try {
                JsonNode root = objectMapper.readTree(
                        marked.substring(marker + JSON_MARKER.length()).trim());
                JsonNode error = root == null ? null : root.get("error");
                if (error != null) {
                    return failureFromPayload(error.path("code").asText(UNAVAILABLE),
                            error.path("detail").asText("instance manifest read failed"));
                }
            } catch (tools.jackson.core.JacksonException ignored) {
                // fall through to the stable unavailable error
            }
        }
        if (write && (combined.contains("revision 冲突")
                || combined.contains("sha256 冲突")
                || combined.contains("必须携带 --expect")
                || combined.contains("乐观并发校验失败"))) {
            return conflict();
        }
        if (write && (combined.contains("storageRoot")
                || combined.contains("instance.json 无效")
                || combined.contains("note 不存在")
                || combined.contains("update-note"))) {
            return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "The instance manifest change was rejected by the launcher schema");
        }
        return new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE,
                "Launcher refused the instance manifest operation");
    }

    private static CpApiException conflict() {
        return new CpApiException(HttpStatus.CONFLICT, CONFLICT,
                "The instance manifest changed since the supplied revision/sha256");
    }

    private static CpApiException failureFromPayload(String code, String detail) {
        if (detail.contains("revision 冲突") || detail.contains("sha256 冲突")) {
            return conflict();
        }
        if ("INSTANCE_MANIFEST_READ_FAILED".equals(code)) {
            return new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE,
                    "Launcher could not read the instance manifest");
        }
        return new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE,
                "Launcher refused the instance manifest operation");
    }

    private void requireConfiguration() {
        if (launcherJar == null || installDir == null || dataRoot == null
                || !Files.isRegularFile(launcherJar)
                || !Files.isDirectory(installDir)
                || !Files.isDirectory(dataRoot)
                || !launcherJar.normalize().startsWith(installDir.normalize())) {
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, UNAVAILABLE,
                    "XIHE_LAUNCHER_JAR and XIHE_INSTALL_DIR are not injected");
        }
    }

    private Path javaExecutable() {
        String name = System.getProperty("os.name", "").toLowerCase().contains("win")
                ? "java.exe" : "java";
        return Path.of(System.getProperty("java.home")).resolve("bin").resolve(name);
    }

    private static Path resolvePath(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return Path.of(raw.trim()).toAbsolutePath().normalize();
    }

    private static String readBounded(InputStream stream) {
        try {
            byte[] data = stream.readNBytes(MAX_OUTPUT_BYTES + 1);
            if (data.length > MAX_OUTPUT_BYTES) {
                return new String(data, 0, MAX_OUTPUT_BYTES, StandardCharsets.UTF_8);
            }
            return new String(data, StandardCharsets.UTF_8);
        } catch (IOException error) {
            return "";
        }
    }

    private static void destroy(Process process) {
        if (process != null) {
            process.destroyForcibly();
        }
    }

    public record WriteRequest(
            String expected,
            String description,
            String purpose,
            List<String> storageRootAdds,
            List<String> storageRootRemoves,
            List<String> labelsAdd,
            List<String> labelsRemove,
            List<String> notesAdd,
            List<String> notesUpdate,
            List<String> notesRemove) {
        public WriteRequest {
            storageRootAdds = storageRootAdds == null ? List.of() : List.copyOf(storageRootAdds);
            storageRootRemoves = storageRootRemoves == null ? List.of() : List.copyOf(storageRootRemoves);
            labelsAdd = labelsAdd == null ? List.of() : List.copyOf(labelsAdd);
            labelsRemove = labelsRemove == null ? List.of() : List.copyOf(labelsRemove);
            notesAdd = notesAdd == null ? List.of() : List.copyOf(notesAdd);
            notesUpdate = notesUpdate == null ? List.of() : List.copyOf(notesUpdate);
            notesRemove = notesRemove == null ? List.of() : List.copyOf(notesRemove);
        }

        public boolean hasMutation() {
            return description != null || purpose != null || !storageRootAdds.isEmpty()
                    || !storageRootRemoves.isEmpty()
                    || !labelsAdd.isEmpty() || !labelsRemove.isEmpty()
                    || !notesAdd.isEmpty() || !notesUpdate.isEmpty() || !notesRemove.isEmpty();
        }
    }

    private record ProcessOutput(int exitCode, String stdout, String stderr) {
    }

}
