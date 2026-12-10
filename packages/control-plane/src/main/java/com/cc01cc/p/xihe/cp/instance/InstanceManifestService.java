package com.cc01cc.p.xihe.cp.instance;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * task-2031: the instance-manifest application boundary.
 *
 * <p>The launcher owns the manifest schema, atomic write and CAS. This service only:
 * validates that the typed patch is non-empty, converts the whitelisted fields into launcher
 * flags, and writes an audit row with hashes/field names (never full host paths or values).</p>
 */
@Service
public class InstanceManifestService {

    static final String AUDIT_ACTION = "instance_manifest_write";
    static final String RESOURCE_TYPE = "instance_manifest";

    private final LauncherManifestCommand launcher;
    private final AuditLogger audit;

    public InstanceManifestService(LauncherManifestCommand launcher, AuditLogger audit) {
        this.launcher = launcher;
        this.audit = audit;
    }

    public InstanceManifestWire.View read() {
        return launcher.read();
    }

    public InstanceManifestWire.View write(
            String actorUserId,
            InstanceManifestWire.Patch patch,
            String reason,
            String ifMatch) {
        if (patch == null) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "A typed manifest patch is required");
        }
        String expected = bodyExpectation(patch);
        if (expected == null || expected.isBlank()) {
            throw new CpApiException(HttpStatus.CONFLICT, "INSTANCE_MANIFEST_CONFLICT",
                    "If-Match or expectedRevision/expectedSha256 is required");
        }
        String header = normaliseIfMatch(ifMatch);
        if (header != null) {
            expected = header;
        }
        if (!isValidExpectation(expected)) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "Unsupported manifest expectation");
        }

        WriteTranslation translation = translate(patch, expected);
        if (!translation.request().hasMutation()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "The manifest patch has no writable changes");
        }

        InstanceManifestWire.View before = launcher.read(expected);
        InstanceManifestWire.View after;
        try {
            after = launcher.write(translation.request());
        } catch (CpApiException error) {
            if (error.getStatus() == HttpStatus.CONFLICT) {
                throw conflict();
            }
            throw error;
        }
        audit.recordInstanceDurableChange(actorUserId, AUDIT_ACTION, RESOURCE_TYPE,
                before.instanceId().toString(),
                "beforeSha256=" + before.sha256()
                        + " afterSha256=" + after.sha256()
                        + " beforeRevision=" + before.revision()
                        + " afterRevision=" + after.revision()
                        + " fields=" + String.join(",", translation.fields())
                        + " reason=" + AuditLogger.escapeField(reason));
        return after;
    }

    private WriteTranslation translate(InstanceManifestWire.Patch patch, String expected) {
        List<String> fields = new ArrayList<>();
        List<String> storageRootAdds = new ArrayList<>();
        List<String> storageRootRemoves = new ArrayList<>();
        List<String> labelsAdd = new ArrayList<>();
        List<String> labelsRemove = new ArrayList<>();
        List<String> notesAdd = new ArrayList<>();
        List<String> notesUpdate = new ArrayList<>();
        List<String> notesRemove = new ArrayList<>();

        if (patch.description() != null) {
            fields.add("description");
        }
        if (patch.purpose() != null) {
            fields.add("purpose");
        }
        if (patch.storageRoots() != null) {
            if (patch.storageRoots().isEmpty()) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        "storageRoots cannot be cleared");
            }
            fields.add("storageRoots");
            for (InstanceManifestWire.StorageRoot root : patch.storageRoots()) {
                if (root == null || root.rootId() == null || root.rootId().isBlank()
                        || root.path() == null || root.path().isBlank()) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                            "storageRoots entries require rootId and path");
                }
                storageRootAdds.add(root.rootId() + "=" + root.path());
            }
        }
        if (patch.removeStorageRootIds() != null) {
            fields.add("storageRoots");
            for (String rootId : patch.removeStorageRootIds()) {
                if (rootId == null || rootId.isBlank()) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                            "removeStorageRootIds entries must be non-empty strings");
                }
                storageRootRemoves.add(rootId);
            }
        }
        if (patch.labels() != null) {
            fields.add("labels");
            for (Map.Entry<String, String> entry : patch.labels().entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank()
                        || entry.getValue() == null || entry.getValue().isBlank()) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                            "labels keys and values must be non-empty strings");
                }
                labelsAdd.add(entry.getKey() + "=" + entry.getValue());
            }
        }
        if (patch.notes() != null) {
            fields.add("notes");
            for (InstanceManifestWire.Note note : patch.notes()) {
                if (note == null || note.text() == null || note.text().length() > 2048) {
                    throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                            "notes entries require text of at most 2048 characters");
                }
                if (note.id() != null && !note.id().isBlank()) {
                    notesUpdate.add(note.id() + "=" + note.text());
                } else {
                    if (note.text().isBlank()) {
                        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                                "new notes entries require non-empty text");
                    }
                    notesAdd.add(note.text());
                }
            }
        }
        if (patch.removeLabelKeys() != null) {
            fields.add("labels");
            labelsRemove.addAll(patch.removeLabelKeys());
        }
        if (patch.removeNoteIds() != null) {
            fields.add("notes");
            notesRemove.addAll(patch.removeNoteIds());
        }

        LauncherManifestCommand.WriteRequest request = new LauncherManifestCommand.WriteRequest(
                expected,
                patch.description(), patch.purpose(), storageRootAdds, storageRootRemoves,
                labelsAdd, labelsRemove, notesAdd, notesUpdate, notesRemove);
        return new WriteTranslation(request, fields);
    }

    private static String bodyExpectation(InstanceManifestWire.Patch patch) {
        if (patch.expectedSha256() != null && !patch.expectedSha256().isBlank()) {
            String sha = patch.expectedSha256().trim();
            return sha.startsWith("sha256:") ? sha : "sha256:" + sha;
        }
        return patch.expectedRevision() == null ? null : String.valueOf(patch.expectedRevision());
    }

    private static String normaliseIfMatch(String ifMatch) {
        if (ifMatch == null || ifMatch.isBlank()) {
            return null;
        }
        String value = ifMatch.trim();
        if (value.startsWith("\"") && value.endsWith("\"") && value.length() > 1) {
            value = value.substring(1, value.length() - 1);
        }
        return value.startsWith("sha256:") ? value : "sha256:" + value;
    }


    private static boolean isValidExpectation(String expected) {
        return expected.matches("[0-9]{1,18}")
                || expected.matches("sha256:[0-9a-f]{64}");
    }

    private static CpApiException conflict() {
        return new CpApiException(HttpStatus.CONFLICT, "INSTANCE_MANIFEST_CONFLICT",
                "The instance manifest changed since the supplied revision/sha256");
    }

    private record WriteTranslation(LauncherManifestCommand.WriteRequest request, List<String> fields) {
    }
}
