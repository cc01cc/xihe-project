package com.cc01cc.p.xihe.cp.scheduled;

import com.cc01cc.p.xihe.cp.config.CpApiException;
import tools.jackson.databind.JsonNode;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@Component
public class ScheduledTaskContracts {
    public static final List<TriggerRow> DEFAULT_TRIGGERS = List.of(
            cronRow(), delayOnceRow(), intervalRow());
    public static final List<TargetRow> DEFAULT_TARGETS = List.of(
            sessionWakeupRow(), jobDispatchRow());
    public static final int MIN_INTERVAL_SECONDS = 60;
    public static final String CODE_AT_REQUIRED = "SCHEDULED_TASK_AT_REQUIRED";
    public static final String CODE_INTERVAL = "INVALID_INTERVAL";
    public static final String CODE_TARGET_SESSION_REQUIRED = "SCHEDULED_TASK_TARGET_SESSION_REQUIRED";
    public static final String CODE_PROMPT_REQUIRED = "SCHEDULED_TASK_PROMPT_REQUIRED";
    public static final String CODE_PAYLOAD_REQUIRED = "SCHEDULED_TASK_PAYLOAD_REQUIRED";
    private final List<TriggerRow> triggers;
    private final List<TargetRow> targets;
    public ScheduledTaskContracts() {
        this(DEFAULT_TRIGGERS, DEFAULT_TARGETS);
    }
    ScheduledTaskContracts(List<TriggerRow> triggers, List<TargetRow> targets) {
        this.triggers = List.copyOf(triggers);
        this.targets = List.copyOf(targets);
    }
    public TriggerRow requireTrigger(String kind) {
        String normalized = normalize(kind);
        for (TriggerRow row : triggers) {
            if (row.kind().equals(normalized)) {
                return row;
            }
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "triggerKind must be one of " + triggerKinds());
    }
    public TargetRow requireTarget(String kind) {
        String normalized = normalize(kind);
        for (TargetRow row : targets) {
            if (row.kind().equals(normalized)) {
                return row;
            }
        }
        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                "targetKind must be one of " + targetKinds());
    }
    public Set<String> triggerKinds() {
        Set<String> kinds = new LinkedHashSet<>();
        for (TriggerRow row : triggers) {
            kinds.add(row.kind());
        }
        return kinds;
    }
    public Set<String> targetKinds() {
        Set<String> kinds = new LinkedHashSet<>();
        for (TargetRow row : targets) {
            kinds.add(row.kind());
        }
        return kinds;
    }
    public static String normalize(String kind) {
        return kind == null ? null : kind.trim().toLowerCase(Locale.ROOT);
    }
    private static TriggerRow cronRow() {
        return TriggerRow.of(ScheduledTask.TRIGGER_CRON,
                List.of(new RequiredParam("cronExpr", "INVALID_CRON_EXPR",
                        "cronExpr is required for cron tasks")),
                List.of(),
                input -> {
                    String cronExpr = requireCronExpression(input.cronExpr());
                    Instant nextFireAt;
                    try {
                        nextFireAt = CronExpressions.nextUtcInstant(cronExpr, input.timezone(),
                                input.now());
                    } catch (IllegalArgumentException e) {
                        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_CRON_EXPR",
                                "cron expression is not evaluable: " + e.getMessage());
                    }
                    if (nextFireAt == null) {
                        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_CRON_EXPR",
                                "cron expression has no future occurrence");
                    }
                    return new TriggerResolution(cronExpr, null, nextFireAt, null);
                });
    }
    private static TriggerRow delayOnceRow() {
        return TriggerRow.of(ScheduledTask.TRIGGER_DELAY_ONCE,
                List.of(new RequiredParam("at", CODE_AT_REQUIRED,
                        "at is required for delay_once (ISO-8601 UTC)")),
                List.of(),
                input -> {
                    Instant nextFireAt = parseAt(input.at());
                    if (!nextFireAt.isAfter(input.now())) {
                        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                                "delay_once at must be a future instant");
                    }
                    Instant expiresAt = input.now().plus(ScheduledTaskApiService.DELAY_TTL);
                    if (nextFireAt.isAfter(expiresAt)) {
                        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                                "delay_once schedule exceeds the "
                                        + ScheduledTaskApiService.DELAY_TTL.toDays() + "d TTL");
                    }
                    return new TriggerResolution(null, null, nextFireAt, expiresAt);
                });
    }
    private static TriggerRow intervalRow() {
        return TriggerRow.of(ScheduledTask.TRIGGER_INTERVAL,
                List.of(new RequiredParam("intervalSeconds", CODE_INTERVAL,
                        "intervalSeconds is required for interval tasks")),
                List.of(),
                input -> {
                    int intervalSeconds = input.intervalSeconds();
                    if (intervalSeconds < MIN_INTERVAL_SECONDS) {
                        throw new CpApiException(HttpStatus.BAD_REQUEST, CODE_INTERVAL,
                                "intervalSeconds must be at least " + MIN_INTERVAL_SECONDS);
                    }
                    return new TriggerResolution(null, intervalSeconds,
                            input.now().plusSeconds(intervalSeconds), null);
                });
    }
    private static TargetRow sessionWakeupRow() {
        return TargetRow.of(ScheduledTask.TARGET_SESSION_WAKEUP,
                List.of(new RequiredParam("targetSessionId", CODE_TARGET_SESSION_REQUIRED,
                                "session_wakeup requires targetSessionId"),
                        new RequiredParam("prompt", CODE_PROMPT_REQUIRED,
                                "session_wakeup requires prompt")),
                List.of(),
                ctx -> {
                    UUID sessionId = ctx.sessionGate().resolve(ctx.targetSessionId());
                    return new TargetResolution(sessionId, ctx.prompt(), null);
                });
    }
    private static TargetRow jobDispatchRow() {
        return TargetRow.of(ScheduledTask.TARGET_JOB_DISPATCH,
                List.of(new RequiredParam("payload", CODE_PAYLOAD_REQUIRED,
                        "job_dispatch requires a payload object")),
                List.of(new ForbiddenParam("targetSessionId",
                        "job_dispatch must not reference a target session")),
                ctx -> {
                    JsonNode payload = ctx.payload();
                    JsonNode command = payload.get("command");
                    if (command == null || !command.isTextual() || command.asText().isBlank()) {
                        throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                                "job_dispatch payload requires a textual command");
                    }
                    return new TargetResolution(null, null, payload);
                });
    }
    public record RequiredParam(String field, String code, String detail) {}
    public record ForbiddenParam(String field, String detail) {}
    public record Branch(String value, List<RequiredParam> requiredParams) {
        public Branch {
            requiredParams = List.copyOf(requiredParams);
        }
    }
    public record TriggerResolution(String cronExpr, Integer intervalSeconds,
                                    Instant nextFireAt, Instant expiresAt) {}
    public record TargetResolution(UUID targetSessionId, String prompt, JsonNode payload) {}
    public record TriggerInput(String cronExpr, String timezone, String at,
                               Integer intervalSeconds, Instant now) {}
    public record TargetContext(JsonNode payload, String targetSessionId, String prompt,
                                SessionGate sessionGate) {}
    @FunctionalInterface
    public interface SessionGate {
        UUID resolve(String targetSessionId);
    }
    @FunctionalInterface
    public interface TriggerSchedule {
        TriggerResolution resolve(TriggerInput input);
    }
    @FunctionalInterface
    public interface TargetAction {
        TargetResolution resolve(TargetContext ctx);
    }
    public record TriggerRow(String kind, List<RequiredParam> requiredParams,
                             List<ForbiddenParam> forbiddenParams, String branchBy,
                             Map<String, Branch> branches, TriggerSchedule schedule) {
        public TriggerRow {
            requiredParams = List.copyOf(requiredParams);
            forbiddenParams = List.copyOf(forbiddenParams);
            branches = Map.copyOf(branches);
        }
        static TriggerRow of(String kind, List<RequiredParam> requiredParams,
                             List<ForbiddenParam> forbiddenParams, TriggerSchedule schedule) {
            return new TriggerRow(kind, requiredParams, forbiddenParams, null, Map.of(), schedule);
        }
    }
    public record TargetRow(String kind, List<RequiredParam> requiredParams,
                            List<ForbiddenParam> forbiddenParams, TargetAction action) {
        public TargetRow {
            requiredParams = List.copyOf(requiredParams);
            forbiddenParams = List.copyOf(forbiddenParams);
        }
        static TargetRow of(String kind, List<RequiredParam> requiredParams,
                            List<ForbiddenParam> forbiddenParams, TargetAction action) {
            return new TargetRow(kind, requiredParams, forbiddenParams, action);
        }
    }
    public static void requireParams(List<RequiredParam> declared, ParamPresence presence) {
        for (RequiredParam param : declared) {
            if (!presence.isPresent(param.field())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, param.code(), param.detail())
                        .withExtra(Map.of("param", param.field()));
            }
        }
    }
    public static void forbidParams(List<ForbiddenParam> declared, ParamPresence presence) {
        for (ForbiddenParam param : declared) {
            if (presence.isPresent(param.field())) {
                throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                        param.detail()).withExtra(Map.of("param", param.field()));
            }
        }
    }
    @FunctionalInterface
    public interface ParamPresence {
        boolean isPresent(String field);
    }
    public static void requireTimezone(String timezone) {
        try {
            ZoneId.of(timezone);
        } catch (java.time.DateTimeException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_TIMEZONE",
                    "unknown timezone: " + timezone);
        }
    }
    private static String requireCronExpression(String cronExpr) {
        String trimmed = cronExpr.trim();
        String[] fields = trimmed.split("\\s+");
        if (fields.length != 5) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_CRON_EXPR",
                    "cron expression must have 5 fields (minute grain); got " + fields.length);
        }
        try {
            org.springframework.scheduling.support.CronExpression.parse("0 " + trimmed);
        } catch (IllegalArgumentException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_CRON_EXPR",
                    "cron expression is invalid: " + e.getMessage());
        }
        return trimmed;
    }
    private static Instant parseAt(String value) {
        try {
            return Instant.parse(value.trim());
        } catch (DateTimeParseException e) {
            throw new CpApiException(HttpStatus.BAD_REQUEST, "INVALID_REQUEST",
                    "at must be an ISO-8601 UTC instant, got: " + value);
        }
    }
}
