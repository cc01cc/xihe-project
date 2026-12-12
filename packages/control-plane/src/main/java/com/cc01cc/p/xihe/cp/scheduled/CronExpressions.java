package com.cc01cc.p.xihe.cp.scheduled;

import org.springframework.scheduling.support.CronExpression;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.zone.ZoneRulesException;

public final class CronExpressions {
    private CronExpressions() {}
    public static String toSpringCron(String cronExpr) {
        if (cronExpr == null || cronExpr.isBlank()) {
            throw new IllegalArgumentException("cron expression is required");
        }
        String[] fields = cronExpr.trim().split("\\s+");
        if (fields.length == 5) {
            return "0 " + cronExpr.trim();
        }
        throw new IllegalArgumentException("cron expression must have 5 fields (minute-grain), got "
                + fields.length);
    }
    public static Instant nextUtcInstant(String cronExpr, String timezone, Instant after) {
        ZoneId zone;
        try {
            zone = ZoneId.of(timezone);
        } catch (ZoneRulesException e) {
            throw new IllegalArgumentException("unknown timezone: " + timezone, e);
        }
        CronExpression expression = CronExpression.parse(toSpringCron(cronExpr));
        ZonedDateTime next = expression.next(ZonedDateTime.ofInstant(after, zone));
        return next == null ? null : next.toInstant();
    }
}
