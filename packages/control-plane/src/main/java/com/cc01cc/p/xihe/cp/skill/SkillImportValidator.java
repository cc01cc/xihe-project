package com.cc01cc.p.xihe.cp.skill;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

public final class SkillImportValidator {
    public static final Pattern NAME_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");
    private static final Pattern DESCRIPTION_CONTROL = Pattern.compile("[\\p{Cc}\\p{Zl}\\p{Zp}]");
    public static final int MAX_SKILLS_PER_REQUEST = 64;
    public static final int MAX_SOURCE_PATH_LENGTH = 512;
    private static final Pattern SHA256_PATTERN = Pattern.compile("^[0-9a-f]{64}$");
    private static final Pattern DRIVE_PREFIX = Pattern.compile("^[a-zA-Z]:.*");
    public static final String SKILL_NAME_INVALID = "SKILL_NAME_INVALID";
    public static final String SKILL_DESCRIPTION_REQUIRED = "SKILL_DESCRIPTION_REQUIRED";
    public static final String SKILL_DESCRIPTION_TOO_LONG = "SKILL_DESCRIPTION_TOO_LONG";
    public static final String SKILL_DESCRIPTION_EDGE_WHITESPACE =
            "SKILL_DESCRIPTION_EDGE_WHITESPACE";
    public static final String SKILL_DESCRIPTION_CONTROL_CHARACTER =
            "SKILL_DESCRIPTION_CONTROL_CHARACTER";
    public static final String SKILL_BODY_EMPTY = "SKILL_BODY_EMPTY";
    public static final String SKILL_BODY_TOO_LARGE = "SKILL_BODY_TOO_LARGE";
    public static final String SKILL_ATTACHMENT_INVALID = "SKILL_ATTACHMENT_INVALID";
    public static final String SKILL_SOURCE_PATH_INVALID = "SKILL_SOURCE_PATH_INVALID";
    public static final String SKILL_TRUSTED_FORBIDDEN = "SKILL_TRUSTED_FORBIDDEN";
    public static final String SKILL_IMPORT_TOO_LARGE = "SKILL_IMPORT_TOO_LARGE";
    private SkillImportValidator() {}
    public record Rejection(String sourcePath, String code, String detail) {}
    public static Optional<Rejection> validate(SkillImportItem item, boolean callerIsInstanceAdmin) {
        Rejection nameViolation = validateName(item);
        if (nameViolation != null) {
            return Optional.of(nameViolation);
        }
        Rejection sourcePathViolation = validateSourcePath(item);
        if (sourcePathViolation != null) {
            return Optional.of(sourcePathViolation);
        }
        Rejection descriptionViolation = validateDescription(item);
        if (descriptionViolation != null) {
            return Optional.of(descriptionViolation);
        }
        Rejection bodyViolation = validateBody(item);
        if (bodyViolation != null) {
            return Optional.of(bodyViolation);
        }
        Rejection attachmentViolation = validateAttachments(item);
        if (attachmentViolation != null) {
            return Optional.of(attachmentViolation);
        }
        if (Boolean.TRUE.equals(item.trusted()) && !callerIsInstanceAdmin) {
            return Optional.of(rejection(item, SKILL_TRUSTED_FORBIDDEN,
                    "only an instance administrator may import a trusted skill"));
        }
        return Optional.empty();
    }
    public static void requireBatchSize(int size) {
        if (size > MAX_SKILLS_PER_REQUEST) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, SKILL_IMPORT_TOO_LARGE,
                    "a single import carries at most " + MAX_SKILLS_PER_REQUEST + " skills");
        }
    }
    private static Rejection validateName(SkillImportItem item) {
        String name = item.name();
        if (name == null || !NAME_PATTERN.matcher(name).matches()) {
            return rejection(item, SKILL_NAME_INVALID,
                    "name must match ^[a-z0-9][a-z0-9._-]{0,63}$ (no ':' qualifier separator)");
        }
        String sourcePath = normalizePath(item.sourcePath());
        if (sourcePath != null) {
            String[] segments = sourcePath.split("/");
            boolean skillFile = segments.length >= 2 && "SKILL.md".equals(segments[segments.length - 1]);
            if (skillFile) {
                String directory = segments[segments.length - 2];
                if (!directory.equals(name)) {
                    return rejection(item, SKILL_NAME_INVALID,
                            "source directory '" + directory + "' must equal the skill name '" + name + "'");
                }
            }
        }
        return null;
    }
    private static Rejection validateSourcePath(SkillImportItem item) {
        String raw = item.sourcePath();
        if (raw == null || raw.isBlank()) {
            return rejection(item, SKILL_SOURCE_PATH_INVALID, "sourcePath is required");
        }
        if (raw.length() > MAX_SOURCE_PATH_LENGTH) {
            return rejection(item, SKILL_SOURCE_PATH_INVALID,
                    "sourcePath must be at most " + MAX_SOURCE_PATH_LENGTH + " characters");
        }
        if (normalizePath(raw) == null) {
            return rejection(item, SKILL_SOURCE_PATH_INVALID,
                    "sourcePath must be a relative path inside the skill tree");
        }
        return null;
    }
    private static Rejection validateDescription(SkillImportItem item) {
        String description = item.description();
        if (description == null || description.isBlank()) {
            return rejection(item, SKILL_DESCRIPTION_REQUIRED, "description is required");
        }
        int codePoints = description.codePointCount(0, description.length());
        if (codePoints > Skill.MAX_DESCRIPTION_LENGTH) {
            return rejection(item, SKILL_DESCRIPTION_TOO_LONG,
                    "description must be at most " + Skill.MAX_DESCRIPTION_LENGTH + " characters");
        }
        if (DESCRIPTION_CONTROL.matcher(description).find()) {
            return rejection(item, SKILL_DESCRIPTION_CONTROL_CHARACTER,
                    "description must be on one line: line breaks and control characters are"
                            + " refused because one listing item must stay one prompt line");
        }
        if (!description.equals(description.strip())) {
            return rejection(item, SKILL_DESCRIPTION_EDGE_WHITESPACE,
                    "description must not begin or end with whitespace (it is not trimmed for"
                            + " you: the stored value must equal the submitted value)");
        }
        return null;
    }
    private static Rejection validateBody(SkillImportItem item) {
        String body = item.body();
        if (body == null || body.isBlank()) {
            return rejection(item, SKILL_BODY_EMPTY, "body is required (frontmatter removed)");
        }
        int bytes = body.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > Skill.MAX_BODY_BYTES) {
            return rejection(item, SKILL_BODY_TOO_LARGE,
                    "body must be at most " + Skill.MAX_BODY_BYTES + " bytes");
        }
        return null;
    }
    private static Rejection validateAttachments(SkillImportItem item) {
        List<SkillAttachmentView> attachments = item.attachments();
        for (SkillAttachmentView attachment : attachments) {
            if (attachment == null) {
                return rejection(item, SKILL_ATTACHMENT_INVALID, "attachment entry is null");
            }
            if (attachment.sha256() == null || !SHA256_PATTERN.matcher(attachment.sha256()).matches()) {
                return rejection(item, SKILL_ATTACHMENT_INVALID,
                        "attachment sha256 must be 64 lowercase hex characters");
            }
            if (attachment.sizeBytes() < 0) {
                return rejection(item, SKILL_ATTACHMENT_INVALID, "attachment sizeBytes must be >= 0");
            }
            if (normalizePath(attachment.path()) == null) {
                return rejection(item, SKILL_ATTACHMENT_INVALID,
                        "attachment path must be relative and must not contain '..'");
            }
            String kind = attachment.kind();
            if (kind != null && !List.of(SkillAttachmentView.KIND_REFERENCE,
                    SkillAttachmentView.KIND_SCRIPT, SkillAttachmentView.KIND_ASSET).contains(kind)) {
                return rejection(item, SKILL_ATTACHMENT_INVALID,
                        "attachment kind must be reference|script|asset");
            }
        }
        return null;
    }
    public static String normalizePath(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String path = raw.strip().replace('\\', '/');
        if (path.indexOf('\u0000') >= 0 || path.startsWith("/") || path.startsWith("//")) {
            return null;
        }
        if (DRIVE_PREFIX.matcher(path).matches()) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        for (String part : path.split("/+")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            if ("..".equals(part)) {
                return null;
            }
            parts.add(part);
        }
        String joined = String.join("/", parts);
        return joined.isEmpty() ? null : joined;
    }
    private static Rejection rejection(SkillImportItem item, String code, String detail) {
        return new Rejection(item.sourcePath(), code, detail);
    }
}
