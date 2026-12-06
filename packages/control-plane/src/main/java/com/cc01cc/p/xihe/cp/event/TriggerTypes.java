package com.cc01cc.p.xihe.cp.event;

import java.util.EnumSet;
import java.util.Set;

/**
 * Closed vocabulary and action compatibility matrix for the trigger foundation.
 *
 * <p>Adding an event or action is a deliberate contract change: it needs a schema decision,
 * visibility, action compatibility and tests in the same change. Runtime configuration cannot
 * introduce a new value, a script, a class name or an arbitrary URL.</p>
 */
public final class TriggerTypes {

    public enum EventType {
        APPROVAL_REQUESTED("approval.requested", SourceKind.APPROVAL, Visibility.SESSION),
        USER_QUESTION_ASKED("user.question.asked", SourceKind.USER_QUESTION, Visibility.OWNER),
        RUN_CONTEXT_ASSEMBLED("run.context.assembled", SourceKind.RUN_CONTEXT, Visibility.SESSION),
        TOOL_SURFACE_ASSEMBLED("tool.surface.assembled", SourceKind.TOOL_SURFACE,
                Visibility.SESSION),
        SKILL_SURFACE_ASSEMBLED("skill.surface.assembled", SourceKind.SKILL_SURFACE,
                Visibility.SESSION),
        CHAT_RUN_TERMINAL("chat.run.terminal", SourceKind.CHAT_RUN, Visibility.SESSION),
        JOB_TERMINAL("job.terminal", SourceKind.WORKSPACE_JOB, Visibility.WORKSPACE),
        WORKSPACE_FILE_CHANGED("workspace.file.changed", SourceKind.FILE, Visibility.WORKSPACE),
        SCHEDULE_DUE("schedule.due", SourceKind.SCHEDULE, Visibility.OWNER),
        CALENDAR_STARTING_SOON("calendar.event.starting_soon", SourceKind.CALENDAR,
                Visibility.PARTICIPANTS),
        WORKSPACE_TASK_COMPLETED("workspace_task.completed", SourceKind.WORKSPACE_TASK,
                Visibility.WORKSPACE),
        WEBHOOK_RECEIVED("webhook.received", SourceKind.WEBHOOK, Visibility.WORKSPACE);

        private final String wireName;
        private final SourceKind sourceKind;
        private final Visibility visibility;

        EventType(String wireName, SourceKind sourceKind, Visibility visibility) {
            this.wireName = wireName;
            this.sourceKind = sourceKind;
            this.visibility = visibility;
        }

        public String wireName() {
            return wireName;
        }

        public SourceKind sourceKind() {
            return sourceKind;
        }

        public Visibility visibility() {
            return visibility;
        }

        public static EventType fromWire(String value) {
            for (EventType candidate : values()) {
                if (candidate.wireName.equals(value)) {
                    return candidate;
                }
            }
            throw new IllegalArgumentException("Unknown trigger event type: " + value);
        }
    }

    public enum SourceKind {
        APPROVAL("approval"),
        USER_QUESTION("user_question"),
        RUN_CONTEXT("run_context"),
        TOOL_SURFACE("tool_surface"),
        SKILL_SURFACE("skill_surface"),
        CHAT_RUN("chat_run"),
        WORKSPACE_JOB("workspace_job"),
        FILE("file"),
        SCHEDULE("schedule"),
        CALENDAR("calendar"),
        WORKSPACE_TASK("workspace_task"),
        WEBHOOK("webhook");

        private final String wireName;

        SourceKind(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static SourceKind fromWire(String value) {
            for (SourceKind candidate : values()) {
                if (candidate.wireName.equals(value)) {
                    return candidate;
                }
            }
            throw new IllegalArgumentException("Unknown trigger source kind: " + value);
        }
    }

    public enum ActorKind {
        USER("user"),
        AGENT("agent"),
        SYSTEM("system");

        private final String wireName;

        ActorKind(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static ActorKind fromWire(String value) {
            for (ActorKind candidate : values()) {
                if (candidate.wireName.equals(value)) {
                    return candidate;
                }
            }
            throw new IllegalArgumentException("Unknown trigger actor kind: " + value);
        }
    }

    public enum Visibility {
        SESSION("session"),
        WORKSPACE("workspace"),
        OWNER("owner"),
        PARTICIPANTS("participants");

        private final String wireName;

