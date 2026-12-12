package com.cc01cc.p.xihe.cp.auth;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import java.util.regex.Pattern;
import org.springframework.http.HttpStatus;

public final class NameFormat {
    public static final String PATTERN_SOURCE = "^[A-Za-z\\u4e00-\\u9fff][A-Za-z0-9\\u4e00-\\u9fff]*$";
    public static final String CODE = "INVALID_NAME_FORMAT";
    public static final int MAX_LENGTH = 64;
    public static final int USERNAME_MAX_LENGTH = 32;
    private static final Pattern COMPILED = Pattern.compile(PATTERN_SOURCE);
    private NameFormat() {}
    public static boolean isValid(String value) {
        return value != null && COMPILED.matcher(value).matches();
    }
    public static boolean isValidUsername(String value) {
        return isValid(value) && value.length() <= USERNAME_MAX_LENGTH;
    }
    public static String require(String value, String field) {
        return require(value, field, MAX_LENGTH);
    }
    public static String require(String value, String field, int maxLength) {
        if (value == null || value.isBlank()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE,
                    field + " must not be blank");
        }
        if (value.length() > maxLength) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE,
                    field + " must be at most " + maxLength + " characters");
        }
        if (!COMPILED.matcher(value).matches()) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, CODE,
                    field + " must start with a letter or Chinese character and contain only "
                            + "letters, digits and Chinese characters (no spaces or symbols)");
        }
        return value;
    }
}
