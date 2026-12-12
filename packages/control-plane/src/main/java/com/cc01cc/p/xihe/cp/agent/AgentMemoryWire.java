package com.cc01cc.p.xihe.cp.agent;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import com.cc01cc.p.xihe.cp.config.ProblemDetailsHandler;
import com.cc01cc.p.xihe.cp.principal.entity.AgentMemory;
import com.cc01cc.p.xihe.cp.principal.service.AgentMemoryService;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

public final class AgentMemoryWire {
    public static final Set<String> CREATE_KEYS =
            Set.of("content", "pinned", "slotKey", "conflict");
    private AgentMemoryWire() {}
    public record CreateBody(String content, boolean pinned, String slotKey, boolean conflict) {}
    public static CreateBody parseCreate(Map<String, Object> body) {
        if (body == null || !CREATE_KEYS.containsAll(body.keySet())) {
            throw invalid("Body must contain only content, pinned, slotKey, and conflict");
        }
        if (!(body.get("content") instanceof String content)) {
            throw invalid("content is required and must be a string");
        }
        if (body.containsKey("pinned") && !(body.get("pinned") instanceof Boolean)) {
            throw invalid("pinned must be a boolean");
        }
        String slotKey = null;
        if (body.containsKey("slotKey")) {
            if (!(body.get("slotKey") instanceof String value) || value.isBlank()) {
                throw invalid("slotKey must be a non-blank string");
            }
            slotKey = value;
        }
        if (body.containsKey("conflict") && !(body.get("conflict") instanceof Boolean)) {
            throw invalid("conflict must be a boolean");
        }
        boolean conflict = Boolean.TRUE.equals(body.get("conflict"));
        if (conflict && slotKey == null) {
            throw invalid("conflict requires slotKey");
        }
        return new CreateBody(content, Boolean.TRUE.equals(body.get("pinned")), slotKey, conflict);
    }
    public static Map<String, Object> envelope(AgentMemory memory) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("memory", toView(memory));
        return response;
    }
    public static Map<String, Object> toView(AgentMemory memory) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("id", memory.getId().toString());
        view.put("origin", originBucket(memory.getOrigin()));
        view.put("pinned", memory.isPinned());
        view.put("createdAt", memory.getCreatedAt() == null ? null : memory.getCreatedAt().toString());
        view.put("updatedAt", memory.getUpdatedAt() == null ? null : memory.getUpdatedAt().toString());
        view.put("archived", memory.getDeletedAt() != null);
        view.put("deletedAt", memory.getDeletedAt() == null ? null : memory.getDeletedAt().toString());
        view.put("content", memory.getContent());
        return view;
    }
    public static Map<String, Object> toDisclosureView(
            AgentMemory memory, OwnerContentDisclosure.Decision decision) {
        Map<String, Object> view = toView(memory);
        view.put("masked", decision.masked());
        view.put("maskedReason", decision.maskedReason());
        if (decision.masked()) {
            view.put("content", "");
        }
        return view;
    }
    static String originBucket(String origin) {
        if (origin == null) {
            return "run";
        }
        return switch (origin) {
            case AgentMemory.ORIGIN_UI, AgentMemory.ORIGIN_CLI -> "manual";
            default -> "run";
        };
    }
    public static AgentMemoryService.MemoryStatus status(String raw) {
        if (raw == null || raw.isBlank()) {
            return AgentMemoryService.MemoryStatus.ACTIVE;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "active" -> AgentMemoryService.MemoryStatus.ACTIVE;
            case "retired" -> AgentMemoryService.MemoryStatus.RETIRED;
            case "all" -> AgentMemoryService.MemoryStatus.ALL;
            default -> throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "status must be one of active|retired|all");
        };
    }
    public static ResponseEntity<Map<String, Object>> invalidRequest(String detail) {
        return ProblemDetailsHandler.problemResponse(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
    private static CpApiException invalid(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
