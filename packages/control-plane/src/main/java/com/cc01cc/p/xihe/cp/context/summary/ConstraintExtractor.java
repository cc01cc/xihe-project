package com.cc01cc.p.xihe.cp.context.summary;

import com.cc01cc.p.xihe.cp.chat.ApprovalService;
import tools.jackson.databind.node.ArrayNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

@Component
public class ConstraintExtractor {
    private static final Logger logger = LoggerFactory.getLogger(ConstraintExtractor.class);
    private static final int CONSTRAINTS_MAX = 12;
    private static final int CONSTRAINT_MAX_CHARS = 240;
    private static final java.util.regex.Pattern CONSTRAINT_PATTERN = java.util.regex.Pattern.compile(
            "(?:不要动|不要改|不要提交|禁止|必须先|务必先|不要删除|别动|别改|"
                    + "do not|don't|never|must always|must not|forbid|stop)\\b[^.\\n。！!？?]{0,120}",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    private final ApprovalService approvalService;
    public ConstraintExtractor(ApprovalService approvalService) {
        this.approvalService = approvalService;
    }
    public List<String> extract(String sessionId, ArrayNode messages, String priorConstraints) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        if (priorConstraints != null && !priorConstraints.isBlank()) {
            for (String part : priorConstraints.split("\\|")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            }
        }
        if (messages != null) {
            for (var msg : messages) {
                if (!"human".equals(msg.path("role").asText(""))) {
                    continue;
                }
                String content = msg.path("content").asText("");
                if (content.isBlank()) {
                    continue;
                }
                var matcher = CONSTRAINT_PATTERN.matcher(content);
                while (matcher.find() && out.size() < CONSTRAINTS_MAX) {
                    String span = matcher.group().trim();
                    if (span.length() > CONSTRAINT_MAX_CHARS) {
                        span = span.substring(0, CONSTRAINT_MAX_CHARS);
                    }
                    out.add(span);
                }
            }
        }
        try {
            var decided = approvalService.listDecidedForConstraints(sessionId);
            for (var approval : decided) {
                if (out.size() >= CONSTRAINTS_MAX) {
                    break;
                }
                String decision = Boolean.TRUE.equals(approval.approved()) ? "approved"
                        : Boolean.FALSE.equals(approval.approved()) ? "denied"
                        : approval.state();
                String line = "[" + decision + "] " + approval.tool() + ": "
                        + truncate(approval.action(), 120);
                out.add(line);
            }
        } catch (Exception e) {
            logger.warn("[LIFECYCLE] service=cp event=constraint_approval_extract_failed sessionId={} error={}",
                    sessionId, e.getMessage());
        }
        return new ArrayList<>(out);
    }
    public String renderSection(String sessionId, ArrayNode messages, String priorConstraints) {
        List<String> constraints = extract(sessionId, messages, priorConstraints);
        if (constraints.isEmpty()) {
            return null;
        }
        return SummarySections.CONSTRAINTS + " " + String.join(" | ", constraints);
    }
    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max);
    }
}
