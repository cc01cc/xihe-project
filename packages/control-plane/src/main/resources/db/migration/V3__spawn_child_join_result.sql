--
-- task-2279 / Wave 3 T3.2: durable child terminal result for the parent Run join.
--
-- The three result columns stay nullable on purpose: rows written before this migration
-- (and children that terminated through a legacy path) have no summary/error/state. The
-- wakeup contract falls back to terminal_status/child run status and an empty summary
-- rather than inventing a result. child_summary_truncated is required by the Agent
-- contract (`truncated`), so it is persisted instead of re-derived at wakeup time.
--
ALTER TABLE public.chat_run_child_joins
    ADD COLUMN child_summary text,
    ADD COLUMN child_error_code character varying(64),
    ADD COLUMN child_terminal_state character varying(16),
    ADD COLUMN child_summary_truncated boolean DEFAULT false NOT NULL;

ALTER TABLE public.chat_run_child_joins
    ADD CONSTRAINT ck_chat_run_child_joins_child_terminal_state
    CHECK (child_terminal_state IS NULL
           OR child_terminal_state = ANY (ARRAY[
               'succeeded'::character varying,
               'partial'::character varying,
               'failed'::character varying,
               'cancelled'::character varying,
               'ambiguous'::character varying]));

ALTER TABLE public.chat_run_child_joins
    ADD CONSTRAINT ck_chat_run_child_joins_child_summary_length
    CHECK (child_summary IS NULL OR char_length(child_summary) <= 4000);

ALTER TABLE public.chat_run_child_joins
    ADD CONSTRAINT ck_chat_run_child_joins_child_error_code_length
    CHECK (child_error_code IS NULL OR char_length(child_error_code) <= 64);

-- The join decision is "is any child still waiting"; the existing
-- (parent_run_id, state) btree already serves it. This partial index keeps the
-- hot predicate compact as the table accumulates settled historical rows.
CREATE INDEX idx_chat_run_child_joins_parent_waiting
    ON public.chat_run_child_joins USING btree (parent_run_id)
    WHERE state = 'waiting';

COMMENT ON COLUMN public.chat_run_child_joins.child_summary IS
    'task-2279: sanitized, code-point-limited assistant summary of the child terminal result';
COMMENT ON COLUMN public.chat_run_child_joins.child_error_code IS
    'task-2279: stable child terminal error code (null when the child ended without one)';
COMMENT ON COLUMN public.chat_run_child_joins.child_terminal_state IS
    'task-2279: CP terminal state exposed to the parent as childResults.state';
COMMENT ON COLUMN public.chat_run_child_joins.child_summary_truncated IS
    'task-2279: true when child_summary was truncated at the contract limit';
