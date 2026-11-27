-- task-1232 (D-1958): parent-side spawn join facts.
--
-- V52 put the spawn waiting link on the CHILD run (waiting_on_run_id /
-- waiting_tool_call_id = "which parent Run this child belongs to"), and the
-- child terminal transaction clears it. A suspended parent needs the mirror
-- fact: "which child Run am I waiting for". Two columns, no synonym
-- (D30-01 one fact, one column); no FK for the same delta reason as V52 --
-- child deletion must not fight a constraint before the wake transaction
-- clears the link.
ALTER TABLE chat_runs
    ADD COLUMN awaiting_child_run_id UUID;

ALTER TABLE chat_runs
    ADD COLUMN awaiting_child_tool_call_id UUID;

CREATE INDEX idx_chat_runs_awaiting_child_run
    ON chat_runs (awaiting_child_run_id)
    WHERE awaiting_child_run_id IS NOT NULL;
