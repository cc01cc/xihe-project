package com.cc01cc.p.xihe.cp.skill;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class SkillImportService {
    public static final String ACTION_CREATED = "created";
    public static final String ACTION_UPDATED = "updated";
    public static final String ACTION_UNCHANGED = "unchanged";
    private final SkillRepository skillRepository;
    private final ObjectMapper objectMapper;
    public SkillImportService(SkillRepository skillRepository, ObjectMapper objectMapper) {
        this.skillRepository = skillRepository;
        this.objectMapper = objectMapper;
    }
    public record DefinitionScope(String type, UUID id) {
        public static DefinitionScope instance() {
            return new DefinitionScope(Skill.DEFINITION_SCOPE_INSTANCE, null);
        }
        public static DefinitionScope workspace(UUID workspaceId) {
            return new DefinitionScope(Skill.DEFINITION_SCOPE_WORKSPACE, workspaceId);
        }
        public static DefinitionScope user(UUID userId) {
            return new DefinitionScope(Skill.DEFINITION_SCOPE_USER, userId);
        }
        public boolean isPersonal() {
            return Skill.DEFINITION_SCOPE_USER.equals(type);
        }
    }
    public record Outcome(UUID skillId, String name, String action, int version, int bodyTokensEst,
                          boolean oversize) {}
    public record Rejection(String sourcePath, String code, String detail) {}
    public record Summary(int created, int updated, int unchanged, int rejected, int oversize) {}
    public record ImportResult(List<Outcome> results, List<Rejection> rejected, Summary summary) {}
    private record Upsert(Skill skill, String action) {}
    @Transactional
    public ImportResult importSkills(List<SkillImportItem> items, DefinitionScope scope,
                                     UUID callerUserId, boolean authorized,
                                     boolean callerIsInstanceAdmin) {
        if (!authorized) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "SKILL_IMPORT_FORBIDDEN",
                    "you may not import into this skill library");
        }
        if (items == null || items.isEmpty()) {
            return new ImportResult(List.of(), List.of(), new Summary(0, 0, 0, 0, 0));
        }
        SkillImportValidator.requireBatchSize(items.size());
        List<Outcome> results = new ArrayList<>();
        List<Rejection> rejected = new ArrayList<>();
        int created = 0;
        int updated = 0;
        int unchanged = 0;
        int oversize = 0;
        for (SkillImportItem item : items) {
            Optional<SkillImportValidator.Rejection> violation =
                    SkillImportValidator.validate(item, callerIsInstanceAdmin);
            if (violation.isPresent()) {
                SkillImportValidator.Rejection refusal = violation.get();
                rejected.add(new Rejection(refusal.sourcePath(), refusal.code(), refusal.detail()));
                continue;
            }
            Upsert upsert = upsert(item, scope, callerUserId);
            Skill skill = upsert.skill();
            switch (upsert.action()) {
                case ACTION_CREATED -> created++;
                case ACTION_UPDATED -> updated++;
                default -> unchanged++;
            }
            if (skill.isOversize()) {
                oversize++;
            }
            results.add(new Outcome(skill.getId(), skill.getName(), upsert.action(),
                    skill.getVersion(), skill.getBodyTokensEst(), skill.isOversize()));
        }
        return new ImportResult(List.copyOf(results), List.copyOf(rejected),
                new Summary(created, updated, unchanged, rejected.size(), oversize));
    }
    private Upsert upsert(SkillImportItem item, DefinitionScope scope, UUID callerUserId) {
        String hash = contentHash(item);
        Optional<Skill> existing = scope.isPersonal()
                ? skillRepository.findQualifiedPersonal(item.name(), scope.id())
                : skillRepository.findQualified(item.name(), scope.type(), scope.id());
        if (existing.isEmpty()) {
            Skill skill = new Skill();
            skill.setName(item.name());
            skill.setDefinitionScopeType(scope.type());
            if (scope.isPersonal()) {
                skill.setDefinitionScopeUserId(scope.id());
            } else {
                skill.setDefinitionScopeId(scope.id());
            }
            skill.setCreatedByUserId(callerUserId);
            skill.setVersion(1);
            applyContent(skill, item, hash, scope.isPersonal());
            return new Upsert(skillRepository.save(skill), ACTION_CREATED);
        }
        Skill skill = existing.get();
        if (hash.equals(skill.getContentHash())) {
            return new Upsert(skill, ACTION_UNCHANGED);
        }
        applyContent(skill, item, hash, scope.isPersonal());
        skill.setVersion(skill.getVersion() + 1);
        return new Upsert(skillRepository.save(skill), ACTION_UPDATED);
    }
    private void applyContent(Skill skill, SkillImportItem item, String hash, boolean personal) {
        skill.setDescription(item.description());
        skill.setBody(item.body());
        int tokens = SkillTokenEstimator.estimate(item.body());
        skill.setBodyTokensEst(tokens);
        skill.setOversize(SkillTokenEstimator.isOversize(tokens));
        skill.setAttachments(attachmentsNode(item));
        skill.setTrusted(!personal && Boolean.TRUE.equals(item.trusted()));
        skill.setSourcePath(item.sourcePath());
        skill.setContentHash(hash);
    }
    private JsonNode attachmentsNode(SkillImportItem item) {
        return objectMapper.valueToTree(item.attachments());
    }
    String contentHash(SkillImportItem item) {
        StringBuilder material = new StringBuilder()
                .append(item.name()).append('\0')
                .append(item.description()).append('\0')
                .append(item.body()).append('\0');
        for (SkillAttachmentView attachment : item.attachments()) {
            material.append(attachment.path()).append('\0')
                    .append(attachment.sizeBytes()).append('\0')
                    .append(attachment.sha256()).append('\0')
                    .append(attachment.kind()).append('\n');
        }
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(material.toString().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 is required by the JVM spec", impossible);
        }
    }
}