        Visibility(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    public enum HandlerKind {
        ADVICE("advice"),
        DECISION("decision"),
        AUTOMATION("automation");

        private final String wireName;

        HandlerKind(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static HandlerKind fromWire(String value) {
            for (HandlerKind candidate : values()) {
                if (candidate.wireName.equals(value)) {
                    return candidate;
                }
            }
            throw new IllegalArgumentException("Unknown trigger handler kind: " + value);
        }
    }

    public enum ActionKind {
        ADVISE("advise"),
        DECIDE_ON_BEHALF("decide_on_behalf"),
        NOTIFY_HUMAN("notify_human"),
        WAKE_AGENT("wake_agent"),
        START_AGENT_RUN("start_agent_run"),
        START_WORKSPACE_JOB("start_workspace_job");

        private final String wireName;

        ActionKind(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static ActionKind fromWire(String value) {
            for (ActionKind candidate : values()) {
                if (candidate.wireName.equals(value)) {
                    return candidate;
                }
            }
            throw new IllegalArgumentException("Unknown trigger action kind: " + value);
        }
    }

    public enum DeliveryStatus {
        PENDING("pending"),
        LEASED("leased"),
        SUCCEEDED("succeeded"),
        DEAD_LETTER("dead_letter"),
        CANCELLED("cancelled");

        private final String wireName;

        DeliveryStatus(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }
    }

    public enum RecipientSelector {
        SELF("self"),
        TASK_OWNER("taskOwner"),
        TASK_LEADER("taskLeader"),
        PARTICIPANTS("participants"),
        COMPLETED_BY("completedBy");

        private final String wireName;

        RecipientSelector(String wireName) {
            this.wireName = wireName;
        }

        public String wireName() {
            return wireName;
        }

        public static RecipientSelector fromWire(String value) {
            for (RecipientSelector candidate : values()) {
                if (candidate.wireName.equals(value)) {
                    return candidate;
                }
            }
            throw new IllegalArgumentException("Unknown notify_human selector: " + value);
        }
    }

    private static final Set<EventType> AUTOMATION_EVENTS = EnumSet.complementOf(
            EnumSet.of(EventType.APPROVAL_REQUESTED, EventType.USER_QUESTION_ASKED,
                    EventType.RUN_CONTEXT_ASSEMBLED, EventType.TOOL_SURFACE_ASSEMBLED,
                    EventType.SKILL_SURFACE_ASSEMBLED));

    private TriggerTypes() {
    }

    public static boolean isAutomationEvent(EventType eventType) {
        return AUTOMATION_EVENTS.contains(eventType);
    }

    public static HandlerKind requiredHandler(ActionKind actionKind) {
        return switch (actionKind) {
            case ADVISE -> HandlerKind.ADVICE;
            case DECIDE_ON_BEHALF -> HandlerKind.DECISION;
            default -> HandlerKind.AUTOMATION;
        };
    }

    public static boolean actionAllowed(ActionKind actionKind, EventType eventType) {
        return switch (actionKind) {
            case ADVISE -> eventType == EventType.APPROVAL_REQUESTED
                    || eventType == EventType.USER_QUESTION_ASKED
                    || eventType == EventType.RUN_CONTEXT_ASSEMBLED
                    || eventType == EventType.TOOL_SURFACE_ASSEMBLED
                    || eventType == EventType.SKILL_SURFACE_ASSEMBLED;
            case DECIDE_ON_BEHALF -> eventType == EventType.APPROVAL_REQUESTED
                    || eventType == EventType.USER_QUESTION_ASKED;
            case NOTIFY_HUMAN, START_AGENT_RUN -> isAutomationEvent(eventType);
            case WAKE_AGENT -> eventType == EventType.CHAT_RUN_TERMINAL
                    || eventType == EventType.SCHEDULE_DUE
                    || eventType == EventType.CALENDAR_STARTING_SOON
                    || eventType == EventType.WORKSPACE_TASK_COMPLETED;
            case START_WORKSPACE_JOB -> eventType == EventType.JOB_TERMINAL
                    || eventType == EventType.WORKSPACE_FILE_CHANGED
                    || eventType == EventType.SCHEDULE_DUE
                    || eventType == EventType.WORKSPACE_TASK_COMPLETED
                    || eventType == EventType.WEBHOOK_RECEIVED;
        };
    }
}
