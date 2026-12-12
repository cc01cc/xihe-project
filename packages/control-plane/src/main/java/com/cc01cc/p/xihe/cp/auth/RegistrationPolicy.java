package com.cc01cc.p.xihe.cp.auth;

import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import com.cc01cc.p.xihe.cp.config.CpApiException;

@Service
public class RegistrationPolicy {
    private static final Logger logger = LoggerFactory.getLogger(RegistrationPolicy.class);
    static final String POLICY_KEY = "XIHE_AUTH_REGISTRATION_POLICY";
    private final String rawPolicy;
    public RegistrationPolicy(@Value("${" + POLICY_KEY + ":}") String rawPolicy) {
        this.rawPolicy = rawPolicy;
    }
    @PostConstruct
    public void validate() {
        String normalized = normalize(rawPolicy);
        if (normalized == null) {
            logger.error("Refusing to start: {}='{}' is not one of open|closed. "
                    + "Unset it for the default (open) or set it to closed.",
                    POLICY_KEY, rawPolicy);
            throw new IllegalStateException(
                    POLICY_KEY + " must be 'open' or 'closed' (got: " + rawPolicy + ")");
        }
        logger.info("Registration policy: {}", normalized);
    }
    public boolean isOpen() {
        String normalized = normalize(rawPolicy);
        return normalized == null || "open".equals(normalized);
    }
    public void requireOpen() {
        if (!isOpen()) {
            throw new CpApiException(HttpStatus.FORBIDDEN, "REGISTRATION_CLOSED",
                    "Self-registration is disabled on this instance");
        }
    }
    private static String normalize(String value) {
        if (value == null || value.isBlank()) {
            return "open";
        }
        String trimmed = value.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (trimmed) {
            case "open", "closed" -> trimmed;
            default -> null;
        };
    }
}
