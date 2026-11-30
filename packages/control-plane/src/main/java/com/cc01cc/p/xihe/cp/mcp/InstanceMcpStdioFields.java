package com.cc01cc.p.xihe.cp.mcp;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Locale;

/** task-1676: validation for the structured stdio program + argv fields. */
public final class InstanceMcpStdioFields {

    private static final int MAX_COMMAND_LENGTH = 512;
    private static final int MAX_CWD_LENGTH = 1024;
    private static final int MAX_ARGS = 128;
    private static final int MAX_ARG_LENGTH = 1024;

    private InstanceMcpStdioFields() {}

    public static String validateCommand(String rawCommand) {
        String command = rawCommand == null ? "" : rawCommand.trim();
        if (command.isEmpty()) {
            throw badRequest("command is required for transport=stdio");
        }
        if (command.length() > MAX_COMMAND_LENGTH) {
            throw badRequest("command must be at most " + MAX_COMMAND_LENGTH + " characters");
        }
        requireSingleLine("command", command);
        return command;
    }

    public static String[] normalizeArgs(List<String> rawArgs) {
        if (rawArgs == null || rawArgs.isEmpty()) {
            return null;
        }
        if (rawArgs.size() > MAX_ARGS) {
            throw badRequest("args must have at most " + MAX_ARGS + " entries");
        }
        String[] args = new String[rawArgs.size()];
        for (int index = 0; index < rawArgs.size(); index++) {
            String arg = rawArgs.get(index);
            if (arg == null) {
                throw badRequest("args[" + index + "] must be a string");
            }
            if (arg.length() > MAX_ARG_LENGTH) {
                throw badRequest("args[" + index + "] must be at most " + MAX_ARG_LENGTH + " characters");
            }
            requireSingleLine("args[" + index + "]", arg);
            args[index] = arg;
        }
        return args;
    }

    public static String validateCwd(String rawCwd) {
        if (rawCwd == null || rawCwd.isBlank()) {
            return null;
        }
        String cwd = rawCwd.trim();
        if (cwd.length() > MAX_CWD_LENGTH) {
            throw badRequest("cwd must be at most " + MAX_CWD_LENGTH + " characters");
        }
        requireSingleLine("cwd", cwd);
        return cwd;
    }

    public static String validateOptionalLength(String field, String value, int maxLength) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.length() > maxLength) {
            throw badRequest(field + " must be at most " + maxLength + " characters");
        }
        requireSingleLine(field, trimmed);
        return trimmed;
    }

    public static String validateDigest(String rawDigest) {
        if (rawDigest == null || rawDigest.isBlank()) {
            return null;
        }
        String digest = rawDigest.trim().toLowerCase(Locale.ROOT);
        if (!digest.matches("[0-9a-f]{64}")) {
            throw badRequest("packageDigest must be a SHA-256 hex digest");
        }
        return digest;
    }

    private static void requireSingleLine(String field, String value) {
        if (value.indexOf('\0') >= 0 || value.indexOf('\n') >= 0 || value.indexOf('\r') >= 0) {
            throw badRequest(field + " must be a single line without NUL characters");
        }
    }

    private static CpApiException badRequest(String detail) {
        return new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST", detail);
    }
}
