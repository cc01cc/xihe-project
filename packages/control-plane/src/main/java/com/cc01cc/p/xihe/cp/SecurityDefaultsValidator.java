package com.cc01cc.p.xihe.cp;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * PLAN-0307 T3.4 (decisions #7/#25/#32): distributed fail-fast for dangerous factory defaults.
 *
 * <p>Runs after the config chain is loaded (CLI/env/files) and validates the effective values.
 * With an explicit {@code XIHE_ENV=prod}, any insecure default refuses startup and lists the
 * offending keys plus the fix; in dev/test (or unset, defaulting to dev) the same findings are
 * only WARNed, and the release gate must force an explicit {@code prod}. No Spring prod profile.
 *
 * <p>The key list mirrors {@code spec/config-env-target.md} §6 and is duplicated per module by
 * design (no shared runtime dependency); keep the three implementations in sync.
 */
public final class SecurityDefaultsValidator {

    private static final Logger logger = LoggerFactory.getLogger(SecurityDefaultsValidator.class);
    private static final String PROD_ENV_NAME = "prod";
    private static final String DEV_TOKEN = "dev-token-not-secure";
    private static final List<String> INSECURE_JWT_SECRETS = List.of(
            "xihe-cp-jwt-secret-key-change-in-production",
            "dev-jwt-secret-key-do-not-use-in-production-please-change");

    private SecurityDefaultsValidator() {}

    /** Validate the effective configuration; throws when prod is explicitly requested. */
    public static void enforce() {
        enforce(SecurityDefaultsValidator::value);
    }

    static void enforce(Function<String, String> envNameLookup) {
        String envName = envNameLookup.apply("XIHE_ENV");
        boolean prod = PROD_ENV_NAME.equals(envName);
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

    /** Effective value: loaded env-file values land in system properties, so they win over env. */
    static String value(String key) {
        String property = System.getProperty(key);
        return property != null ? property : System.getenv(key);
    }

    /** DSD-1491 ②: explicit dev-stack opt-out; ignored once {@code XIHE_ENV=prod}. */
    private static final String DATASOURCE_PASSWORD_OPT_OUT = "XIHE_CP_DATASOURCE_PASSWORD_ALLOW_BLANK";

    static List<String> collectViolations(Function<String, String> lookup) {
        List<String> violations = new ArrayList<>();
        String jwtSecret = lookup.apply("XIHE_CP_JWT_SECRET");
        if (jwtSecret != null && INSECURE_JWT_SECRETS.contains(jwtSecret)) {
            violations.add("XIHE_CP_JWT_SECRET: factory/placeholder secret is in use "
                    + "(generate a random secret, e.g. `openssl rand -base64 48`)");
        }
        // task-1247: InternalTokenFilter's @Value default resolves a MISSING token to the public
        // `dev-token-not-secure`, but this only compared against that string. prod must judge
        // 缺失 / 空串 / 等于公开串 三种形态, or a forgotten token starts in prod (fail-open).
        violations.addAll(serviceTokenViolations("XIHE_CP_API_TOKEN", lookup.apply("XIHE_CP_API_TOKEN")));
        violations.addAll(serviceTokenViolations("XIHE_AGENT_API_TOKEN", lookup.apply("XIHE_AGENT_API_TOKEN")));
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
        // PLAN-0576 T2.1: the fingerprint HMAC key is independent of the key ring.
        if (isBlank(lookup.apply("XIHE_CP_CREDENTIALS_FINGERPRINT_KEY"))) {
            violations.add("XIHE_CP_CREDENTIALS_FINGERPRINT_KEY: required in prod "
                    + "(provide a base64 32-byte HMAC key)");
        }
        // DSD-1491 ② (task-98): the packaged launcher always injects XIHE_CP_DATASOURCE_PASSWORD
        // (Launcher cpEnv); the dev stack keeps PostgreSQL passwordless (host auth `trust`) and
        // must opt out explicitly. The opt-out never applies in prod.
        if (isBlank(lookup.apply("XIHE_CP_DATASOURCE_PASSWORD")) && !devOnlyBlankPasswordOptOut(lookup)) {
            violations.add("XIHE_CP_DATASOURCE_PASSWORD: required in prod "
                    + "(provide the database password the control plane connects with)");
        }
        return violations;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** task-1247: prod service token — 缺失/空串 and the public dev string are both violations,
     * with distinct wording so the operator can tell "forgot to set it" from "dev token in use". */
    private static List<String> serviceTokenViolations(String key, String rawValue) {
        String value = rawValue == null ? "" : rawValue.strip();
        if (value.isEmpty()) {
            return List.of(key + ": required in prod (set a strong service token)");
        }
        if (DEV_TOKEN.equals(value)) {
            return List.of(key + ": dev token `dev-token-not-secure` is in use "
                    + "(set a strong service token)");
        }
        return List.of();
    }

    /**
     * DSD-1491 ②: development stacks run PostgreSQL passwordless ({@code POSTGRES_HOST_AUTH_METHOD:
     * trust}), so a blank database password is normal there and only silenced through an explicit
     * switch. In prod the switch is ignored: {@code XIHE_CP_DATASOURCE_PASSWORD} stays mandatory.
     */
    private static boolean devOnlyBlankPasswordOptOut(Function<String, String> lookup) {
        return !PROD_ENV_NAME.equals(lookup.apply("XIHE_ENV"))
                && "true".equalsIgnoreCase(lookup.apply(DATASOURCE_PASSWORD_OPT_OUT));
    }
}
