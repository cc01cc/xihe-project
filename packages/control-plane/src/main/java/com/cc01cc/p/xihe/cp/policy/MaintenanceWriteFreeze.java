package com.cc01cc.p.xihe.cp.policy;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

@Service
public class MaintenanceWriteFreeze {
    private static final Logger logger = LoggerFactory.getLogger(MaintenanceWriteFreeze.class);
    public static final String KEY = "XIHE_MIGRATION_WINDOW_FREEZE_WRITES";
    public static final String DETAIL =
            "The instance is inside the PLAN-0610 access-role migration window: member and role "
                    + "writes are frozen until the V88 copy finishes. Retry after the window closes.";
    private final String rawValue;
    public MaintenanceWriteFreeze(@Value("${" + KEY + ":}") String rawValue) {
        this.rawValue = rawValue;
    }
    @PostConstruct
    public void validate() {
        String normalized = normalize(rawValue);
        if (normalized == null) {
            logger.error("Refusing to start: {}='{}' is not one of true|false. "
                    + "Unset it for the default (off) or set it to true during the migration window.",
                    KEY, rawValue);
            throw new IllegalStateException(KEY + " must be 'true' or 'false' (got: " + rawValue + ")");
        }
        if ("true".equals(normalized)) {
            logger.warn("Maintenance write freeze is ON ({}): member/role writes answer 503 "
                    + "MIGRATION_IN_PROGRESS", KEY);
        }
    }
    public boolean isFrozen() {
        return "true".equals(normalize(rawValue));
    }
    public void requireWritable(String surface) {
        if (isFrozen()) {
            throw new CpApiException(HttpStatus.SERVICE_UNAVAILABLE, "MIGRATION_IN_PROGRESS",
                    DETAIL + " (blocked: " + surface + ")");
        }
    }
    private static String normalize(String value) {
        if (value == null || value.isBlank()) {
            return "false";
        }
        String trimmed = value.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (trimmed) {
            case "true", "false" -> trimmed;
            default -> null;
        };
    }
}
