package com.cc01cc.p.xihe.cp.policy;

public class LayeredPolicyResolver {
    private LayeredPolicyResolver() {}
    public static final String MODE_MANUAL = "manual";
    public static final String MODE_AUTO = "auto";
    static boolean matches(String pattern, String value) {
        return matches(pattern, value, ToolShape.STRUCTURED);
    }
    static boolean matches(String pattern, String value, ToolShape shape) {
        if (pattern == null || value == null) {
            return false;
        }
        if ("*".equals(pattern)) {
            return true;
        }
        boolean pathSemantics = shape == ToolShape.STRUCTURED;
        String normalizedPattern;
        String normalizedValue;
        if (pathSemantics) {
            normalizedPattern = PathKey.lexicalPattern(pattern);
            normalizedValue = PathKey.lexical(value);
            if (normalizedPattern == null || normalizedValue == null) {
                return false;
            }
        } else {
            normalizedPattern = pattern.replace('\\', '/');
            normalizedValue = value.replace('\\', '/');
        }
        if (!normalizedPattern.contains("*")) {
            return normalizedPattern.equals(normalizedValue);
        }
        return normalizedValue.matches(toRegex(normalizedPattern, pathSemantics));
    }
    private static String toRegex(String pattern, boolean pathSemantics) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '*') {
                boolean doubleStar = i + 1 < pattern.length() && pattern.charAt(i + 1) == '*';
                if (doubleStar) {
                    i++;
                }
                regex.append(doubleStar || !pathSemantics ? ".*" : "[^/]*");
            } else if ("\\.[]{}()+-^$|?".indexOf(c) >= 0) {
                regex.append('\\').append(c);
            } else {
                regex.append(c);
            }
        }
        return regex.toString();
    }
}
