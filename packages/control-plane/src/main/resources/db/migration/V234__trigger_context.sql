-- task-1720/1721 (D-1980): causal depth for automation-created runs and jobs.
--
-- A derived run/job records the event that created it (causation), the chain
-- root, and its own depth. Its terminal event copies this context forward with
-- depth+1; the action registry refuses to create a fifth level. This keeps the
-- loop guard real instead of validating a constant zero.

ALTER TABLE chat_runs ADD COLUMN trigger_context JSONB;
ALTER TABLE workspace_jobs ADD COLUMN trigger_context JSONB;

COMMENT ON COLUMN chat_runs.trigger_context IS
    'D-1980: {rootEventId, causationEventId, automationDepth} for an automation-created run';
COMMENT ON COLUMN workspace_jobs.trigger_context IS
    'D-1980: {rootEventId, causationEventId, automationDepth} for an automation-created job';
