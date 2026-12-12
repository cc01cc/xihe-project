package com.cc01cc.p.xihe.cp;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class SecurityDefaultsValidator {
    private static final Logger logger = LoggerFactory.getLogger(SecurityDefaultsValidator.class);
    private static final String PROD_ENV_NAME = "prod";
    private static final String DEV_TOKEN = "dev-token-not-secure";
    private static final List<String> INSECURE_JWT_SECRETS = List.of(
            "xihe-cp-jwt-secret-key-change-in-production",
            "dev-jwt-secret-key-do-not-use-in-production-please-change");
    private SecurityDefaultsValidator() {}
    public static void enforce() {
        enforce(SecurityDefaultsValidator::value);
    }
    static void enforce(Function<String, String> envNameLookup) {
        String envName = envNameLookup.apply("XIHE_ENV");
        boolean prod = PROD_ENV_NAME.equals(envName);
        List<String> credentialViolations = credentialViolations(SecurityDefaultsValidator::value);
        if (!credentialViolations.isEmpty()) {
            logger.error("Refusing to start: directional service credentials are incomplete:\n - {}",
                    String.join("\n - ", credentialViolations));
            throw new IllegalStateException(
                    "Directional service credential configuration rejected in every environment");
        }
        List<String> violations = collectViolations(SecurityDefaultsValidator::value);
        if (violations.isEmpty()) {
            return;
        }
        String body = String.join("\n - ", violations);
        if (prod) {
            logger.error("Refusing to start: insecure default configuration in prod mode:\n - {}\n"
                    + "Fix the keys above (set real secrets / disable dev keys), then restart.", body);
            throw new IllegalStateException("Insecure default configuration rejected in prod mode");
        }
        logger.warn("Insecure default configuration detected ({} mode: WARN only; a prod start "
                + "would refuse):\n - {}\nFix before deploying to prod.", envName == null ? "dev" : envName, body);
    }
    static String value(String key) {
        String property = System.getProperty(key);
        return property != null ? property : System.getenv(key);
    }
    private static final String DATASOURCE_PASSWORD_OPT_OUT = "XIHE_CP_DATASOURCE_PASSWORD_ALLOW_BLANK";
    static List<String> collectViolations(Function<String, String> lookup) {
        List<String> violations = new ArrayList<>();
        String jwtSecret = lookup.apply("XIHE_CP_JWT_SECRET");
        if (jwtSecret != null && INSECURE_JWT_SECRETS.contains(jwtSecret)) {
            violations.add("XIHE_CP_JWT_SECRET: factory/placeholder secret is in use "
                    + "(generate a random secret, e.g. `openssl rand -base64 48`)");
        }
        violations.addAll(credentialViolations(lookup));
        if ("true".equalsIgnoreCase(lookup.apply("XIHE_CP_OAUTH_ALLOW_DEV_KEY"))) {
            violations.add("XIHE_CP_OAUTH_ALLOW_DEV_KEY: must be `false` in prod "
                    + "(dev fallback encryption key would be accepted)");
        }
        if ("true".equalsIgnoreCase(lookup.apply("XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY"))) {
            violations.add("XIHE_CP_PROVIDER_CREDENTIALS_ALLOW_DEV_KEY: must be `false` in prod "
                    + "(dev fallback encryption key would be accepted)");
        }
        if ("true".equalsIgnoreCase(lookup.apply("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY"))) {
            violations.add("XIHE_CP_CREDENTIALS_ALLOW_DEV_KEY: must be `false` in prod "
                    + "(dev fallback encryption key would be accepted)");
        }
        if (isBlank(lookup.apply("XIHE_CP_OAUTH_ENCRYPTION_KEY"))) {
            violations.add("XIHE_CP_OAUTH_ENCRYPTION_KEY: required in prod (provide a base64 key)");
        }
        if (isBlank(lookup.apply("XIHE_CP_PROVIDER_CREDENTIALS_KEY"))) {
            violations.add("XIHE_CP_PROVIDER_CREDENTIALS_KEY: required in prod (provide a base64 key)");
        }
        if (isBlank(lookup.apply("XIHE_CP_CREDENTIALS_KEY"))
                && isBlank(lookup.apply("XIHE_CP_CREDENTIALS_KEY_RING"))) {
            violations.add("XIHE_CP_CREDENTIALS_KEY: required in prod "
                    + "(provide a base64 key or a key ring)");
        }
        if (isBlank(lookup.apply("XIHE_CP_CREDENTIALS_FINGERPRINT_KEY"))) {
            violations.add("XIHE_CP_CREDENTIALS_FINGERPRINT_KEY: required in prod "
                    + "(provide a base64 32-byte HMAC key)");
        }
        if (isBlank(lookup.apply("XIHE_CP_DATASOURCE_PASSWORD")) && !devOnlyBlankPasswordOptOut(lookup)) {
            violations.add("XIHE_CP_DATASOURCE_PASSWORD: required in prod "
                    + "(provide the database password the control plane connects with)");
        }
        return violations;
    }
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
    static List<String> credentialViolations(Function<String, String> lookup) {
        String inbound = trimmed(lookup.apply("XIHE_RUNTIME_INBOUND_TOKEN"));
        String service = trimmed(lookup.apply("XIHE_RUNTIME_SERVICE_TOKEN"));
        String agent = trimmed(lookup.apply("XIHE_AGENT_API_TOKEN"));
        String operator = trimmed(lookup.apply("XIHE_OPERATOR_TOKEN"));
        List<String> violations = new ArrayList<>();
        for (String[] entry : List.of(
                new String[] {"XIHE_RUNTIME_INBOUND_TOKEN", inbound},
                new String[] {"XIHE_RUNTIME_SERVICE_TOKEN", service},
                new String[] {"XIHE_AGENT_API_TOKEN", agent})) {
            String key = entry[0];
            String value = entry[1];
            if (value.isEmpty()) {
                violations.add(key + ": required in every environment");
            } else if (DEV_TOKEN.equals(value)) {
                violations.add(key + ": public dev token is forbidden in every environment");
            }
        }
        if (!inbound.isEmpty() && inbound.equals(service)
                || !inbound.isEmpty() && inbound.equals(agent)
                || !service.isEmpty() && service.equals(agent)) {
            violations.add("XIHE_RUNTIME_INBOUND_TOKEN, XIHE_RUNTIME_SERVICE_TOKEN and "
                    + "XIHE_AGENT_API_TOKEN: must not share one secret");
        }
        if (DEV_TOKEN.equals(operator)) {
            violations.add("XIHE_OPERATOR_TOKEN: public dev token is forbidden in every environment");
        }
        if (!operator.isEmpty()
                && (operator.equals(inbound) || operator.equals(service) || operator.equals(agent))) {
            violations.add("XIHE_OPERATOR_TOKEN: must not share a secret with a service token");
        }
        return violations;
    }
    private static String trimmed(String value) {
        return value == null ? "" : value.strip();
    }
    private static boolean devOnlyBlankPasswordOptOut(Function<String, String> lookup) {
        return !PROD_ENV_NAME.equals(lookup.apply("XIHE_ENV"))
                && "true".equalsIgnoreCase(lookup.apply(DATASOURCE_PASSWORD_OPT_OUT));
    }
}
