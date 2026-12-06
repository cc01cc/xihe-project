package com.cc01cc.p.xihe.cp.calendar;

import com.cc01cc.p.xihe.cp.audit.AuditLogger;
import org.springframework.stereotype.Service;

import java.util.UUID;

/** task-1856: audit actions specific to calendar identity and break-glass reads. */
@Service
public class CalendarAudit {

    private final AuditLogger audit;

    public CalendarAudit(AuditLogger audit) {
        this.audit = audit;
    }

    public void breakGlass(UUID actorId, CalendarSubject calendar, String reason) {
        audit.recordDurableChange(actorId.toString(),
                calendar.getWorkspaceId() == null ? null : calendar.getWorkspaceId().toString(),
                "calendar_owner_break_glass_read", "calendar", calendar.getId().toString(),
                "reason=" + AuditLogger.escapeField(reason)
                        + ";ownerKind=" + calendar.getOwnerPrincipalKind()
                        + ";ownerPrincipalId=" + calendar.getOwnerPrincipalId());
    }

    public void calendarCreated(UUID actorId, CalendarSubject calendar) {
        audit.recordDurableChange(actorId.toString(), null, "calendar_created", "calendar",
                calendar.getId().toString(),
                "ownerKind=" + calendar.getOwnerPrincipalKind()
                        + ";ownerPrincipalId=" + calendar.getOwnerPrincipalId());
    }

    public void calendarUpdated(UUID actorId, CalendarSubject calendar) {
        audit.recordDurableChange(actorId.toString(), null, "calendar_updated", "calendar",
                calendar.getId().toString(),
                "ownerKind=" + calendar.getOwnerPrincipalKind()
                        + ";ownerPrincipalId=" + calendar.getOwnerPrincipalId());
    }
}
