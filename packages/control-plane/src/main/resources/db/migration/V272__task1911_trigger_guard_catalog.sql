-- task-1911 / D-2008: expand the closed trigger catalog for the four guard inputs and a
-- dedicated decide-on-behalf action.
--
-- MVP is unreleased. The enum and the action matrix move together in this migration; there is no
-- compatibility alias, no second registry, and no branch that lets ordinary automation disguise
-- itself as a guard decision.

ALTER TABLE trigger_events
    DROP CONSTRAINT ck_trigger_events_type,
    DROP CONSTRAINT ck_trigger_events_source_kind;

ALTER TABLE trigger_events
    ADD CONSTRAINT ck_trigger_events_type CHECK (type IN (
        'approval.requested',
        'user.question.asked',
        'run.context.assembled',
        'tool.surface.assembled',
        'skill.surface.assembled',
        'chat.run.terminal',
        'job.terminal',
        'workspace.file.changed',
        'schedule.due',
        'calendar.event.starting_soon',
        'workspace_task.completed',
        'webhook.received'
    )),
    ADD CONSTRAINT ck_trigger_events_source_kind CHECK (source_kind IN (
        'approval',
        'user_question',
        'run_context',
        'tool_surface',
        'skill_surface',
        'chat_run',
        'workspace_job',
        'file',
        'schedule',
        'calendar',
        'workspace_task',
        'webhook'
    ));

ALTER TABLE trigger_subscriptions
    DROP CONSTRAINT ck_trigger_subscriptions_event_type,
    DROP CONSTRAINT ck_trigger_subscriptions_handler,
    DROP CONSTRAINT ck_trigger_subscriptions_action,
    DROP CONSTRAINT ck_trigger_subscriptions_action_matrix;

ALTER TABLE trigger_deliveries
    DROP CONSTRAINT ck_trigger_deliveries_handler,
    DROP CONSTRAINT ck_trigger_deliveries_action;

ALTER TABLE trigger_subscriptions
    ADD CONSTRAINT ck_trigger_subscriptions_event_type CHECK (event_type IN (
        'approval.requested',
        'user.question.asked',
        'run.context.assembled',
        'tool.surface.assembled',
        'skill.surface.assembled',
        'chat.run.terminal',
        'job.terminal',
        'workspace.file.changed',
        'schedule.due',
        'calendar.event.starting_soon',
        'workspace_task.completed',
        'webhook.received'
    )),
    ADD CONSTRAINT ck_trigger_subscriptions_handler
        CHECK (handler_kind IN ('advice', 'decision', 'automation')),
    ADD CONSTRAINT ck_trigger_subscriptions_action CHECK (action_kind IN (
        'advise',
        'decide_on_behalf',
        'notify_human',
        'wake_agent',
        'start_agent_run',
        'start_workspace_job'
    )),
    ADD CONSTRAINT ck_trigger_subscriptions_action_matrix CHECK (
        (handler_kind = 'advice'
            AND action_kind = 'advise'
            AND event_type IN (
                'approval.requested',
                'user.question.asked',
                'run.context.assembled',
                'tool.surface.assembled',
                'skill.surface.assembled'
            ))
        OR
        (handler_kind = 'decision'
            AND action_kind = 'decide_on_behalf'
            AND event_type IN ('approval.requested', 'user.question.asked'))
        OR
        (handler_kind = 'automation' AND (
            (action_kind IN ('notify_human', 'start_agent_run')
                AND event_type NOT IN (
                    'approval.requested',
                    'user.question.asked',
                    'run.context.assembled',
                    'tool.surface.assembled',
                    'skill.surface.assembled'
                ))
            OR
            (action_kind = 'wake_agent' AND event_type IN (
                'chat.run.terminal',
                'schedule.due',
                'calendar.event.starting_soon',
                'workspace_task.completed'
            ))
            OR
            (action_kind = 'start_workspace_job' AND event_type IN (
                'job.terminal',
                'workspace.file.changed',
                'schedule.due',
                'workspace_task.completed',
                'webhook.received'
            ))
        ))
    );

ALTER TABLE trigger_deliveries
    ADD CONSTRAINT ck_trigger_deliveries_handler
        CHECK (handler_kind IN ('advice', 'decision', 'automation')),
    ADD CONSTRAINT ck_trigger_deliveries_action CHECK (action_kind IN (
        'advise',
        'decide_on_behalf',
        'notify_human',
        'wake_agent',
        'start_agent_run',
        'start_workspace_job'
    ));

COMMENT ON TABLE trigger_subscriptions IS
    'task-1704/1911: closed event catalog, fixed advice/decision/automation channels, typed actions; no class/script/url';

COMMENT ON TABLE trigger_deliveries IS
    'task-1704/1911: stable delivery id is the downstream idempotency key; advice and decision settle once, automation uses lease+CAS';
