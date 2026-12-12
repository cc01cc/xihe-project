package com.cc01cc.p.xihe.cp.util;

import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class CredentialTokenFormat {
    public static final String PREFIX = "xhcred_";
    public static final String REDACTED = "[credential-token]";
    private static final int RANDOM_BYTES = 16;
    private static final Pattern TOKEN = Pattern.compile(
            "(?<![A-Za-z0-9_])xhcred_[0-9a-f]{32}(?![A-Za-z0-9_])");
    private CredentialTokenFormat() {
    }
    public static String generate(SecureRandom random) {
        byte[] bytes = new byte[RANDOM_BYTES];
        random.nextBytes(bytes);
        return PREFIX + HexFormat.of().formatHex(bytes);
    }
    public static boolean isToken(String value) {
        return value != null && TOKEN.matcher(value).matches();
    }
    public static boolean containsToken(String value) {
        return value != null && TOKEN.matcher(value).find();
    }
    public static Matcher matcher(String value) {
        return TOKEN.matcher(value);
    }
    public static String redact(String value) {
        if (value == null || value.isEmpty()) {
            return value;
        }
        return TOKEN.matcher(value).replaceAll(Matcher.quoteReplacement(REDACTED));
    }
}
