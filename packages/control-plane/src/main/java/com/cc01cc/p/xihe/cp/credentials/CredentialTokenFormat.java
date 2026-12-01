package com.cc01cc.p.xihe.cp.credentials;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The run-scoped credential variable spelling shared by CP issuance and the
 * MCP tool-call boundary.
 *
 * <p>The token is deliberately a fixed, high-entropy shape rather than a
 * template expression. Only a token present in the current run's credential
 * lease map is substituted; every other occurrence remains untouched.</p>
 */
public final class CredentialTokenFormat {

    public static final String PREFIX = "xhcred_";
    public static final String REDACTED = "[credential-token]";

    private static final int RANDOM_BYTES = 16;
    private static final Pattern TOKEN = Pattern.compile(
            "(?<![A-Za-z0-9_])xhcred_[0-9a-f]{32}(?![A-Za-z0-9_])");

    private CredentialTokenFormat() {
    }

    /** Generates one stable, lowercase-hex token for the supplied random source. */
    public static String generate(SecureRandom random) {
        byte[] bytes = new byte[RANDOM_BYTES];
        random.nextBytes(bytes);
        return PREFIX + HexFormat.of().formatHex(bytes);
    }

    /** True only for the complete fixed token shape, not for arbitrary user content. */
    public static boolean isToken(String value) {
        return value != null && TOKEN.matcher(value).matches();
    }

    /** Cheap pre-scan so a call without a token does not touch the lease or policy stores. */
    public static boolean containsToken(String value) {
        return value != null && TOKEN.matcher(value).find();
    }

    /** Matcher reused by the CP tool-call boundary. */
    public static Matcher matcher(String value) {
        return TOKEN.matcher(value);
    }

    /** Replaces token-shaped text in an audit preview; it never exposes the token. */
    public static String redact(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        return TOKEN.matcher(value).replaceAll(Matcher.quoteReplacement(REDACTED));
    }
}
