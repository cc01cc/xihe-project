package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.chat.service.SessionApprovalModeStore;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Explicit session-scoped approval-mode override.
 *
 * <p>The retired permission tier no longer participates here. The only stored input is
 * {@code sessions.approval_mode} ({@code manual}/{@code auto}); a missing value inherits the
 * existing {@code approval-policy} configuration layer. Member permission atoms and the former
 * {@code view/workspace/full} vocabulary have no path into approval-mode resolution.</p>
 *
 * <p>Fail-closed: an unreadable or unsupported value is treated as "inherit" so the provider can
 * resolve the configured layer.</p>
 */
@Component
public class SessionApprovalMode {

    private static final Logger log = LoggerFactory.getLogger(SessionApprovalMode.class);

    private final SessionApprovalModeStore store;

    public SessionApprovalMode(SessionApprovalModeStore store) {
        this.store = store;
    }

    /** Stored explicit mode, or empty when unset, unsupported, or unreadable (inherit). */
    @Transactional(readOnly = true)
    public Optional<String> modeOf(String sessionId) {
        UUID id = parseUuid(sessionId);
        if (id == null) {
            return Optional.empty();
        }
        try {
            return store.findApprovalMode(id)
                    .filter(mode -> mode != null && !mode.isBlank())
                    .map(mode -> mode.trim().toLowerCase(Locale.ROOT))
                    .filter(mode -> {
                        if (!SessionPolicyState.MODES.contains(mode)) {
                            log.warn("[POLICY] ignoring unsupported sessions.approval_mode={}", mode);
                            return false;
                        }
                        return true;
                    });
        } catch (RuntimeException e) {
            log.error("[POLICY] session approval mode lookup failed, inheriting configured mode "
                    + "sessionId={}", sessionId, e);
            return Optional.empty();
        }
    }

    /**
     * Persists an explicit mode on an existing Session row.
     *
     * @throws IllegalArgumentException when the mode is not {@code manual} / {@code auto}
     * @throws IllegalStateException    when the session row does not exist
     */
    @Transactional
    public void setMode(String sessionId, String mode) {
        if (mode == null || !SessionPolicyState.MODES.contains(mode)) {
            throw new IllegalArgumentException("unsupported policy mode: " + mode);
        }
        UUID id = parseUuid(sessionId);
        if (id == null) {
            throw new IllegalStateException("session not found: " + sessionId);
        }
        store.setApprovalMode(id, mode);
    }

    private static UUID parseUuid(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return UUID.fromString(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
