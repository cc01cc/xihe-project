package com.cc01cc.p.xihe.cp.workspace;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.io.File;
import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * task-980: enumerates the host roots the workspace import wizard may start from.
 *
 * <p>Only real, readable roots are returned: {@link File#listRoots()} already skips
 * unmounted/nonexistent drive letters, and the readability probe drops roots the CP process
 * cannot traverse. No directory content is exposed here — the per-directory read stays on
 * the Runtime-backed {@code /workspaces/import-sources} face.</p>
 */
@Service
public class WorkspaceImportSourceService {
    private static final String RESERVED_WINDOWS_NAME =
            "(?i)^(?:CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(?:\\..*)?$";

    private final AuditLogger audit;

    @Autowired
    public WorkspaceImportSourceService(AuditLogger audit) {
        this.audit = audit;
    }

    WorkspaceImportSourceService() {
        this(null);
    }

    public List<ImportSourceRoot> listRoots() {
        return filterRoots(File.listRoots(), WorkspaceImportSourceService::isUsableRoot);
    }

    /**
     * Creates one directory below an already readable host parent.
     *
     * <p>The source picker runs before a workspace exists, so this cannot reuse the
     * workspace-scoped Runtime mkdir. Validation stays deliberately narrow: one path segment,
     * no traversal, no nested drive, no reserved Windows name and no silent overwrite.</p>
     */
    public String createDirectory(String actorUserId, String parentPath, String name) {
        String rawParent = parentPath == null ? "" : parentPath.trim();
        String safeName = name == null ? "" : name.trim();
        boolean windowsPath = rawParent.matches("^[A-Za-z]:.*");
        if (rawParent.isEmpty() || (windowsPath && rawParent.substring(2).contains(":"))) {
            throw problem(HttpStatus.BAD_REQUEST, "SOURCE_PATH_INVALID", "parentPath must be one absolute path");
        }
        if (List.of(rawParent.split("[\\\\/]")).contains("..")) {
            throw problem(HttpStatus.BAD_REQUEST, "SOURCE_PATH_INVALID", "parentPath must not contain ..");
        }
        if (!isAbsolutePath(rawParent)) {
            throw problem(HttpStatus.BAD_REQUEST, "SOURCE_PATH_INVALID", "parentPath must be absolute");
        }
        if (!validDirectoryName(safeName)) {
            throw problem(HttpStatus.BAD_REQUEST, "DIRECTORY_NAME_INVALID",
                    "name must be one non-reserved directory segment");
        }

        Path parent;
        try {
            parent = Path.of(rawParent).toRealPath();
        } catch (IOException error) {
            throw problem(HttpStatus.BAD_REQUEST, "SOURCE_PATH_INVALID", "parentPath is not readable");
        }
        if (!Files.isDirectory(parent) || !Files.isReadable(parent) || !Files.isWritable(parent)) {
            throw problem(HttpStatus.BAD_REQUEST, "SOURCE_PATH_INVALID",
                    "parentPath must be a readable and writable directory");
        }

        Path target = parent.resolve(safeName).normalize();
        if (!parent.equals(target.getParent())) {
            throw problem(HttpStatus.BAD_REQUEST, "DIRECTORY_NAME_INVALID", "name must not escape parentPath");
        }
        try {
            Files.createDirectory(target);
        } catch (FileAlreadyExistsException error) {
            throw problem(HttpStatus.CONFLICT, "SOURCE_DIRECTORY_EXISTS", "directory already exists");
        } catch (IOException error) {
            throw problem(HttpStatus.BAD_REQUEST, "SOURCE_DIRECTORY_CREATE_FAILED",
                    "directory could not be created");
        }
        if (audit != null) {
            audit.recordDurableChange(actorUserId, null, "workspace_source_directory_created",
                    "workspace_import_source", null,
                    "path=" + AuditLogger.escapeField(target.toString())
                            + ";parent=" + AuditLogger.escapeField(parent.toString()));
        }
        return target.toString();
    }

    private static boolean isAbsolutePath(String value) {
        return value.matches("^[A-Za-z]:[\\\\/].*") || value.startsWith("/") || value.startsWith("\\\\");
    }

    private static boolean validDirectoryName(String name) {
        return !name.isEmpty()
                && !name.equals(".")
                && !name.equals("..")
                && !name.contains("/")
                && !name.contains("\\")
                && !name.matches(".*[. ]$")
                && !name.matches(RESERVED_WINDOWS_NAME)
                && !name.matches(".*[\\u0000-\\u001f].*");
    }

    private static CpApiException problem(HttpStatus status, String code, String message) {
        return new CpApiException(status, code, message);
    }

    /**
     * Seam used by {@code WorkspaceImportSourceServiceTest} to feed a fabricated
     * nonexistent drive letter and assert it never reaches the API response.
     */
    static List<ImportSourceRoot> filterRoots(File[] candidates, Predicate<Path> usable) {
        List<ImportSourceRoot> roots = new ArrayList<>();
        if (candidates == null) {
            return roots;
        }
        for (File candidate : candidates) {
            if (candidate == null) {
                continue;
            }
            Path path = candidate.toPath().toAbsolutePath();
            if (!usable.test(path)) {
                continue;
            }
            String absolute = path.toString();
            roots.add(new ImportSourceRoot(absolute, labelFor(absolute), kindFor(absolute)));
        }
        return roots;
    }

    private static boolean isUsableRoot(Path path) {
        return Files.isDirectory(path) && Files.isReadable(path);
    }

    static String labelFor(String path) {
        String trimmed = path;
        while (trimmed.length() > 1 && (trimmed.endsWith("\\") || trimmed.endsWith("/"))) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.isEmpty() ? "/" : trimmed;
    }

    static String kindFor(String path) {
        return path.matches("^[A-Za-z]:[\\\\/]?$") ? "drive" : "root";
    }

    /** One selectable root: {@code path} is what Runtime reads, {@code label} is what the UI shows. */
    public record ImportSourceRoot(String path, String label, String kind) {
    }
}
