package com.cc01cc.p.xihe.cp.skill;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.chat.entity.ChatRun;
import com.cc01cc.p.xihe.cp.chat.repository.ChatRunRepository;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

@Service
public class SkillReadService {
    public static final String SKILL_NOT_FOUND = SkillLibraryService.SKILL_NOT_FOUND;
    public static final String SKILL_NOT_FOUND_DETAIL = "skill not found";
    public static final String INVALID_ARGUMENTS = "INVALID_ARGUMENTS";
    public static final String RUN_NOT_FOUND = "RUN_NOT_FOUND";
    public static final String CONTENT_SOURCE_CURRENT = "current";
    public static final String NOTICE_DELETED = "该 skill 在你看到清单之后被删除";
    public static final String NOTICE_UPDATED = "该 skill 在你看到清单之后被更新过";
    public static final String NOTICE_OVERSIZE = "这次读取可能占用显著上下文预算";
    private static final Logger logger = LoggerFactory.getLogger(SkillReadService.class);
    private final ChatRunRepository chatRunRepository;
    private final SkillRepository skillRepository;
    private final SkillCatalogSourceService catalog;
    public SkillReadService(ChatRunRepository chatRunRepository, SkillRepository skillRepository,
                            SkillCatalogSourceService catalog) {
        this.chatRunRepository = chatRunRepository;
        this.skillRepository = skillRepository;
        this.catalog = catalog;
    }
    public record Query(UUID runId, String sessionId, UUID agentPrincipalId, String rawArgument) {
    }
    public record Result(UUID skillId, String qualifiedName, String name, String description,
                         int version, String contentHash, String body, int bodyTokensEst,
                         boolean oversize, String contentSource, String notice,
                         boolean snapshotAbsent) {
        public Map<String, Object> toMap() {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("skillId", skillId == null ? "" : skillId.toString());
            view.put("qualifiedName", qualifiedName);
            view.put("name", name);
            view.put("description", description);
            view.put("version", version);
            view.put("contentHash", contentHash);
            view.put("currentVersion", version);
            view.put("currentHash", contentHash);
            view.put("body", body);
            view.put("bodyTokensEst", bodyTokensEst);
            view.put("oversize", oversize);
            view.put("contentSource", contentSource);
            List<String> diagnostics = new ArrayList<>();
            if (snapshotAbsent) {
                diagnostics.add(SkillCatalogSnapshotService.DIAG_ABSENT);
            }
            view.put("diagnostics", List.copyOf(diagnostics));
            if (notice != null && !notice.isBlank()) {
                view.put("notice", notice);
            }
            return view;
        }
    }
    public static UUID requireSkillIdArgument(String rawArgument) {
        String candidate = rawArgument == null ? "" : rawArgument.trim();
        UUID parsed = canonicalUuid(candidate);
        if (parsed == null) {
            throw invalidArgument();
        }
        return parsed;
    }
    public Result read(Query query) {
        UUID target = requireSkillIdArgument(query.rawArgument());
        ChatRun run = chatRunRepository.findById(query.runId())
                .orElseThrow(() -> new CpApiException(HttpStatus.NOT_FOUND, RUN_NOT_FOUND,
                        "chat run not found"));
        if (query.sessionId() == null || !query.sessionId().equals(run.getSessionId())) {
            throw new CpApiException(HttpStatus.NOT_FOUND, RUN_NOT_FOUND, "chat run not found");
        }
        JsonNode snapshot = run.getSkillsSnapshot();
        boolean snapshotAbsent = SkillCatalogSnapshotService.isAbsent(snapshot);
        SkillCatalogSourceService.Item entry = snapshotAbsent
                ? resolveLegacy(run, query.agentPrincipalId(), target)
                : match(SkillCatalogSourceService.itemsFromSnapshot(snapshot), target);
        if (entry == null) {
            throw notFound();
        }
        if (entry.skillId() == null) {
            throw deletedDuringRun();
        }
        Skill current = skillRepository.findById(entry.skillId()).orElse(null);
        if (current == null) {
            throw deletedDuringRun();
        }
        String notice = buildNotice(snapshotAbsent, entry, current);
        return new Result(current.getId(), entry.qualifiedName(), current.getName(),
                current.getDescription(), current.getVersion(), current.getContentHash(),
                current.getBody(), current.getBodyTokensEst(), current.isOversize(),
                CONTENT_SOURCE_CURRENT, notice, snapshotAbsent);
    }
    private SkillCatalogSourceService.Item resolveLegacy(ChatRun run, UUID agentPrincipalId,
                                                         UUID target) {
        SkillCatalogSourceService.Request request = SkillCatalogSourceService.Request.of(
                agentPrincipalId, uuidOrNull(run.getUserId()), uuidOrNull(run.getWorkspaceId()));
        SkillCatalogSourceService.Listing listing = catalog.resolveListing(request);
        logger.info("[LIFECYCLE] service=cp event=skill_read_snapshot_absent runId={} reason={} "
                        + "fallback=live status={} entries={}",
                run.getId(), SkillCatalogSnapshotService.DIAG_ABSENT, listing.status(),
                listing.items().size());
        return match(listing.items(), target);
    }
    private static SkillCatalogSourceService.Item match(List<SkillCatalogSourceService.Item> items,
                                                        UUID target) {
        for (SkillCatalogSourceService.Item item : items) {
            if (target.equals(item.skillId())) {
                return item;
            }
        }
        return null;
    }
    private static UUID canonicalUuid(String candidate) {
        try {
            UUID parsed = UUID.fromString(candidate);
            return parsed.toString().equals(candidate.toLowerCase(Locale.ROOT)) ? parsed : null;
        } catch (IllegalArgumentException notAnId) {
            return null;
        }
    }
    private static UUID uuidOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(raw.trim());
        } catch (IllegalArgumentException notAnId) {
            return null;
        }
    }
    private static String buildNotice(boolean snapshotAbsent, SkillCatalogSourceService.Item entry,
                                      Skill current) {
        StringBuilder notice = new StringBuilder();
        if (!snapshotAbsent && changedSinceSnapshot(entry, current)) {
            notice.append(NOTICE_UPDATED)
                    .append("（清单 v").append(entry.version())
                    .append("，当前 v").append(current.getVersion()).append("）。");
        }
        if (current.isOversize()) {
            notice.append(NOTICE_OVERSIZE)
                    .append("（约 ").append(current.getBodyTokensEst()).append(" tokens）。");
        }
        return notice.isEmpty() ? null : notice.toString();
    }
    private static boolean changedSinceSnapshot(SkillCatalogSourceService.Item entry, Skill current) {
        if (entry.version() != current.getVersion()) {
            return true;
        }
        String recorded = entry.contentHash();
        return recorded != null && !recorded.isBlank()
                && !Objects.equals(recorded, current.getContentHash());
    }
    private static CpApiException notFound() {
        return new CpApiException(HttpStatus.NOT_FOUND, SKILL_NOT_FOUND, SKILL_NOT_FOUND_DETAIL);
    }
    private static CpApiException deletedDuringRun() {
        return new CpApiException(HttpStatus.NOT_FOUND, SKILL_NOT_FOUND, NOTICE_DELETED);
    }
    private static CpApiException invalidArgument() {
        return new CpApiException(HttpStatus.BAD_REQUEST, INVALID_ARGUMENTS,
                "skill_read requires the skill's uuid — use the skillId shown for this run's "
                        + "skill listing; qualified names and bare names are not accepted");
    }
}
