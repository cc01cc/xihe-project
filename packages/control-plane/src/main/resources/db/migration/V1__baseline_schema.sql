--
-- PostgreSQL database dump
--



SET statement_timeout = 0;
SET lock_timeout = 0;
SET idle_in_transaction_session_timeout = 0;
SET client_encoding = 'UTF8';
SET standard_conforming_strings = on;
SELECT pg_catalog.set_config('search_path', 'public', false);
SET check_function_bodies = false;
SET xmloption = content;
SET client_min_messages = warning;
SET row_security = off;

--
-- Name: ltree; Type: EXTENSION; Schema: -; Owner: -
--

CREATE EXTENSION IF NOT EXISTS ltree WITH SCHEMA public;


--
-- Name: EXTENSION ltree; Type: COMMENT; Schema: -; Owner: -
--

COMMENT ON EXTENSION ltree IS 'data type for hierarchical tree-like structures';


--
-- Name: vector; Type: EXTENSION; Schema: -; Owner: -
--

CREATE EXTENSION IF NOT EXISTS vector WITH SCHEMA public;


--
-- Name: EXTENSION vector; Type: COMMENT; Schema: -; Owner: -
--

COMMENT ON EXTENSION vector IS 'vector data type and ivfflat and hnsw access methods';


--
-- Name: agent_run_tokens_matches_run(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.agent_run_tokens_matches_run() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    run_found       BOOLEAN;
    run_session     UUID;
    run_workspace   UUID;
    run_principal   UUID;
BEGIN
    /* A BEFORE trigger fires before the FK constraint is checked, so without this guard a
     * missing parent run surfaces as "context diverges … run(<NULL>,<NULL>,<NULL>)" (measured:
     * probing with a nonexistent run_id produced exactly that). Say which case it is. */
    SELECT EXISTS (SELECT 1 FROM chat_runs WHERE id = NEW.run_id) INTO run_found;
    IF NOT run_found THEN
        RAISE EXCEPTION 'agent_run_tokens run_id % has no chat_runs row', NEW.run_id
            USING ERRCODE = 'foreign_key_violation';
    END IF;

    SELECT session_id, workspace_id, agent_principal_id
      INTO run_session, run_workspace, run_principal
      FROM chat_runs
     WHERE id = NEW.run_id;

    IF run_session IS DISTINCT FROM NEW.session_id
       OR run_workspace IS DISTINCT FROM NEW.workspace_id
       OR run_principal IS DISTINCT FROM NEW.agent_principal_id THEN
        RAISE EXCEPTION
            'agent_run_tokens context diverges from chat_runs (run_id=%): token(%,%,%) run(%,%,%)',
            NEW.run_id, NEW.session_id, NEW.workspace_id, NEW.agent_principal_id,
            run_session, run_workspace, run_principal
            USING ERRCODE = 'check_violation';
    END IF;
    RETURN NEW;
END;
$$;


--
-- Name: org_units_derive_kind(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.org_units_derive_kind() RETURNS trigger
    LANGUAGE plpgsql
    AS $$BEGIN IF NEW.kind = 'team' AND NEW.parent_id IS NULL THEN NEW.kind := 'root'; END IF; RETURN NEW; END$$;


--
-- Name: org_units_reject_cycle(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.org_units_reject_cycle() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    offending_ancestor UUID;
BEGIN
    IF NEW.parent_id IS NULL THEN
        -- Moving to the root cannot close a ring, and it is the one move that does not need
        -- serialising against other moves.
        RETURN NEW;
    END IF;

    PERFORM pg_advisory_xact_lock(hashtext('org_units'));

    WITH RECURSIVE ancestors AS (
        SELECT u.id, u.parent_id FROM org_units u WHERE u.id = NEW.parent_id
        UNION
        SELECT u.id, u.parent_id FROM org_units u JOIN ancestors a ON u.id = a.parent_id
    )
    SELECT a.id INTO offending_ancestor FROM ancestors a WHERE a.id = NEW.id LIMIT 1;

    IF offending_ancestor IS NOT NULL THEN
        RAISE EXCEPTION
            USING ERRCODE = 'XH001',
                  MESSAGE = format(
                      'org unit cycle refused: %s cannot become a child of %s',
                      NEW.id, NEW.parent_id),
                  DETAIL = format(
                      '%s is %s or one of its ancestors, so this move would close a ring',
                      NEW.id, NEW.parent_id),
                  HINT = format(
                      'pick a parent that is not %s and not below it', NEW.id);
    END IF;

    RETURN NEW;
END;
$$;


--
-- Name: trigger_events_reject_fact_mutation(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.trigger_events_reject_fact_mutation() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.id IS DISTINCT FROM OLD.id
        OR NEW.event_key IS DISTINCT FROM OLD.event_key
        OR NEW.type IS DISTINCT FROM OLD.type
        OR NEW.schema_version IS DISTINCT FROM OLD.schema_version
        OR NEW.workspace_id IS DISTINCT FROM OLD.workspace_id
        OR NEW.source_kind IS DISTINCT FROM OLD.source_kind
        OR NEW.source_id IS DISTINCT FROM OLD.source_id
        OR NEW.actor_kind IS DISTINCT FROM OLD.actor_kind
        OR NEW.actor_id IS DISTINCT FROM OLD.actor_id
        OR NEW.subject_type IS DISTINCT FROM OLD.subject_type
        OR NEW.subject_id IS DISTINCT FROM OLD.subject_id
        OR NEW.subject_revision IS DISTINCT FROM OLD.subject_revision
        OR NEW.visibility IS DISTINCT FROM OLD.visibility
        OR NEW.occurred_at IS DISTINCT FROM OLD.occurred_at
        OR NEW.recorded_at IS DISTINCT FROM OLD.recorded_at
        OR NEW.payload IS DISTINCT FROM OLD.payload
        OR NEW.correlation_id IS DISTINCT FROM OLD.correlation_id
        OR NEW.causation_event_id IS DISTINCT FROM OLD.causation_event_id
        OR NEW.root_event_id IS DISTINCT FROM OLD.root_event_id
        OR NEW.automation_depth IS DISTINCT FROM OLD.automation_depth
        OR (OLD.fanout_at IS NOT NULL AND NEW.fanout_at IS DISTINCT FROM OLD.fanout_at)
    THEN
        RAISE EXCEPTION 'trigger_events fact columns are immutable (event %)', OLD.id;
    END IF;
    RETURN NEW;
END;
$$;


--
-- Name: xihe_agent_owner_must_be_active_human(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.xihe_agent_owner_must_be_active_human() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.agent_owner_user_id IS NULL
       OR NEW.agent_owner_user_id = NEW.id
       OR NOT EXISTS (
           SELECT 1 FROM users u
           WHERE u.id = NEW.agent_owner_user_id
             AND u.status = 'ACTIVE'
             AND u.deleted_at IS NULL
       ) THEN
        RAISE EXCEPTION 'agent_principals.agent_owner_user_id must reference an ACTIVE human'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;


--
-- Name: xihe_calendar_event_owner_matches_calendar(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.xihe_calendar_event_owner_matches_calendar() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
DECLARE
    calendar_kind varchar(16);
    calendar_owner uuid;
    calendar_workspace uuid;
    expected_event_owner uuid;
BEGIN
    SELECT c.owner_principal_kind, c.owner_principal_id, c.workspace_id
      INTO calendar_kind, calendar_owner, calendar_workspace
      FROM calendars c
     WHERE c.id = NEW.calendar_id;

    IF NOT FOUND THEN
        RAISE EXCEPTION 'calendar_events.calendar_id must reference an existing calendar'
            USING ERRCODE = '23514';
    END IF;

    IF calendar_kind = 'human' THEN
        expected_event_owner := calendar_owner;
    ELSE
        SELECT p.agent_owner_user_id INTO expected_event_owner
          FROM agent_principals p
         WHERE p.id = calendar_owner;
    END IF;

    IF expected_event_owner IS NULL OR expected_event_owner <> NEW.owner_user_id THEN
        RAISE EXCEPTION 'calendar_events.owner_user_id must match the calendar owner'
            USING ERRCODE = '23514';
    END IF;

    IF calendar_workspace IS NOT NULL
       AND NEW.workspace_id IS DISTINCT FROM calendar_workspace THEN
        RAISE EXCEPTION 'calendar_events.workspace_id must match a workspace-scoped calendar'
            USING ERRCODE = '23514';
    END IF;

    RETURN NEW;
END;
$$;


--
-- Name: xihe_calendars_owner_must_exist(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.xihe_calendars_owner_must_exist() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    IF NEW.owner_principal_kind = 'human' THEN
        IF NOT EXISTS (SELECT 1 FROM users u WHERE u.id = NEW.owner_principal_id) THEN
            RAISE EXCEPTION 'calendars.owner_principal_id must reference a human user'
                USING ERRCODE = '23514';
        END IF;
    ELSIF NEW.owner_principal_kind = 'agent' THEN
        IF NOT EXISTS (SELECT 1 FROM agent_principals p WHERE p.id = NEW.owner_principal_id) THEN
            RAISE EXCEPTION 'calendars.owner_principal_id must reference an Agent principal'
                USING ERRCODE = '23514';
        END IF;
    ELSE
        RAISE EXCEPTION 'calendars.owner_principal_kind must be human or agent'
            USING ERRCODE = '23514';
    END IF;
    RETURN NEW;
END;
$$;


--
-- Name: xihe_chat_runs_invalidate_memory_refs(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.xihe_chat_runs_invalidate_memory_refs() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    PERFORM xihe_memory_refs_invalidate_memory(r.memory_id)
       FROM memory_refs r
      WHERE r.run_id = OLD.id;
    RETURN OLD;
END;
$$;


--
-- Name: xihe_memory_refs_invalidate_memory(uuid); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.xihe_memory_refs_invalidate_memory(target_memory_id uuid) RETURNS void
    LANGUAGE plpgsql
    AS $$
BEGIN
    UPDATE memories
       SET lifecycle_state = 'invalidated',
           pinned = false,
           pinned_by = NULL,
           updated_at = now()
     WHERE id = target_memory_id
       AND deleted_at IS NULL
       AND lifecycle_state NOT IN ('invalidated', 'superseded');
END;
$$;


--
-- Name: FUNCTION xihe_memory_refs_invalidate_memory(target_memory_id uuid); Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON FUNCTION public.xihe_memory_refs_invalidate_memory(target_memory_id uuid) IS 'task-2007: invalidate one live memory without deleting it; idempotent across multiple refs.';


--
-- Name: xihe_memory_refs_invalidate_memory_on_ref_delete(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.xihe_memory_refs_invalidate_memory_on_ref_delete() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    PERFORM xihe_memory_refs_invalidate_memory(OLD.memory_id);
    RETURN OLD;
END;
$$;


--
-- Name: xihe_sessions_invalidate_memory_refs(); Type: FUNCTION; Schema: public; Owner: -
--

CREATE FUNCTION public.xihe_sessions_invalidate_memory_refs() RETURNS trigger
    LANGUAGE plpgsql
    AS $$
BEGIN
    PERFORM xihe_memory_refs_invalidate_memory(r.memory_id)
       FROM memory_refs r
      WHERE r.session_id = OLD.id;
    RETURN OLD;
END;
$$;


SET default_tablespace = '';

SET default_table_access_method = heap;

--
-- Name: agent_graph_checkpoint_lineages; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.agent_graph_checkpoint_lineages (
    lineage_id uuid NOT NULL,
    thread_id uuid NOT NULL,
    session_id uuid NOT NULL,
    user_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    branch_id uuid NOT NULL,
    source_run_id uuid,
    probe_id uuid,
    producer_version character varying(64) NOT NULL,
    schema_version smallint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_agent_graph_checkpoint_lineage_identity CHECK ((((source_run_id IS NOT NULL) AND (probe_id IS NULL)) OR ((source_run_id IS NULL) AND (probe_id IS NOT NULL)))),
    CONSTRAINT ck_agent_graph_checkpoint_schema_version CHECK ((schema_version > 0))
);


--
-- Name: agent_graph_checkpoint_writes; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.agent_graph_checkpoint_writes (
    write_row_id uuid DEFAULT gen_random_uuid() NOT NULL,
    lineage_id uuid NOT NULL,
    thread_id uuid NOT NULL,
    checkpoint_ns character varying(256) DEFAULT ''::character varying NOT NULL,
    checkpoint_id character varying(128) NOT NULL,
    task_id character varying(256) NOT NULL,
    task_path character varying(1024) DEFAULT ''::character varying NOT NULL,
    write_index integer NOT NULL,
    channel character varying(256) NOT NULL,
    payload_type character varying(64) NOT NULL,
    value_blob bytea NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: agent_graph_checkpoints; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.agent_graph_checkpoints (
    checkpoint_row_id uuid DEFAULT gen_random_uuid() NOT NULL,
    lineage_id uuid NOT NULL,
    thread_id uuid NOT NULL,
    checkpoint_ns character varying(256) DEFAULT ''::character varying NOT NULL,
    checkpoint_id character varying(128) NOT NULL,
    parent_checkpoint_id character varying(128),
    payload_type character varying(64) NOT NULL,
    checkpoint_blob bytea NOT NULL,
    metadata jsonb DEFAULT '{}'::jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: agent_lineage_invocations; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.agent_lineage_invocations (
    id uuid NOT NULL,
    lineage_id uuid NOT NULL,
    originating_tool_call_id character varying(128) NOT NULL,
    first_run_id uuid NOT NULL,
    first_tool_call_id uuid NOT NULL,
    mcp_invocation_id uuid,
    tool_name character varying(128) NOT NULL,
    arguments_hash character varying(64) NOT NULL,
    status character varying(24) NOT NULL,
    conflict_count integer DEFAULT 0 NOT NULL,
    last_conflict_code character varying(48),
    last_conflict_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_agent_lineage_invocation_conflicts CHECK ((conflict_count >= 0)),
    CONSTRAINT ck_agent_lineage_invocation_hash CHECK (((arguments_hash)::text ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT ck_agent_lineage_invocation_origin CHECK (((length(btrim((originating_tool_call_id)::text)) > 0) AND (length((originating_tool_call_id)::text) <= 128))),
    CONSTRAINT ck_agent_lineage_invocation_status CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'completed'::character varying, 'ambiguous'::character varying, 'unknown'::character varying, 'failed'::character varying])::text[]))),
    CONSTRAINT ck_agent_lineage_invocation_tool CHECK ((length(btrim((tool_name)::text)) > 0))
);


--
-- Name: agent_principals; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.agent_principals (
    id uuid NOT NULL,
    name text NOT NULL,
    template_id text,
    template_snapshot jsonb,
    created_by_user_id uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    disabled_at timestamp with time zone,
    default_model_provider text,
    default_model_name text,
    allowed_models jsonb,
    context_policy jsonb,
    origin text DEFAULT 'USER'::text NOT NULL,
    preset_id text,
    hooks jsonb,
    delegation_policy jsonb,
    agent_owner_user_id uuid NOT NULL,
    accepts_delegation boolean DEFAULT true NOT NULL,
    data_partition text DEFAULT 'principal'::text NOT NULL,
    content_visibility_policy text DEFAULT 'owner_metadata_only'::text NOT NULL,
    cloned_from_principal_id uuid,
    clone_root_principal_id uuid,
    CONSTRAINT ck_agent_principals_content_visibility_policy CHECK ((content_visibility_policy = ANY (ARRAY['owner_metadata_only'::text, 'owner_content_with_consent'::text, 'owner_content_always'::text, 'break_glass_only'::text]))),
    CONSTRAINT ck_agent_principals_data_partition CHECK ((data_partition = ANY (ARRAY['principal'::text, 'acting_user'::text, 'workspace'::text]))),
    CONSTRAINT ck_agent_principals_origin CHECK ((origin = ANY (ARRAY['USER'::text, 'SYSTEM_PRESET'::text]))),
    CONSTRAINT ck_agent_principals_owner_is_human CHECK ((agent_owner_user_id IS DISTINCT FROM id)),
    CONSTRAINT ck_agent_principals_preset CHECK ((((origin = 'SYSTEM_PRESET'::text) AND (preset_id IS NOT NULL)) OR (origin = 'USER'::text)))
);


--
-- Name: COLUMN agent_principals.accepts_delegation; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.agent_principals.accepts_delegation IS 'task-1889: target-side consent. FALSE refuses a new spawn target before approval parking.';


--
-- Name: agent_run_tokens; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.agent_run_tokens (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    run_id uuid NOT NULL,
    session_id uuid NOT NULL,
    workspace_id uuid,
    agent_principal_id uuid,
    token_hash character(64) NOT NULL,
    issued_at timestamp with time zone DEFAULT now() NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    revoked_at timestamp with time zone,
    issued_by text NOT NULL,
    CONSTRAINT agent_run_tokens_issued_by_check CHECK ((btrim(issued_by) <> ''::text)),
    CONSTRAINT agent_run_tokens_token_hash_check CHECK ((token_hash ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT ck_agent_run_tokens_expiry_after_issue CHECK ((expires_at > issued_at)),
    CONSTRAINT ck_agent_run_tokens_revoke_after_issue CHECK (((revoked_at IS NULL) OR (revoked_at >= issued_at)))
);


--
-- Name: agent_template_presets; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.agent_template_presets (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    scope character varying(32) NOT NULL,
    scope_id uuid,
    preset_id uuid NOT NULL,
    name text NOT NULL,
    permissions jsonb DEFAULT '[]'::jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_agent_template_presets_permissions CHECK ((jsonb_typeof(permissions) = 'array'::text)),
    CONSTRAINT ck_agent_template_presets_scope CHECK (((scope)::text = ANY ((ARRAY['instance'::character varying, 'workspace-default'::character varying, 'user'::character varying, 'workspace'::character varying])::text[])))
);


--
-- Name: agent_templates; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.agent_templates (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    scope character varying(32) NOT NULL,
    scope_id uuid,
    category character varying(32),
    template_kind character varying(64),
    name text NOT NULL,
    description text DEFAULT ''::text NOT NULL,
    persona text,
    system_prompt text NOT NULL,
    model_intent jsonb,
    tool_mode character varying(16) NOT NULL,
    allowed_tools jsonb,
    allowed_skills jsonb,
    hooks jsonb,
    context_policy jsonb,
    delegation_policy jsonb,
    default_grants jsonb DEFAULT '[]'::jsonb NOT NULL,
    preset_id uuid NOT NULL,
    enabled boolean DEFAULT false NOT NULL,
    trigger_subscriptions jsonb,
    version integer DEFAULT 1 NOT NULL,
    status character varying(16) DEFAULT 'active'::character varying NOT NULL,
    created_from character varying(32) DEFAULT 'config-migration'::character varying NOT NULL,
    source_principal_id uuid,
    created_by uuid,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_agent_templates_grants CHECK ((jsonb_typeof(default_grants) = 'array'::text)),
    CONSTRAINT ck_agent_templates_scope CHECK (((scope)::text = ANY ((ARRAY['instance'::character varying, 'workspace-default'::character varying, 'user'::character varying, 'workspace'::character varying])::text[]))),
    CONSTRAINT ck_agent_templates_status CHECK (((status)::text = ANY ((ARRAY['active'::character varying, 'archived'::character varying])::text[]))),
    CONSTRAINT ck_agent_templates_system_category CHECK ((((category IS NULL) AND (template_kind IS NULL)) OR (((category)::text = 'system'::text) AND (template_kind IS NOT NULL)))),
    CONSTRAINT ck_agent_templates_tool_mode CHECK (((tool_mode)::text = ANY ((ARRAY['none'::character varying, 'workspace'::character varying])::text[]))),
    CONSTRAINT ck_agent_templates_version CHECK ((version >= 1))
);


--
-- Name: agent_user_data_consents; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.agent_user_data_consents (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    target_user_id uuid NOT NULL,
    agent_principal_id uuid NOT NULL,
    resource_type character varying(40) NOT NULL,
    resource_id character varying(200) NOT NULL,
    granted_at timestamp with time zone DEFAULT now() NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    revoked_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT agent_user_data_consents_resource_id_check CHECK (((char_length(btrim((resource_id)::text, ' 	
'::text)) >= 1) AND (char_length(btrim((resource_id)::text, ' 	
'::text)) <= 200))),
    CONSTRAINT ck_agent_user_data_consents_expiry CHECK ((expires_at > granted_at)),
    CONSTRAINT ck_agent_user_data_consents_resource_type CHECK (((resource_type)::text = ANY ((ARRAY['memory'::character varying, 'calendar_event'::character varying, 'scratchpad_notebook'::character varying])::text[]))),
    CONSTRAINT ck_agent_user_data_consents_revoked CHECK (((revoked_at IS NULL) OR (revoked_at >= granted_at)))
);


--
-- Name: TABLE agent_user_data_consents; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.agent_user_data_consents IS 'D-2005/task-1998: target-user-owned, per-Agent, per-resource consent with expiry and revocation.';


--
-- Name: announcement_reads; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.announcement_reads (
    announcement_id uuid NOT NULL,
    user_id uuid NOT NULL,
    read_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: announcement_subscriptions; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.announcement_subscriptions (
    user_id uuid NOT NULL,
    channel character varying(16) NOT NULL,
    subscription character varying(16) NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT announcement_subscriptions_channel_check CHECK (((channel)::text = ANY ((ARRAY['broadcast'::character varying, 'discussion'::character varying, 'system'::character varying, 'incident'::character varying])::text[]))),
    CONSTRAINT announcement_subscriptions_subscription_check CHECK (((subscription)::text = ANY ((ARRAY['all'::character varying, 'mentions'::character varying, 'digest'::character varying, 'none'::character varying])::text[])))
);


--
-- Name: TABLE announcement_subscriptions; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.announcement_subscriptions IS 'task-1651: browsing is governed by visibility, never by this table; this table only gates immediate hints';


--
-- Name: announcements; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.announcements (
    id uuid NOT NULL,
    workspace_id uuid,
    channel character varying(16) NOT NULL,
    title character varying(200) NOT NULL,
    body text NOT NULL,
    visibility character varying(16) NOT NULL,
    notify_mode character varying(16) NOT NULL,
    author_id uuid NOT NULL,
    author_type character varying(16) NOT NULL,
    mentions jsonb DEFAULT '[]'::jsonb NOT NULL,
    refs jsonb DEFAULT '[]'::jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT announcements_author_type_check CHECK (((author_type)::text = ANY ((ARRAY['human'::character varying, 'agent'::character varying])::text[]))),
    CONSTRAINT announcements_body_check CHECK ((length(TRIM(BOTH FROM body)) > 0)),
    CONSTRAINT announcements_channel_check CHECK (((channel)::text = ANY ((ARRAY['broadcast'::character varying, 'discussion'::character varying, 'system'::character varying, 'incident'::character varying])::text[]))),
    CONSTRAINT announcements_mentions_check CHECK ((jsonb_typeof(mentions) = 'array'::text)),
    CONSTRAINT announcements_notify_mode_check CHECK (((notify_mode)::text = ANY ((ARRAY['none'::character varying, 'digest'::character varying, 'immediate'::character varying])::text[]))),
    CONSTRAINT announcements_refs_check CHECK ((jsonb_typeof(refs) = 'array'::text)),
    CONSTRAINT announcements_title_check CHECK ((length(TRIM(BOTH FROM title)) > 0)),
    CONSTRAINT announcements_visibility_check CHECK (((visibility)::text = ANY ((ARRAY['private'::character varying, 'workspace'::character varying, 'instance'::character varying])::text[]))),
    CONSTRAINT ck_announcements_workspace_scope CHECK ((((visibility)::text = 'instance'::text) OR (workspace_id IS NOT NULL)))
);


--
-- Name: TABLE announcements; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.announcements IS 'task-1651 collaboration announcements: durable content, not an inbox row';


--
-- Name: COLUMN announcements.visibility; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.announcements.visibility IS 'private = author + mentions; workspace = user binding on workspace_id; instance = all authenticated subjects';


--
-- Name: COLUMN announcements.notify_mode; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.announcements.notify_mode IS 'author intent only; an immediate hint additionally requires a reader subscription of all/mentions';


--
-- Name: approval_history; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.approval_history (
    id uuid NOT NULL,
    request_id uuid NOT NULL,
    run_id uuid,
    session_id uuid,
    sequence bigint NOT NULL,
    event_type character varying(32) NOT NULL,
    from_state character varying(24),
    to_state character varying(24) NOT NULL,
    approved boolean,
    decision_kind character varying(48),
    actor_type character varying(16) NOT NULL,
    payload text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_approval_history_actor CHECK (((actor_type)::text = ANY ((ARRAY['system'::character varying, 'agent'::character varying, 'cp'::character varying, 'user'::character varying, 'answerer'::character varying])::text[]))),
    CONSTRAINT ck_approval_history_event CHECK (((event_type)::text = ANY ((ARRAY['requested'::character varying, 'dispatching'::character varying, 'decided'::character varying, 'expired'::character varying, 'dispatch_unknown'::character varying])::text[])))
);


--
-- Name: approval_requests; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.approval_requests (
    request_id uuid NOT NULL,
    run_id uuid NOT NULL,
    session_id uuid NOT NULL,
    user_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    tool character varying(80) NOT NULL,
    action character varying(512) NOT NULL,
    details text,
    state character varying(24) NOT NULL,
    approved boolean,
    expires_at timestamp with time zone NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    decided_at timestamp with time zone,
    dispatch_error_code character varying(64),
    grant_consumed_at timestamp with time zone,
    arguments_hash character varying(96),
    decision_kind character varying(32),
    policy_summary text,
    mode_at_grant character varying(32),
    policy_revision bigint,
    sandbox_generation integer,
    reuse_scope character varying(16),
    origin character varying(16),
    CONSTRAINT ck_approval_requests_origin CHECK (((origin IS NULL) OR ((origin)::text = ANY ((ARRAY['cp_gate'::character varying, 'agent_relay'::character varying])::text[])))),
    CONSTRAINT ck_approval_requests_reuse_scope CHECK (((reuse_scope IS NULL) OR ((reuse_scope)::text = ANY ((ARRAY['once'::character varying, 'session'::character varying, 'saved'::character varying])::text[])))),
    CONSTRAINT ck_approval_requests_state CHECK (((state)::text = ANY ((ARRAY['pending'::character varying, 'dispatching'::character varying, 'approved'::character varying, 'rejected'::character varying, 'expired'::character varying, 'dispatch_unknown'::character varying])::text[])))
);


--
-- Name: COLUMN approval_requests.origin; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.approval_requests.origin IS 'PLAN-0337: creation provenance — cp_gate = CP policy gate asked for approval, agent_relay = model explicitly requested approval; NULL = legacy row predating this column';


--
-- Name: audit_logs; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.audit_logs (
    id uuid NOT NULL,
    user_id uuid,
    workspace_id uuid,
    action character varying(100) NOT NULL,
    resource_type character varying(50),
    resource_id character varying(36),
    details text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    on_behalf_of_user_id uuid,
    audit_scope character varying(16) DEFAULT 'unattributed'::character varying NOT NULL,
    request_id character varying(128),
    CONSTRAINT ck_audit_logs_scope CHECK (((audit_scope)::text = ANY ((ARRAY['instance'::character varying, 'workspace'::character varying, 'unattributed'::character varying])::text[])))
);


--
-- Name: blob_objects; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.blob_objects (
    id uuid NOT NULL,
    sha256 character(64) NOT NULL,
    size_bytes bigint NOT NULL,
    mime_type character varying(127),
    storage_backend character varying(32) NOT NULL,
    storage_key character varying(512) NOT NULL,
    storage_format smallint DEFAULT 1 NOT NULL,
    status character varying(16) NOT NULL,
    verified_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    storage_root_id character varying(64) DEFAULT 'default'::character varying NOT NULL,
    CONSTRAINT ck_blob_objects_sha256 CHECK ((sha256 ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT ck_blob_objects_size CHECK ((size_bytes >= 0)),
    CONSTRAINT ck_blob_objects_status CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'committed'::character varying, 'missing'::character varying, 'quarantined'::character varying, 'deleted'::character varying])::text[]))),
    CONSTRAINT ck_blob_objects_storage_backend CHECK (((storage_backend)::text = ANY ((ARRAY['local'::character varying, 's3'::character varying, 'r2'::character varying])::text[]))),
    CONSTRAINT ck_blob_objects_storage_format CHECK ((storage_format > 0)),
    CONSTRAINT ck_blob_objects_storage_key CHECK ((((storage_key)::text <> ''::text) AND ((storage_key)::text !~ '(^|/)\.\.(/|$)'::text) AND ((storage_key)::text !~ '\\'::text) AND ("left"((storage_key)::text, 1) <> '/'::text))),
    CONSTRAINT ck_blob_objects_storage_root_id CHECK (((storage_root_id)::text ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$'::text))
);


--
-- Name: TABLE blob_objects; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.blob_objects IS 'Immutable physical bytes deduplicated by SHA-256; CP data plane only';


--
-- Name: COLUMN blob_objects.storage_root_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.blob_objects.storage_root_id IS 'Instance-local stable root id; storage_key is relative to this root';


--
-- Name: calendar_events; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.calendar_events (
    id uuid NOT NULL,
    workspace_id uuid,
    owner_user_id uuid NOT NULL,
    creator_type character varying(16) NOT NULL,
    created_by_user_id uuid,
    created_by_agent_principal_id uuid,
    view_kind character varying(16) NOT NULL,
    status character varying(16) NOT NULL,
    title character varying(200) NOT NULL,
    description text,
    starts_at timestamp with time zone NOT NULL,
    ends_at timestamp with time zone NOT NULL,
    timezone character varying(64) NOT NULL,
    availability character varying(16) NOT NULL,
    disturbance character varying(16) NOT NULL,
    agent_question_policy character varying(16) NOT NULL,
    occurrence_key character varying(200) NOT NULL,
    participants jsonb DEFAULT '[]'::jsonb NOT NULL,
    refs jsonb DEFAULT '[]'::jsonb NOT NULL,
    scheduled_task_id uuid,
    linked_run_id uuid,
    conclusion text,
    actual_source character varying(24),
    confirmed_by_user_id uuid,
    confirmed_at timestamp with time zone,
    preparation_enabled boolean DEFAULT false NOT NULL,
    revision bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    calendar_id uuid NOT NULL,
    visibility_override jsonb,
    subject_user_id uuid,
    CONSTRAINT calendar_events_agent_question_policy_check CHECK (((agent_question_policy)::text = ANY ((ARRAY['allowed'::character varying, 'async_only'::character varying, 'blocked'::character varying])::text[]))),
    CONSTRAINT calendar_events_availability_check CHECK (((availability)::text = ANY ((ARRAY['free'::character varying, 'busy'::character varying, 'tentative'::character varying])::text[]))),
    CONSTRAINT calendar_events_creator_type_check CHECK (((creator_type)::text = ANY ((ARRAY['human'::character varying, 'agent'::character varying])::text[]))),
    CONSTRAINT calendar_events_disturbance_check CHECK (((disturbance)::text = ANY ((ARRAY['silent'::character varying, 'async'::character varying, 'urgent'::character varying, 'live'::character varying])::text[]))),
    CONSTRAINT calendar_events_occurrence_key_check CHECK ((length(TRIM(BOTH FROM occurrence_key)) > 0)),
    CONSTRAINT calendar_events_participants_check CHECK ((jsonb_typeof(participants) = 'array'::text)),
    CONSTRAINT calendar_events_refs_check CHECK ((jsonb_typeof(refs) = 'array'::text)),
    CONSTRAINT calendar_events_status_check CHECK (((status)::text = ANY ((ARRAY['proposed'::character varying, 'accepted'::character varying, 'declined'::character varying, 'cancelled'::character varying, 'confirmed'::character varying])::text[]))),
    CONSTRAINT calendar_events_title_check CHECK ((length(TRIM(BOTH FROM title)) > 0)),
    CONSTRAINT calendar_events_view_kind_check CHECK (((view_kind)::text = ANY ((ARRAY['schedule'::character varying, 'actual'::character varying])::text[]))),
    CONSTRAINT ck_calendar_events_actual_shape CHECK (((((view_kind)::text = 'schedule'::text) AND (actual_source IS NULL) AND (confirmed_by_user_id IS NULL) AND (confirmed_at IS NULL)) OR (((view_kind)::text = 'actual'::text) AND ((actual_source)::text = ANY ((ARRAY['human_confirmed'::character varying, 'agent_reported'::character varying, 'linked_run'::character varying, 'system_observed'::character varying])::text[])) AND (preparation_enabled = false) AND ((((actual_source)::text = 'human_confirmed'::text) AND (confirmed_by_user_id IS NOT NULL) AND (confirmed_at IS NOT NULL)) OR (((actual_source)::text = ANY ((ARRAY['agent_reported'::character varying, 'linked_run'::character varying, 'system_observed'::character varying])::text[])) AND (confirmed_by_user_id IS NULL) AND (confirmed_at IS NULL)))))),
    CONSTRAINT ck_calendar_events_actual_source CHECK (((actual_source IS NULL) OR ((actual_source)::text = ANY ((ARRAY['human_confirmed'::character varying, 'agent_reported'::character varying, 'linked_run'::character varying, 'system_observed'::character varying])::text[])))),
    CONSTRAINT ck_calendar_events_creator_shape CHECK (((((creator_type)::text = 'human'::text) AND (created_by_user_id IS NOT NULL) AND (created_by_agent_principal_id IS NULL)) OR (((creator_type)::text = 'agent'::text) AND (created_by_user_id IS NULL) AND (created_by_agent_principal_id IS NOT NULL)))),
    CONSTRAINT ck_calendar_events_time_order CHECK ((starts_at < ends_at)),
    CONSTRAINT ck_calendar_events_view_status CHECK (((((view_kind)::text = 'schedule'::text) AND ((status)::text = ANY ((ARRAY['proposed'::character varying, 'accepted'::character varying, 'declined'::character varying, 'cancelled'::character varying])::text[]))) OR (((view_kind)::text = 'actual'::text) AND ((status)::text = 'confirmed'::text)))),
    CONSTRAINT ck_calendar_events_visibility_override CHECK (((visibility_override IS NULL) OR (jsonb_typeof(visibility_override) = 'object'::text)))
);


--
-- Name: TABLE calendar_events; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.calendar_events IS 'task-1650 human-owned calendar occurrence; not a scheduled_tasks row';


--
-- Name: COLUMN calendar_events.availability; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.calendar_events.availability IS 'free/busy/tentative; independent from disturbance and agent_question_policy';


--
-- Name: COLUMN calendar_events.disturbance; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.calendar_events.disturbance IS 'silent/async/urgent/live; how this occurrence may interrupt its owner';


--
-- Name: COLUMN calendar_events.agent_question_policy; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.calendar_events.agent_question_policy IS 'allowed/async_only/blocked; whether an Agent may ask during this occurrence';


--
-- Name: COLUMN calendar_events.occurrence_key; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.calendar_events.occurrence_key IS 'stable occurrence identity for task-1693 reminder dedupe; reschedule keeps this value';


--
-- Name: COLUMN calendar_events.actual_source; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.calendar_events.actual_source IS 'trust label; human_confirmed alone requires confirmed_by_user_id+confirmed_at';


--
-- Name: COLUMN calendar_events.calendar_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.calendar_events.calendar_id IS 'required calendar identity; event owner_user_id remains the time owner';


--
-- Name: COLUMN calendar_events.subject_user_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.calendar_events.subject_user_id IS 'task-1920 user-data partition; non-null marks an acting-user Agent row for that human';


--
-- Name: calendar_reminder_configs; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.calendar_reminder_configs (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    calendar_event_id uuid NOT NULL,
    occurrence_key character varying(200) NOT NULL,
    offset_sec integer NOT NULL,
    scheduled_task_id uuid NOT NULL,
    subscription_id uuid NOT NULL,
    preparation_enabled boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT calendar_reminder_configs_offset_sec_check CHECK (((offset_sec >= 0) AND (offset_sec <= 604800))),
    CONSTRAINT ck_calendar_reminder_configs_occurrence CHECK ((length(TRIM(BOTH FROM occurrence_key)) > 0))
);


--
-- Name: TABLE calendar_reminder_configs; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.calendar_reminder_configs IS 'task-1705: calendar occurrence reminder config; occurrence is trigger_schedule_occurrences';


--
-- Name: COLUMN calendar_reminder_configs.scheduled_task_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.calendar_reminder_configs.scheduled_task_id IS 'time-source projection only; never a copy of the calendar business row';


--
-- Name: COLUMN calendar_reminder_configs.subscription_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.calendar_reminder_configs.subscription_id IS 'fixed notify_human(participants) subscription for this reminder offset';


--
-- Name: calendars; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.calendars (
    id uuid NOT NULL,
    owner_principal_kind character varying(16) NOT NULL,
    owner_principal_id uuid NOT NULL,
    workspace_id uuid,
    name character varying(200) NOT NULL,
    timezone character varying(64) NOT NULL,
    visibility_default jsonb NOT NULL,
    status character varying(16) DEFAULT 'active'::character varying NOT NULL,
    is_default boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT calendars_name_check CHECK ((length(TRIM(BOTH FROM name)) > 0)),
    CONSTRAINT calendars_owner_principal_kind_check CHECK (((owner_principal_kind)::text = ANY ((ARRAY['human'::character varying, 'agent'::character varying])::text[]))),
    CONSTRAINT calendars_status_check CHECK (((status)::text = ANY ((ARRAY['active'::character varying, 'archived'::character varying])::text[]))),
    CONSTRAINT calendars_visibility_default_check CHECK ((jsonb_typeof(visibility_default) = 'object'::text))
);


--
-- Name: TABLE calendars; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.calendars IS 'task-1856 identity-bearing calendar; workspace_id is scope/filter only, not ownership';


--
-- Name: COLUMN calendars.visibility_default; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.calendars.visibility_default IS 'three axes: time visibility, detail fields, management; audiences are explicit';


--
-- Name: chat_run_child_joins; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.chat_run_child_joins (
    workspace_id uuid NOT NULL,
    parent_run_id uuid NOT NULL,
    child_run_id uuid NOT NULL,
    tool_call_id uuid NOT NULL,
    state character varying(16) DEFAULT 'waiting'::character varying NOT NULL,
    terminal_status character varying(16),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    joined_at timestamp with time zone,
    CONSTRAINT ck_chat_run_child_joins_joined_at CHECK ((((state)::text = 'joined'::text) = (joined_at IS NOT NULL))),
    CONSTRAINT ck_chat_run_child_joins_state CHECK (((state)::text = ANY ((ARRAY['waiting'::character varying, 'joined'::character varying])::text[])))
);


--
-- Name: chat_run_grants; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.chat_run_grants (
    run_id uuid NOT NULL,
    session_id uuid NOT NULL,
    revision bigint NOT NULL,
    grant_document jsonb NOT NULL,
    frozen_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_chat_run_grants_document CHECK ((jsonb_typeof(grant_document) = 'object'::text))
);


--
-- Name: TABLE chat_run_grants; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.chat_run_grants IS 'task-2207: the grant document frozen at admission; runtime reads this, never the live Session';


--
-- Name: chat_run_guidance; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.chat_run_guidance (
    id uuid NOT NULL,
    session_id uuid NOT NULL,
    run_id uuid NOT NULL,
    branch_id uuid NOT NULL,
    source_kind character varying(16) NOT NULL,
    author_principal_id uuid NOT NULL,
    body_markdown text NOT NULL,
    sequence bigint NOT NULL,
    status character varying(24) DEFAULT 'pending'::character varying NOT NULL,
    idempotency_key character varying(128) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    consumed_at timestamp with time zone,
    terminal_expired_at timestamp with time zone,
    CONSTRAINT ck_chat_run_guidance_body_length CHECK ((char_length(body_markdown) <= 8000)),
    CONSTRAINT ck_chat_run_guidance_source_kind CHECK (((source_kind)::text = 'user'::text)),
    CONSTRAINT ck_chat_run_guidance_status CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'consumed'::character varying, 'terminal_expired'::character varying])::text[])))
);


--
-- Name: chat_run_history; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.chat_run_history (
    id uuid NOT NULL,
    run_id uuid NOT NULL,
    session_id uuid NOT NULL,
    sequence bigint NOT NULL,
    event_type character varying(24) NOT NULL,
    source character varying(24) NOT NULL,
    actor_type character varying(16) NOT NULL,
    from_status character varying(24),
    to_status character varying(24) NOT NULL,
    terminal_outcome character varying(24),
    error_code character varying(64),
    payload text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_chat_run_history_actor CHECK (((actor_type)::text = ANY ((ARRAY['system'::character varying, 'user'::character varying, 'cp'::character varying])::text[]))),
    CONSTRAINT ck_chat_run_history_event CHECK (((event_type)::text = ANY ((ARRAY['terminal'::character varying, 'cancel'::character varying, 'recovery'::character varying, 'restore'::character varying])::text[]))),
    CONSTRAINT ck_chat_run_history_source CHECK (((source)::text = ANY ((ARRAY['stream'::character varying, 'cancellation'::character varying, 'reconciliation'::character varying, 'recovery'::character varying])::text[])))
);


--
-- Name: chat_run_provider_requests; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.chat_run_provider_requests (
    run_id uuid NOT NULL,
    dispatch_attempt integer DEFAULT 1 NOT NULL,
    provider_step integer DEFAULT 1 NOT NULL,
    api_type_id character varying(64) NOT NULL,
    api_type_version integer,
    model character varying(255) NOT NULL,
    message_count integer NOT NULL,
    tool_count integer NOT NULL,
    bytes_total bigint NOT NULL,
    role_histogram jsonb DEFAULT '{}'::jsonb NOT NULL,
    system_sources jsonb DEFAULT '{}'::jsonb NOT NULL,
    fingerprint jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    tier character varying(16) DEFAULT 'metadata'::character varying NOT NULL,
    http_status integer,
    streamed boolean,
    finish_reason character varying(64),
    ttft_ms integer,
    total_ms integer,
    request_sha256 character varying(64),
    request_bytes bigint,
    request_body bytea,
    response_sha256 character varying(64),
    response_bytes bigint,
    response_body bytea,
    error_sha256 character varying(64),
    error_bytes bigint,
    error_body bytea,
    cache_read_input_tokens bigint,
    cache_write_input_tokens bigint,
    request_params jsonb,
    tool_surface jsonb,
    provider_audit jsonb DEFAULT '{}'::jsonb NOT NULL
);


--
-- Name: TABLE chat_run_provider_requests; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.chat_run_provider_requests IS 'PLAN-0679: per-run final provider-request fingerprint (six-layer sha256 summary, zero prompt content). Write-once: INSERT ... ON CONFLICT (run_id) DO NOTHING. Row absence = read-side not_captured.';


--
-- Name: COLUMN chat_run_provider_requests.fingerprint; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_run_provider_requests.fingerprint IS 'PLAN-0679: {"algo":"sha256","dispatchAttempt":1,"providerStep":1,"layers":{...},"outbound":{hash,bytes}}. Only hashes/counts/bytes and configuration key names; never prompt content (design D5).';


--
-- Name: COLUMN chat_run_provider_requests.request_body; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_run_provider_requests.request_body IS 'Verbatim request wire bytes (providerAudit=full); NULL means not captured, never empty.';


--
-- Name: COLUMN chat_run_provider_requests.response_body; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_run_provider_requests.response_body IS 'Verbatim response bytes/SSE stream (providerAudit=full); NULL means not captured.';


--
-- Name: COLUMN chat_run_provider_requests.cache_read_input_tokens; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_run_provider_requests.cache_read_input_tokens IS 'Provider-reported cache hit tokens; NULL when the provider reported none (never 0 as a stand-in).';


--
-- Name: COLUMN chat_run_provider_requests.provider_audit; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_run_provider_requests.provider_audit IS 'Audit block as emitted by the Agent (tier/status/timings/finishReason/params/tool surface).';


--
-- Name: chat_run_transport_attempts; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.chat_run_transport_attempts (
    attempt_id uuid NOT NULL,
    run_id uuid NOT NULL,
    session_id uuid NOT NULL,
    seq bigint NOT NULL,
    status character varying(16) NOT NULL,
    outcome character varying(16),
    started_at timestamp with time zone NOT NULL,
    ended_at timestamp with time zone,
    duration_ms bigint,
    error_code character varying(64),
    provider_http_status integer,
    first_chunk_ms bigint,
    chunk_count bigint,
    last_progress_stage character varying(32),
    last_progress_elapsed_ms bigint,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_chat_run_transport_attempts_error_source CHECK (((error_code IS NULL) OR (provider_http_status IS NULL))),
    CONSTRAINT ck_chat_run_transport_attempts_lifecycle CHECK (((((status)::text = 'running'::text) AND (outcome IS NULL) AND (ended_at IS NULL)) OR (((status)::text = 'terminal'::text) AND (outcome IS NOT NULL) AND (ended_at IS NOT NULL)))),
    CONSTRAINT ck_chat_run_transport_attempts_nonnegative_metrics CHECK ((((duration_ms IS NULL) OR (duration_ms >= 0)) AND ((first_chunk_ms IS NULL) OR (first_chunk_ms >= 0)) AND ((chunk_count IS NULL) OR (chunk_count >= 0)))),
    CONSTRAINT ck_chat_run_transport_attempts_outcome CHECK (((outcome IS NULL) OR ((outcome)::text = ANY ((ARRAY['success'::character varying, 'error'::character varying, 'timeout'::character varying, 'aborted'::character varying, 'partial'::character varying])::text[])))),
    CONSTRAINT ck_chat_run_transport_attempts_progress_elapsed CHECK (((last_progress_elapsed_ms IS NULL) OR (last_progress_elapsed_ms >= 0))),
    CONSTRAINT ck_chat_run_transport_attempts_progress_pair CHECK ((((last_progress_stage IS NULL) AND (last_progress_elapsed_ms IS NULL)) OR ((last_progress_stage IS NOT NULL) AND (last_progress_elapsed_ms IS NOT NULL)))),
    CONSTRAINT ck_chat_run_transport_attempts_progress_stage CHECK (((last_progress_stage IS NULL) OR ((last_progress_stage)::text = ANY ((ARRAY['attempt_started'::character varying, 'first_chunk'::character varying, 'streaming'::character varying, 'attempt_finished'::character varying])::text[])))),
    CONSTRAINT ck_chat_run_transport_attempts_seq CHECK ((seq >= 1)),
    CONSTRAINT ck_chat_run_transport_attempts_status CHECK (((status)::text = ANY ((ARRAY['running'::character varying, 'terminal'::character varying])::text[])))
);


--
-- Name: chat_runs; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.chat_runs (
    id uuid NOT NULL,
    session_id uuid NOT NULL,
    user_id uuid NOT NULL,
    workspace_id uuid,
    idempotency_key character varying(128) NOT NULL,
    request_hash character varying(64) NOT NULL,
    provider character varying(50),
    model character varying(100),
    provider_connection_id uuid,
    connection_revision bigint,
    tool_mode character varying(20) DEFAULT 'none'::character varying NOT NULL,
    user_message_id uuid,
    assistant_message_id uuid,
    status character varying(24) NOT NULL,
    terminal_outcome character varying(24),
    error_code character varying(64),
    error_detail text,
    token_count integer DEFAULT 0 NOT NULL,
    assistant_chars integer DEFAULT 0 NOT NULL,
    lease_owner character varying(80),
    lease_expires_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    origin character varying(24) NOT NULL,
    branch_id uuid NOT NULL,
    terminal_at timestamp with time zone,
    context_template_snapshot jsonb DEFAULT '{}'::jsonb NOT NULL,
    waiting_on_run_id uuid,
    waiting_tool_call_id uuid,
    continuation_source_run_id uuid,
    continuation_lineage_id uuid,
    continuation_thread_id uuid,
    continuation_checkpoint_id character varying(128),
    continuation_event_sequence bigint,
    continuation_mode character varying(32),
    agent_principal_id uuid,
    trigger_source text DEFAULT 'user'::text NOT NULL,
    skills_snapshot jsonb DEFAULT '{}'::jsonb NOT NULL,
    parent_run_id uuid,
    context_fingerprint jsonb,
    context_truncation jsonb,
    plugin_snapshot jsonb DEFAULT '{}'::jsonb NOT NULL,
    budget_consumed bigint,
    awaiting_child_run_id uuid,
    awaiting_child_tool_call_id uuid,
    config_snapshot jsonb DEFAULT '{}'::jsonb NOT NULL,
    permission_snapshot jsonb DEFAULT '{}'::jsonb NOT NULL,
    template_version integer,
    model_binding_fingerprint character varying(72),
    trigger_context jsonb,
    rag_context jsonb,
    working_root_id uuid,
    working_root_host_path text,
    working_root_source character varying(24),
    working_root_resolved_at timestamp with time zone,
    CONSTRAINT ck_chat_runs_config_snapshot_object CHECK ((jsonb_typeof(config_snapshot) = 'object'::text)),
    CONSTRAINT ck_chat_runs_context_template_snapshot_object CHECK ((jsonb_typeof(context_template_snapshot) = 'object'::text)),
    CONSTRAINT ck_chat_runs_continuation_provenance CHECK ((((continuation_source_run_id IS NULL) AND (continuation_lineage_id IS NULL) AND (continuation_thread_id IS NULL) AND (continuation_checkpoint_id IS NULL) AND (continuation_event_sequence IS NULL) AND (continuation_mode IS NULL)) OR ((continuation_source_run_id IS NOT NULL) AND (continuation_lineage_id IS NOT NULL) AND (continuation_thread_id IS NOT NULL) AND (continuation_checkpoint_id IS NOT NULL) AND (length(btrim((continuation_checkpoint_id)::text)) > 0) AND (continuation_event_sequence IS NOT NULL) AND (continuation_event_sequence >= 0) AND (continuation_mode IS NOT NULL) AND ((continuation_mode)::text = ANY ((ARRAY['resume_pending'::character varying, 'append_user_turn'::character varying])::text[]))))),
    CONSTRAINT ck_chat_runs_model_binding_fingerprint_shape CHECK (((model_binding_fingerprint IS NULL) OR ((model_binding_fingerprint)::text ~ '^sha256:[0-9a-f]{64}$'::text))),
    CONSTRAINT ck_chat_runs_origin CHECK (((origin)::text = ANY ((ARRAY['user_submission'::character varying, 'spawn'::character varying, 'scheduled'::character varying])::text[]))),
    CONSTRAINT ck_chat_runs_parent_run_not_self CHECK (((parent_run_id IS NULL) OR (parent_run_id <> id))),
    CONSTRAINT ck_chat_runs_permission_snapshot_object CHECK ((jsonb_typeof(permission_snapshot) = 'object'::text)),
    CONSTRAINT ck_chat_runs_template_version_positive CHECK (((template_version IS NULL) OR (template_version > 0))),
    CONSTRAINT ck_chat_runs_trigger_source CHECK ((trigger_source = ANY (ARRAY['user'::text, 'mention'::text, 'schedule'::text, 'judge'::text, 'guard'::text, 'chain'::text]))),
    CONSTRAINT ck_chat_runs_working_root_snapshot CHECK ((((working_root_id IS NULL) AND (working_root_host_path IS NULL) AND (working_root_source IS NULL) AND (working_root_resolved_at IS NULL)) OR ((working_root_id IS NOT NULL) AND (working_root_host_path IS NOT NULL) AND (working_root_source IS NOT NULL) AND (working_root_resolved_at IS NOT NULL)))),
    CONSTRAINT ck_chat_runs_working_root_source CHECK (((working_root_source IS NULL) OR ((working_root_source)::text = ANY ((ARRAY['workspace_default'::character varying, 'session_override'::character varying, 'continuation'::character varying])::text[]))))
);


--
-- Name: COLUMN chat_runs.context_template_snapshot; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.context_template_snapshot IS 'Atomic admission-time copy of the Session-bound Context Template revision; never changes in flight';


--
-- Name: COLUMN chat_runs.skills_snapshot; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.skills_snapshot IS 'PLAN-0628 M2a: skills listing frozen at admission (D28-35). {} = not captured (legacy, D28-40); never means "no skills".';


--
-- Name: COLUMN chat_runs.context_fingerprint; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.context_fingerprint IS 'PLAN-0666: layered sha256 fingerprint of the context assembled at first dispatch. NULL = no document (legacy row -> reason=pre_plan; never dispatched -> reason=not_dispatched). Stored document status is exactly one of ok/disabled/error; not_dispatched is read-side only.';


--
-- Name: COLUMN chat_runs.plugin_snapshot; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.plugin_snapshot IS 'PLAN-0691 T1.6b: session plugin catalog frozen at admission (D-62 "next turn, not this one"). {} = not captured; never means "no plugins".';


--
-- Name: COLUMN chat_runs.config_snapshot; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.config_snapshot IS 'DEV-017 §4: the Session config document frozen at admission (same shape as sessions.config_snapshot); a Session edit after admission never changes this Run';


--
-- Name: COLUMN chat_runs.permission_snapshot; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.permission_snapshot IS 'DEV-017 §4: the permission path frozen at admission (grants + binding atoms + per-hop ceilings); the Run is judged by this, not by live grants';


--
-- Name: COLUMN chat_runs.template_version; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.template_version IS 'DEV-017 §4: the Context Template revision pinned for this Run; a later bump on the Session never reaches an in-flight Run';


--
-- Name: COLUMN chat_runs.model_binding_fingerprint; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.model_binding_fingerprint IS 'DEV-017 §4: sha256 over (providerConnectionId, connectionRevision, provider, model); API_TYPE_REBIND_REQUIRED compares against this value only';


--
-- Name: COLUMN chat_runs.trigger_context; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.trigger_context IS 'D-1980: {rootEventId, causationEventId, automationDepth} for an automation-created run';


--
-- Name: COLUMN chat_runs.rag_context; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.rag_context IS 'task-1731: CP-frozen RAG retrieval (version/workspace/profile/state/matches/text); NULL means not captured';


--
-- Name: COLUMN chat_runs.working_root_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.working_root_id IS 'task-2088 working root frozen at Run admission; continuation copies the parent value.';


--
-- Name: COLUMN chat_runs.working_root_host_path; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.working_root_host_path IS 'task-2088 CP-private audit snapshot of the frozen working root path; never model wire.';


--
-- Name: COLUMN chat_runs.working_root_source; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.chat_runs.working_root_source IS 'task-2088 workspace_default | session_override | continuation.';


--
-- Name: collab_decisions; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.collab_decisions (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    project_key character varying(80),
    title character varying(200) NOT NULL,
    summary text NOT NULL,
    status character varying(16) NOT NULL,
    visibility character varying(16) NOT NULL,
    decided_by uuid,
    decided_by_type character varying(16),
    decided_at timestamp with time zone,
    replaces jsonb DEFAULT '[]'::jsonb NOT NULL,
    revisit_when timestamp with time zone,
    defer_until timestamp with time zone,
    refs jsonb DEFAULT '[]'::jsonb NOT NULL,
    evidence jsonb DEFAULT '[]'::jsonb NOT NULL,
    options_considered jsonb DEFAULT '[]'::jsonb NOT NULL,
    created_by uuid NOT NULL,
    created_by_type character varying(16) NOT NULL,
    void_reason text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_collab_decisions_decided CHECK (((((status)::text = 'proposed'::text) AND (decided_by IS NULL) AND (decided_by_type IS NULL) AND (decided_at IS NULL)) OR (((status)::text = ANY ((ARRAY['effective'::character varying, 'voided'::character varying])::text[])) AND (decided_by IS NOT NULL) AND ((decided_by_type)::text = 'human'::text) AND (decided_at IS NOT NULL)))),
    CONSTRAINT collab_decisions_created_by_type_check CHECK (((created_by_type)::text = ANY ((ARRAY['human'::character varying, 'agent'::character varying])::text[]))),
    CONSTRAINT collab_decisions_decided_by_type_check CHECK (((decided_by_type IS NULL) OR ((decided_by_type)::text = ANY ((ARRAY['human'::character varying, 'agent'::character varying])::text[])))),
    CONSTRAINT collab_decisions_evidence_check CHECK ((jsonb_typeof(evidence) = 'array'::text)),
    CONSTRAINT collab_decisions_options_considered_check CHECK ((jsonb_typeof(options_considered) = 'array'::text)),
    CONSTRAINT collab_decisions_refs_check CHECK ((jsonb_typeof(refs) = 'array'::text)),
    CONSTRAINT collab_decisions_replaces_check CHECK ((jsonb_typeof(replaces) = 'array'::text)),
    CONSTRAINT collab_decisions_status_check CHECK (((status)::text = ANY ((ARRAY['proposed'::character varying, 'effective'::character varying, 'voided'::character varying])::text[]))),
    CONSTRAINT collab_decisions_summary_check CHECK ((length(TRIM(BOTH FROM summary)) > 0)),
    CONSTRAINT collab_decisions_title_check CHECK ((length(TRIM(BOTH FROM title)) > 0)),
    CONSTRAINT collab_decisions_visibility_check CHECK (((visibility)::text = ANY ((ARRAY['private'::character varying, 'workspace'::character varying])::text[])))
);


--
-- Name: TABLE collab_decisions; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.collab_decisions IS 'task-1652 product decision record; superseded is derived, never stored';


--
-- Name: COLUMN collab_decisions.visibility; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.collab_decisions.visibility IS 'private is creator-only; workspace is visible to every caller who can reach the workspace';


--
-- Name: COLUMN collab_decisions.replaces; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.collab_decisions.replaces IS 'new-row declaration of replaced effective decisions; old rows are immutable';


--
-- Name: COLUMN collab_decisions.refs; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.collab_decisions.refs IS 'association only: task/session/run/calendar/announcement/commit/file';


--
-- Name: config; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.config (
    id uuid NOT NULL,
    layer character varying(24) NOT NULL,
    domain character varying(32) NOT NULL,
    config_key character varying(64) NOT NULL,
    config_value text,
    updated_by character varying(64),
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    user_id uuid,
    workspace_id uuid,
    CONSTRAINT ck_config_layer CHECK (((layer)::text = ANY ((ARRAY['instance'::character varying, 'workspace'::character varying, 'workspace-default'::character varying, 'user'::character varying])::text[]))),
    CONSTRAINT ck_config_scope_binding CHECK (((((layer)::text = 'instance'::text) AND (user_id IS NULL) AND (workspace_id IS NULL)) OR (((layer)::text = 'workspace-default'::text) AND (user_id IS NULL) AND (workspace_id IS NULL)) OR (((layer)::text = 'user'::text) AND (user_id IS NOT NULL) AND (workspace_id IS NULL)) OR (((layer)::text = 'workspace'::text) AND (workspace_id IS NOT NULL) AND (user_id IS NULL))))
);


--
-- Name: config_audit; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.config_audit (
    id uuid NOT NULL,
    config_id uuid,
    environment character varying(64),
    layer character varying(24),
    domain character varying(32),
    config_key character varying(64),
    old_value text,
    new_value text,
    changed_by character varying(64),
    changed_at timestamp with time zone DEFAULT now() NOT NULL,
    atom_source character varying(24),
    CONSTRAINT ck_config_audit_atom_source CHECK (((atom_source IS NULL) OR ((atom_source)::text = ANY ((ARRAY['i1'::character varying, 'w1'::character varying, 'h1'::character varying])::text[]))))
);


--
-- Name: COLUMN config_audit.atom_source; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.config_audit.atom_source IS '
Three doors, one value each, all atom-gated: i1 = PUT /api/v1/config/instance/{domain} behind WRITE_INSTANCE_CONTENT; w1 = PUT /api/v1/config/workspace-default/{domain} behind MANAGE_WORKSPACE_DEFAULT_CONFIG; h1 = PUT /api/v1/config/workspace/{domain} behind the in-body holdsWorkspaceAtom(WRITE_WORKSPACE_CONTENT, workspaceId) check.
NULL means no capability gate was involved, and only three producers qualify: the user-layer save (PUT /api/v1/config/user/{domain}, isAuthenticated() only -- the design-ok case of D-1028), the internal template writers, and Flyway-seeded rows.
Widening this domain is a one-line migration: add the door''s short id here and to ConfigController''s DOOR_* constants in the same change.
';


--
-- Name: config_keys; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.config_keys (
    key character varying(200) NOT NULL,
    type character varying(32) NOT NULL,
    "default" jsonb,
    "constraint" jsonb DEFAULT '{}'::jsonb NOT NULL,
    layers text[] NOT NULL,
    lockable boolean NOT NULL,
    explicit_only boolean NOT NULL,
    session_surface boolean DEFAULT false NOT NULL,
    session_overridable boolean DEFAULT false NOT NULL,
    CONSTRAINT ck_config_keys_layers CHECK ((layers <@ ARRAY['instance'::text, 'user'::text, 'workspace'::text, 'workspace-default'::text])),
    CONSTRAINT ck_config_keys_type CHECK (((type)::text = ANY ((ARRAY['string'::character varying, 'int'::character varying, 'number'::character varying, 'bool'::character varying, 'enum'::character varying, 'json'::character varying, 'array'::character varying, 'secret-ref'::character varying])::text[])))
);


--
-- Name: TABLE config_keys; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.config_keys IS 'task-1519 declaration table; task-1862 classifies scalar/collection, whole-unit, guardrail and session-only inheritance';


--
-- Name: COLUMN config_keys.session_surface; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.config_keys.session_surface IS 'task-1859: run-relevant key included in sessions.config_snapshot';


--
-- Name: COLUMN config_keys.session_overridable; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.config_keys.session_overridable IS 'task-1859: a Session may keep a desired value; instance-only guardrails stay read-only';


--
-- Name: config_layer_bounds; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.config_layer_bounds (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    layer character varying(24) NOT NULL,
    scope_id text DEFAULT '-'::text NOT NULL,
    config_key character varying(200) NOT NULL,
    min_value numeric,
    max_value numeric,
    enum_values text[],
    allowlist text[],
    pattern text,
    mode character varying(16) DEFAULT 'reject'::character varying NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    updated_by character varying(64),
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_config_layer_bounds_layer CHECK (((layer)::text = ANY ((ARRAY['instance'::character varying, 'user'::character varying, 'workspace-default'::character varying, 'workspace'::character varying])::text[]))),
    CONSTRAINT ck_config_layer_bounds_mode CHECK (((mode)::text = ANY ((ARRAY['reject'::character varying, 'clamp'::character varying])::text[]))),
    CONSTRAINT ck_config_layer_bounds_range CHECK (((min_value IS NULL) OR (max_value IS NULL) OR (min_value <= max_value)))
);


--
-- Name: TABLE config_layer_bounds; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.config_layer_bounds IS 'task-1859: per-layer narrowing bounds; effective = declaration constraint AND all applicable layer bounds';


--
-- Name: COLUMN config_layer_bounds.scope_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.config_layer_bounds.scope_id IS 'instance/workspace-default use ''-'', user uses the user id, workspace uses the workspace id';


--
-- Name: config_locks; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.config_locks (
    id uuid NOT NULL,
    domain character varying(32) NOT NULL,
    config_key character varying(64) NOT NULL,
    mode character varying(16) NOT NULL,
    reason character varying(200) NOT NULL,
    updated_by character varying(64) NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_config_locks_mode CHECK (((mode)::text = ANY ((ARRAY['enforce_value'::character varying, 'write_guard'::character varying])::text[])))
);


--
-- Name: context_events; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.context_events (
    id uuid NOT NULL,
    session_id uuid NOT NULL,
    workspace_id uuid,
    user_id uuid NOT NULL,
    event_type character varying(50) NOT NULL,
    sequence bigint NOT NULL,
    payload jsonb DEFAULT '{}'::jsonb NOT NULL,
    correlation_id character varying(36),
    causation_id character varying(36),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    branch_id uuid
);


--
-- Name: context_projections; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.context_projections (
    id uuid NOT NULL,
    session_id uuid NOT NULL,
    workspace_id uuid,
    user_id uuid NOT NULL,
    projection_type character varying(50) DEFAULT 'agent_context'::character varying NOT NULL,
    latest_sequence bigint DEFAULT 0 NOT NULL,
    payload jsonb DEFAULT '{}'::jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    branch_id uuid NOT NULL
);


--
-- Name: context_source_hashes; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.context_source_hashes (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    source_key character varying(255) NOT NULL,
    hash character varying(64) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    root_id uuid NOT NULL
);


--
-- Name: COLUMN context_source_hashes.root_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.context_source_hashes.root_id IS 'Declared workspace root whose source read produced this hash; no primary-root fallback.';


--
-- Name: conversation_threads; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.conversation_threads (
    id uuid NOT NULL,
    scope_type character varying(16) NOT NULL,
    scope_id uuid NOT NULL,
    created_by_user_id uuid NOT NULL,
    title character varying(255),
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT conversation_threads_scope_type_check CHECK (((scope_type)::text = ANY ((ARRAY['user'::character varying, 'agent'::character varying, 'workspace'::character varying])::text[])))
);


--
-- Name: TABLE conversation_threads; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.conversation_threads IS 'PLAN-0646 MVP: one communication line; scope_type in user|agent|workspace, scope_id polymorphic (no FK).';


--
-- Name: credential_events; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.credential_events (
    id uuid NOT NULL,
    credential_id uuid NOT NULL,
    event_type character varying(32) NOT NULL,
    actor character varying(64) NOT NULL,
    owner_type character varying(16) NOT NULL,
    owner_id uuid,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_credential_events_owner_pairing CHECK (((((owner_type)::text = 'INSTANCE'::text) AND (owner_id IS NULL)) OR (((owner_type)::text <> 'INSTANCE'::text) AND (owner_id IS NOT NULL)))),
    CONSTRAINT ck_credential_events_type CHECK (((event_type)::text = ANY ((ARRAY['created'::character varying, 'replaced'::character varying, 'deleted'::character varying, 'lease_issued'::character varying, 'lease_redeemed'::character varying, 'revealed'::character varying])::text[])))
);


--
-- Name: credential_leases; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.credential_leases (
    id uuid NOT NULL,
    lease_hash character varying(64) NOT NULL,
    credential_id uuid NOT NULL,
    principal_id uuid NOT NULL,
    session_id uuid NOT NULL,
    run_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    expected_revision integer NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    redeemed_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_credential_leases_revision CHECK ((expected_revision >= 1))
);


--
-- Name: credentials; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.credentials (
    id uuid NOT NULL,
    owner_type character varying(16) NOT NULL,
    owner_id uuid,
    label character varying(128) NOT NULL,
    kind character varying(16) NOT NULL,
    delivery_tier character varying(16) NOT NULL,
    status character varying(16) NOT NULL,
    revision integer DEFAULT 1 NOT NULL,
    secret_ciphertext text NOT NULL,
    fingerprint character varying(64) NOT NULL,
    key_version character varying(16) NOT NULL,
    created_by uuid,
    replaced_at timestamp with time zone,
    rotated_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    deleted_at timestamp with time zone,
    aad_version smallint DEFAULT 2 NOT NULL,
    fingerprint_version character varying(32) DEFAULT 'sha256'::character varying NOT NULL,
    CONSTRAINT ck_credentials_aad_version CHECK ((aad_version = 2)),
    CONSTRAINT ck_credentials_delivery_tier CHECK (((delivery_tier)::text = ANY ((ARRAY['lease'::character varying, 'reveal'::character varying])::text[]))),
    CONSTRAINT ck_credentials_fingerprint_version CHECK (((fingerprint_version)::text = ANY ((ARRAY['sha256'::character varying, 'hmac-sha256-v1'::character varying])::text[]))),
    CONSTRAINT ck_credentials_kind CHECK (((kind)::text = ANY ((ARRAY['token'::character varying, 'key_pair'::character varying])::text[]))),
    CONSTRAINT ck_credentials_owner_pairing CHECK (((((owner_type)::text = 'INSTANCE'::text) AND (owner_id IS NULL)) OR (((owner_type)::text <> 'INSTANCE'::text) AND (owner_id IS NOT NULL)))),
    CONSTRAINT ck_credentials_owner_type CHECK (((owner_type)::text = ANY ((ARRAY['USER'::character varying, 'WORKSPACE'::character varying, 'INSTANCE'::character varying])::text[]))),
    CONSTRAINT ck_credentials_revision CHECK ((revision >= 1)),
    CONSTRAINT ck_credentials_status CHECK (((status)::text = ANY ((ARRAY['active'::character varying, 'disabled'::character varying])::text[])))
);


--
-- Name: decision_guard_profiles; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.decision_guard_profiles (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    owner_user_id uuid NOT NULL,
    principal_id uuid NOT NULL,
    scope character varying(16) NOT NULL,
    preferences_json jsonb DEFAULT '{}'::jsonb NOT NULL,
    confidence numeric(3,2) DEFAULT 0.00 NOT NULL,
    delegate_action_class character varying(64) DEFAULT 'read,write'::character varying NOT NULL,
    grant_ref character varying(200),
    enabled boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_decision_guard_profiles_confidence CHECK (((confidence >= (0)::numeric) AND (confidence <= (1)::numeric))),
    CONSTRAINT ck_decision_guard_profiles_delegate_action_class CHECK (((char_length(btrim((delegate_action_class)::text, ' 	
'::text)) >= 1) AND (char_length(btrim((delegate_action_class)::text, ' 	
'::text)) <= 64))),
    CONSTRAINT ck_decision_guard_profiles_grant_ref CHECK (((grant_ref IS NULL) OR ((char_length(btrim((grant_ref)::text, ' 	
'::text)) >= 1) AND (char_length(btrim((grant_ref)::text, ' 	
'::text)) <= 200)))),
    CONSTRAINT ck_decision_guard_profiles_preferences CHECK ((jsonb_typeof(preferences_json) = 'object'::text)),
    CONSTRAINT ck_decision_guard_profiles_scope CHECK (((scope)::text = 'personal'::text))
);


--
-- Name: TABLE decision_guard_profiles; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.decision_guard_profiles IS 'task-1913: per-user decision-guard profile. The profile belongs to the user; the executor principal may be replaced.';


--
-- Name: COLUMN decision_guard_profiles.owner_user_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.decision_guard_profiles.owner_user_id IS 'task-1913: the user whose decisions this guard may take (the "user:<id>" in DECIDE_ON_BEHALF).';


--
-- Name: COLUMN decision_guard_profiles.confidence; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.decision_guard_profiles.confidence IS 'task-1913: observed guard confidence in [0,1]; the default 0.00 fails the guard threshold until calibrated.';


--
-- Name: COLUMN decision_guard_profiles.delegate_action_class; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.decision_guard_profiles.delegate_action_class IS 'task-1913: comma-separated action classes the user lets this guard decide; only read/write can ever be honoured.';


--
-- Name: COLUMN decision_guard_profiles.grant_ref; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.decision_guard_profiles.grant_ref IS 'task-1913: the explicit grant this profile relies on (DECIDE_ON_BEHALF subscription id or an equivalent durable ref); NULL = no grant.';


--
-- Name: COLUMN decision_guard_profiles.enabled; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.decision_guard_profiles.enabled IS 'task-1913: explicit switch; a missing or disabled profile can never answer for the user.';


--
-- Name: decision_records; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.decision_records (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    principal_id uuid NOT NULL,
    on_behalf_of_user_id uuid NOT NULL,
    subject_kind character varying(32) NOT NULL,
    subject_id character varying(200) NOT NULL,
    outcome character varying(16) NOT NULL,
    confidence numeric(3,2) NOT NULL,
    reversible boolean NOT NULL,
    basis_refs jsonb DEFAULT '[]'::jsonb NOT NULL,
    reason character varying(500),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_decision_records_basis_refs CHECK ((jsonb_typeof(basis_refs) = 'array'::text)),
    CONSTRAINT ck_decision_records_confidence CHECK (((confidence >= (0)::numeric) AND (confidence <= (1)::numeric))),
    CONSTRAINT ck_decision_records_outcome CHECK (((outcome)::text = ANY ((ARRAY['allow'::character varying, 'deny'::character varying, 'defer'::character varying])::text[]))),
    CONSTRAINT ck_decision_records_reason CHECK (((reason IS NULL) OR ((char_length(btrim((reason)::text, ' 	
'::text)) >= 1) AND (char_length(btrim((reason)::text, ' 	
'::text)) <= 500)))),
    CONSTRAINT ck_decision_records_subject_id CHECK (((char_length(btrim((subject_id)::text, ' 	
'::text)) >= 1) AND (char_length(btrim((subject_id)::text, ' 	
'::text)) <= 200))),
    CONSTRAINT ck_decision_records_subject_kind CHECK (((subject_kind)::text = ANY ((ARRAY['approval'::character varying, 'user_question'::character varying])::text[])))
);


--
-- Name: TABLE decision_records; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.decision_records IS 'task-1913: append-only audit of delegated decisions; every row names the represented user, the subject and its basis.';


--
-- Name: COLUMN decision_records.on_behalf_of_user_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.decision_records.on_behalf_of_user_id IS 'task-1913: the user the guard represented; never a client-supplied value.';


--
-- Name: COLUMN decision_records.basis_refs; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.decision_records.basis_refs IS 'task-1913: ordered basis references (grant, profile, policy) as a JSON array; never the raw ask body.';


--
-- Name: document_chunks; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.document_chunks (
    id uuid NOT NULL,
    content text NOT NULL,
    embedding public.vector(768) NOT NULL,
    metadata jsonb DEFAULT '{}'::jsonb NOT NULL,
    workspace_id uuid NOT NULL,
    connection_owner_type character varying(16) NOT NULL,
    connection_owner_id text NOT NULL,
    provider_connection_id uuid NOT NULL,
    api_type_id text NOT NULL,
    api_type_version integer NOT NULL,
    model_id text NOT NULL,
    dimension integer NOT NULL,
    doc_id uuid NOT NULL,
    filename text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_document_chunks_dimension CHECK ((dimension = 768)),
    CONSTRAINT ck_document_chunks_owner_type CHECK (((connection_owner_type)::text = ANY ((ARRAY['WORKSPACE'::character varying, 'USER'::character varying, 'INSTANCE'::character varying])::text[]))),
    CONSTRAINT ck_document_chunks_vector_dims CHECK ((public.vector_dims(embedding) = 768))
);

ALTER TABLE ONLY public.document_chunks FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE document_chunks; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.document_chunks IS 'task-1728: CP-owned RAG chunks; RLS isolates every operation by app.workspace_id';


--
-- Name: COLUMN document_chunks.embedding; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.document_chunks.embedding IS 'Pinned 768-dimensional embedding; HNSW cosine index supports partition-first retrieval';


--
-- Name: COLUMN document_chunks.metadata; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.document_chunks.metadata IS 'Non-secret chunk metadata only; never credentials, prompt payloads, or provider responses';


--
-- Name: files; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.files (
    id uuid NOT NULL,
    blob_id uuid NOT NULL,
    owner_user_id uuid NOT NULL,
    workspace_id uuid,
    filename character varying(255) NOT NULL,
    kind character varying(32) NOT NULL,
    status character varying(16) DEFAULT 'active'::character varying NOT NULL,
    metadata jsonb DEFAULT '{}'::jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    deleted_at timestamp with time zone,
    CONSTRAINT ck_files_deleted_at CHECK (((((status)::text = 'active'::text) AND (deleted_at IS NULL)) OR (((status)::text = 'deleted'::text) AND (deleted_at IS NOT NULL)))),
    CONSTRAINT ck_files_filename CHECK ((((filename)::text <> ''::text) AND ((filename)::text !~ '[/\\]'::text) AND ((filename)::text !~ '[\x00-\x1f]'::text))),
    CONSTRAINT ck_files_kind CHECK (((kind)::text = ANY ((ARRAY['chat_attachment'::character varying, 'harness_attachment'::character varying, 'generated'::character varying])::text[]))),
    CONSTRAINT ck_files_metadata_object CHECK ((jsonb_typeof(metadata) = 'object'::text)),
    CONSTRAINT ck_files_status CHECK (((status)::text = ANY ((ARRAY['active'::character varying, 'deleted'::character varying])::text[])))
);


--
-- Name: TABLE files; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.files IS 'Logical CP files; external identity is files.id, never sha256';


--
-- Name: grant_preset_atoms; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.grant_preset_atoms (
    role_id uuid NOT NULL,
    action_class character varying(64) NOT NULL,
    resource_pattern character varying(255) DEFAULT '*'::character varying NOT NULL
);


--
-- Name: grant_preset_bindings; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.grant_preset_bindings (
    id uuid NOT NULL,
    role_id uuid NOT NULL,
    subject_type character varying(24) NOT NULL,
    subject_id uuid NOT NULL,
    scope_type character varying(16) NOT NULL,
    scope_id uuid,
    granted_by uuid,
    granted_at timestamp with time zone DEFAULT now() NOT NULL,
    is_seed boolean DEFAULT false NOT NULL,
    CONSTRAINT ck_role_bindings_scope CHECK (((((scope_type)::text = 'instance'::text) AND (scope_id IS NULL)) OR (((scope_type)::text = 'workspace'::text) AND (scope_id IS NOT NULL)))),
    CONSTRAINT ck_role_bindings_scope_type CHECK (((scope_type)::text = ANY ((ARRAY['instance'::character varying, 'workspace'::character varying])::text[]))),
    CONSTRAINT ck_role_bindings_subject_type CHECK (((subject_type)::text = ANY ((ARRAY['user'::character varying, 'agent_principal'::character varying])::text[])))
);


--
-- Name: COLUMN grant_preset_bindings.is_seed; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.grant_preset_bindings.is_seed IS 'PLAN-0667: true = seed/default binding (immutable via ROLE_BINDING_IMMUTABLE); false = created through the binding API (deletable, even when the role is a system role).';


--
-- Name: grant_presets; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.grant_presets (
    id uuid NOT NULL,
    name character varying(64) NOT NULL,
    display_name text NOT NULL,
    description text,
    is_system boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_roles_name_format CHECK (((name)::text ~ '^[A-Z][A-Z0-9_]{1,63}$'::text))
);


--
-- Name: grants; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.grants (
    id uuid NOT NULL,
    granter_type character varying(24),
    granter_id uuid,
    subject_type character varying(24) NOT NULL,
    subject_id uuid NOT NULL,
    permissions jsonb NOT NULL,
    source character varying(24) NOT NULL,
    role_name text,
    template_name text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    read_state character varying(16) DEFAULT 'unread'::character varying NOT NULL,
    scope_type character varying(16) DEFAULT 'instance'::character varying NOT NULL,
    scope_id uuid,
    origin_preset_id uuid,
    CONSTRAINT ck_grants_granter_ref CHECK (((granter_type IS NULL) = (granter_id IS NULL))),
    CONSTRAINT ck_grants_read_state CHECK (((read_state)::text = ANY ((ARRAY['unread'::character varying, 'read'::character varying])::text[]))),
    CONSTRAINT ck_grants_scope CHECK (((((scope_type)::text = 'instance'::text) AND (scope_id IS NULL)) OR (((scope_type)::text = 'workspace'::text) AND (scope_id IS NOT NULL)))),
    CONSTRAINT ck_grants_source CHECK (((source)::text = ANY ((ARRAY['assigned'::character varying, 'spawn'::character varying, 'template'::character varying, 'credential_binding'::character varying, 'agent_default'::character varying, 'plugin_binding'::character varying])::text[])))
);


--
-- Name: COLUMN grants.origin_preset_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.grants.origin_preset_id IS 'task-933/R39: the read-only template this imported atom came from (assigned rows only); display/compare/realign provenance, NEVER an evaluation filter; NULL = unattributed local work (a manual grant, or a legacy row whose backfill matched 0 or >= 2 presets)';


--
-- Name: guard_surface_applications; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.guard_surface_applications (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    workspace_id uuid NOT NULL,
    run_id uuid NOT NULL,
    session_id uuid NOT NULL,
    delivery_id uuid NOT NULL,
    guard_principal_id uuid NOT NULL,
    advisor_kind character varying(64) NOT NULL,
    surface character varying(16) NOT NULL,
    event_type character varying(64) NOT NULL,
    grant_refs jsonb DEFAULT '[]'::jsonb NOT NULL,
    before_doc jsonb NOT NULL,
    after_doc jsonb NOT NULL,
    status character varying(16) DEFAULT 'applied'::character varying NOT NULL,
    reason character varying(200),
    applied_at timestamp with time zone DEFAULT now() NOT NULL,
    reverted_at timestamp with time zone,
    CONSTRAINT ck_guard_surface_after CHECK ((jsonb_typeof(after_doc) = 'object'::text)),
    CONSTRAINT ck_guard_surface_before CHECK ((jsonb_typeof(before_doc) = 'object'::text)),
    CONSTRAINT ck_guard_surface_event CHECK (((event_type)::text = ANY ((ARRAY['run.context.assembled'::character varying, 'tool.surface.assembled'::character varying, 'skill.surface.assembled'::character varying])::text[]))),
    CONSTRAINT ck_guard_surface_grant_refs CHECK ((jsonb_typeof(grant_refs) = 'array'::text)),
    CONSTRAINT ck_guard_surface_kind CHECK (((surface)::text = ANY ((ARRAY['context'::character varying, 'tool'::character varying, 'skill'::character varying])::text[]))),
    CONSTRAINT ck_guard_surface_reverted CHECK ((((status)::text = 'reverted'::text) = (reverted_at IS NOT NULL))),
    CONSTRAINT ck_guard_surface_status CHECK (((status)::text = ANY ((ARRAY['applied'::character varying, 'reverted'::character varying])::text[])))
);


--
-- Name: TABLE guard_surface_applications; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.guard_surface_applications IS 'task-1912: one revertible record per applied guard-surface advice delivery; before/after plus grant provenance, never surface bodies.';


--
-- Name: COLUMN guard_surface_applications.grant_refs; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.guard_surface_applications.grant_refs IS 'task-1912: the org-unit bindings that supplied the configure grant, as bounded identifiers.';


--
-- Name: COLUMN guard_surface_applications.before_doc; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.guard_surface_applications.before_doc IS 'task-1912: the assembled surface fact before the applied narrowing (tools/skills/context budget).';


--
-- Name: harness_attachment_links; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_attachment_links (
    id uuid NOT NULL,
    file_id uuid,
    harness_event_id uuid NOT NULL,
    source_kind character varying(24) NOT NULL,
    source_ref text NOT NULL,
    original_name character varying(255) NOT NULL,
    mime_type character varying(127),
    size_bytes bigint NOT NULL,
    status character varying(16) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    workspace_id uuid NOT NULL,
    CONSTRAINT ck_harness_attachment_links_file CHECK (((((status)::text = 'materialized'::text) AND (file_id IS NOT NULL)) OR (((status)::text <> 'materialized'::text) AND (file_id IS NULL)))),
    CONSTRAINT ck_harness_attachment_links_size CHECK ((size_bytes >= 0)),
    CONSTRAINT ck_harness_attachment_links_source_kind CHECK (((source_kind)::text = ANY ((ARRAY['inline_base64'::character varying, 'file_path'::character varying, 'db_blob'::character varying, 'remote_url'::character varying, 'other'::character varying])::text[]))),
    CONSTRAINT ck_harness_attachment_links_source_ref CHECK ((source_ref <> ''::text)),
    CONSTRAINT ck_harness_attachment_links_status CHECK (((status)::text = ANY ((ARRAY['materialized'::character varying, 'metadata_only'::character varying, 'missing'::character varying, 'rejected'::character varying])::text[])))
);

ALTER TABLE ONLY public.harness_attachment_links FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_attachment_links; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_attachment_links IS 'task-1819: typed attachment reference; bytes stay in files/blob_objects';


--
-- Name: COLUMN harness_attachment_links.harness_event_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.harness_attachment_links.harness_event_id IS 'Logical reference until the harness_events owner starts materializing links';


--
-- Name: harness_dsh_v4_attachments; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_dsh_v4_attachments (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    session_id uuid NOT NULL,
    event_seq bigint NOT NULL,
    file_id uuid,
    source_kind character varying(32) NOT NULL,
    source_ref text NOT NULL,
    original_name text,
    mime_type text,
    size_bytes bigint DEFAULT 0 NOT NULL,
    status character varying(32) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_dsh_v4_attachments_size CHECK ((size_bytes >= 0))
);

ALTER TABLE ONLY public.harness_dsh_v4_attachments FORCE ROW LEVEL SECURITY;


--
-- Name: harness_dsh_v4_events; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_dsh_v4_events (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    session_id uuid NOT NULL,
    source_seq bigint NOT NULL,
    frame_no integer NOT NULL,
    line_no integer NOT NULL,
    event_type character varying(128) NOT NULL,
    role character varying(32),
    tool_name character varying(128),
    occurred_at timestamp with time zone,
    content_text text DEFAULT ''::text NOT NULL,
    data_json text DEFAULT ''::text NOT NULL,
    content_hash character varying(128) NOT NULL,
    payload_file_id uuid,
    payload_truncated boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_dsh_v4_events_event_type CHECK (((event_type)::text <> ''::text)),
    CONSTRAINT ck_dsh_v4_events_frame CHECK (((frame_no >= 0) AND (line_no >= 0))),
    CONSTRAINT ck_dsh_v4_events_hash CHECK (((content_hash)::text <> ''::text)),
    CONSTRAINT ck_dsh_v4_events_seq CHECK ((source_seq >= 0))
);

ALTER TABLE ONLY public.harness_dsh_v4_events FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_dsh_v4_events; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_dsh_v4_events IS 'task-1885: typed event projection with source seq/frame/line';


--
-- Name: harness_dsh_v4_session_edges; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_dsh_v4_session_edges (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    session_id uuid NOT NULL,
    parent_session_id text NOT NULL,
    child_session_id text NOT NULL,
    relation_type character varying(32) NOT NULL,
    depth integer DEFAULT 0 NOT NULL,
    source_seq bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_dsh_v4_edges_depth CHECK ((depth >= 0))
);

ALTER TABLE ONLY public.harness_dsh_v4_session_edges FORCE ROW LEVEL SECURITY;


--
-- Name: harness_dsh_v4_sessions; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_dsh_v4_sessions (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    source_id uuid NOT NULL,
    source_session_id text NOT NULL,
    parent_session_id text,
    origin character varying(32),
    delegation_depth integer DEFAULT 0 NOT NULL,
    format_version integer NOT NULL,
    adapter_version character varying(64) NOT NULL,
    normalized_schema_version character varying(64) NOT NULL,
    title text,
    cwd_label text,
    started_at timestamp with time zone,
    ended_at timestamp with time zone,
    agent_preset text,
    completeness character varying(16) DEFAULT 'full'::character varying NOT NULL,
    source_hash character varying(128),
    last_imported_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_dsh_v4_sessions_completeness CHECK (((completeness)::text = ANY ((ARRAY['full'::character varying, 'partial'::character varying, 'metadata_only'::character varying])::text[]))),
    CONSTRAINT ck_dsh_v4_sessions_depth CHECK ((delegation_depth >= 0)),
    CONSTRAINT ck_dsh_v4_sessions_version CHECK ((format_version > 0))
);

ALTER TABLE ONLY public.harness_dsh_v4_sessions FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_dsh_v4_sessions; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_dsh_v4_sessions IS 'task-1885: DSH session.v4 header; not an XH session';


--
-- Name: harness_dsh_v4_subagents; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_dsh_v4_subagents (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    session_id uuid NOT NULL,
    child_session_id text,
    kind character varying(32) NOT NULL,
    label text,
    mode text,
    edge_matched boolean DEFAULT false NOT NULL,
    source_seq bigint DEFAULT 0 NOT NULL,
    payload_json text DEFAULT ''::text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_dsh_v4_subagents_kind CHECK (((kind)::text = ANY ((ARRAY['catalog'::character varying, 'descriptor'::character varying])::text[]))),
    CONSTRAINT ck_dsh_v4_subagents_seq CHECK ((source_seq >= 0))
);

ALTER TABLE ONLY public.harness_dsh_v4_subagents FORCE ROW LEVEL SECURITY;


--
-- Name: harness_dsh_v4_tasks; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_dsh_v4_tasks (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    session_id uuid NOT NULL,
    team_id text NOT NULL,
    task_id text NOT NULL,
    revision bigint NOT NULL,
    subject text DEFAULT ''::text NOT NULL,
    description text DEFAULT ''::text NOT NULL,
    status character varying(32) NOT NULL,
    owner_id text,
    owner_name text,
    blocked_by jsonb DEFAULT '[]'::jsonb NOT NULL,
    write_scopes jsonb DEFAULT '[]'::jsonb NOT NULL,
    source_seq_first bigint DEFAULT 0 NOT NULL,
    source_seq_last bigint DEFAULT 0 NOT NULL,
    deleted boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_dsh_v4_tasks_revision CHECK ((revision >= 0)),
    CONSTRAINT ck_dsh_v4_tasks_seq CHECK (((source_seq_first >= 0) AND (source_seq_last >= source_seq_first)))
);

ALTER TABLE ONLY public.harness_dsh_v4_tasks FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_dsh_v4_tasks; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_dsh_v4_tasks IS 'task-1885: DSH team/task projection; not workspace_tasks/team_tasks';


--
-- Name: harness_dsh_v4_todos; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_dsh_v4_todos (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    session_id uuid NOT NULL,
    snapshot_seq bigint NOT NULL,
    "position" integer NOT NULL,
    content text NOT NULL,
    status character varying(32) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_dsh_v4_todos_position CHECK (("position" >= 0)),
    CONSTRAINT ck_dsh_v4_todos_seq CHECK ((snapshot_seq >= 0))
);

ALTER TABLE ONLY public.harness_dsh_v4_todos FORCE ROW LEVEL SECURITY;


--
-- Name: harness_event_chunks; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_event_chunks (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    event_id uuid NOT NULL,
    chunk_no integer NOT NULL,
    chunk_text text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_harness_event_chunks_no CHECK ((chunk_no >= 0)),
    CONSTRAINT ck_harness_event_chunks_text CHECK ((chunk_text <> ''::text))
);

ALTER TABLE ONLY public.harness_event_chunks FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_event_chunks; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_event_chunks IS 'task-1819: FTS chunk projection; embeddings are post-MVP';


--
-- Name: harness_events; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_events (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    session_id uuid NOT NULL,
    source_event_id text NOT NULL,
    sequence bigint NOT NULL,
    role character varying(32),
    event_type character varying(64),
    content_text text DEFAULT ''::text NOT NULL,
    tool_name character varying(128),
    occurred_at timestamp with time zone,
    content_hash character varying(128) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    raw_file_id uuid,
    CONSTRAINT ck_harness_events_content_hash CHECK (((content_hash)::text <> ''::text)),
    CONSTRAINT ck_harness_events_sequence CHECK ((sequence >= 0)),
    CONSTRAINT ck_harness_events_source_event_id CHECK ((source_event_id <> ''::text))
);

ALTER TABLE ONLY public.harness_events FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_events; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_events IS 'task-1819: source event projection with stable source_event_id';


--
-- Name: COLUMN harness_events.raw_file_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.harness_events.raw_file_id IS 'task-1839: full body in files/blob_objects; content_text is a bounded preview';


--
-- Name: harness_import_items; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_import_items (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    import_id uuid NOT NULL,
    source_session_id text NOT NULL,
    status character varying(32) NOT NULL,
    cursor text,
    completeness character varying(16),
    format_family character varying(64),
    format_version integer,
    adapter_version character varying(64),
    normalized_schema_version character varying(64),
    projection_domain character varying(128),
    detection_confidence character varying(16),
    detection_evidence text,
    event_count integer DEFAULT 0 NOT NULL,
    chunk_count integer DEFAULT 0 NOT NULL,
    attachment_count integer DEFAULT 0 NOT NULL,
    retry_count integer DEFAULT 0 NOT NULL,
    error_code character varying(64),
    error_detail text,
    started_at timestamp with time zone DEFAULT now() NOT NULL,
    finished_at timestamp with time zone,
    CONSTRAINT ck_harness_import_items_completeness CHECK (((completeness IS NULL) OR ((completeness)::text = ANY ((ARRAY['full'::character varying, 'partial'::character varying, 'metadata_only'::character varying])::text[])))),
    CONSTRAINT ck_harness_import_items_counts CHECK (((event_count >= 0) AND (chunk_count >= 0) AND (attachment_count >= 0) AND (retry_count >= 0))),
    CONSTRAINT ck_harness_import_items_detection CHECK (((detection_confidence IS NULL) OR ((detection_confidence)::text = ANY ((ARRAY['high'::character varying, 'low'::character varying, 'unverified'::character varying])::text[])))),
    CONSTRAINT ck_harness_import_items_format_version CHECK (((format_version IS NULL) OR (format_version > 0))),
    CONSTRAINT ck_harness_import_items_source_session CHECK ((source_session_id <> ''::text)),
    CONSTRAINT ck_harness_import_items_status CHECK (((status)::text = ANY ((ARRAY['imported'::character varying, 'skipped'::character varying, 'metadata_only'::character varying, 'failed'::character varying, 'would_import'::character varying, 'would_skip'::character varying])::text[])))
);

ALTER TABLE ONLY public.harness_import_items FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_import_items; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_import_items IS 'task-1884: per-session detection and outcome; no message bodies';


--
-- Name: harness_imports; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_imports (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    source_kind character varying(32) NOT NULL,
    source_id text NOT NULL,
    owner_user_id uuid NOT NULL,
    status character varying(32) NOT NULL,
    dry_run boolean DEFAULT false NOT NULL,
    format_family character varying(64),
    format_version integer,
    adapter_version character varying(64),
    normalized_schema_version character varying(64),
    projection_domain character varying(128),
    listed_count integer DEFAULT 0 NOT NULL,
    imported_count integer DEFAULT 0 NOT NULL,
    skipped_count integer DEFAULT 0 NOT NULL,
    failed_count integer DEFAULT 0 NOT NULL,
    error_code character varying(64),
    started_at timestamp with time zone DEFAULT now() NOT NULL,
    finished_at timestamp with time zone,
    CONSTRAINT ck_harness_imports_counts CHECK (((listed_count >= 0) AND (imported_count >= 0) AND (skipped_count >= 0) AND (failed_count >= 0))),
    CONSTRAINT ck_harness_imports_format_version CHECK (((format_version IS NULL) OR (format_version > 0))),
    CONSTRAINT ck_harness_imports_source_id CHECK ((source_id <> ''::text)),
    CONSTRAINT ck_harness_imports_source_kind CHECK (((source_kind)::text <> ''::text)),
    CONSTRAINT ck_harness_imports_status CHECK (((status)::text = ANY ((ARRAY['running'::character varying, 'completed'::character varying, 'completed_with_failures'::character varying, 'failed'::character varying])::text[])))
);

ALTER TABLE ONLY public.harness_imports FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_imports; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_imports IS 'task-1884: XH-owned harness import job; not a normalized projection';


--
-- Name: harness_raw_frames; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_raw_frames (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    snapshot_id uuid NOT NULL,
    frame_no integer NOT NULL,
    byte_offset bigint NOT NULL,
    compressed_size integer NOT NULL,
    compressed_hash character varying(128) NOT NULL,
    uncompressed_size integer NOT NULL,
    record_count integer NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_raw_frames_hash CHECK (((compressed_hash)::text <> ''::text)),
    CONSTRAINT ck_raw_frames_no CHECK ((frame_no > 0)),
    CONSTRAINT ck_raw_frames_offset CHECK ((byte_offset >= 0)),
    CONSTRAINT ck_raw_frames_records CHECK ((record_count >= 0)),
    CONSTRAINT ck_raw_frames_sizes CHECK (((compressed_size > 0) AND (uncompressed_size >= 0)))
);

ALTER TABLE ONLY public.harness_raw_frames FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_raw_frames; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_raw_frames IS 'task-1886: compressed frame ranges and hashes for replay';


--
-- Name: harness_raw_snapshots; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_raw_snapshots (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    source_id uuid NOT NULL,
    source_session_id text NOT NULL,
    harness_kind character varying(32) NOT NULL,
    format_family character varying(64) NOT NULL,
    format_version integer NOT NULL,
    adapter_version character varying(64) NOT NULL,
    compression character varying(32) NOT NULL,
    byte_size bigint NOT NULL,
    byte_hash character varying(128) NOT NULL,
    frame_count integer NOT NULL,
    session_header_json text NOT NULL,
    storage_file_id uuid,
    projection_hash character varying(128),
    event_count integer DEFAULT 0 NOT NULL,
    edge_count integer DEFAULT 0 NOT NULL,
    task_count integer DEFAULT 0 NOT NULL,
    todo_count integer DEFAULT 0 NOT NULL,
    subagent_count integer DEFAULT 0 NOT NULL,
    status character varying(16) DEFAULT 'current'::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    last_replayed_at timestamp with time zone,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    owner_user_id uuid,
    retain_until timestamp with time zone DEFAULT (now() + '30 days'::interval) NOT NULL,
    deletion_state character varying(16) DEFAULT 'retained'::character varying NOT NULL,
    purged_at timestamp with time zone,
    CONSTRAINT ck_raw_snapshots_counts CHECK (((event_count >= 0) AND (edge_count >= 0) AND (task_count >= 0) AND (todo_count >= 0) AND (subagent_count >= 0))),
    CONSTRAINT ck_raw_snapshots_deletion_state CHECK (((deletion_state)::text = ANY ((ARRAY['retained'::character varying, 'purged'::character varying, 'blocked'::character varying])::text[]))),
    CONSTRAINT ck_raw_snapshots_frames CHECK ((frame_count > 0)),
    CONSTRAINT ck_raw_snapshots_hash CHECK (((byte_hash)::text <> ''::text)),
    CONSTRAINT ck_raw_snapshots_size CHECK ((byte_size > 0)),
    CONSTRAINT ck_raw_snapshots_status CHECK (((status)::text = ANY ((ARRAY['current'::character varying, 'stale'::character varying, 'missing'::character varying])::text[]))),
    CONSTRAINT ck_raw_snapshots_version CHECK ((format_version > 0))
);

ALTER TABLE ONLY public.harness_raw_snapshots FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_raw_snapshots; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_raw_snapshots IS 'task-1886: original zstd session bytes in CP BlobStore; metadata only';


--
-- Name: COLUMN harness_raw_snapshots.retain_until; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.harness_raw_snapshots.retain_until IS 'task-1886: earliest automatic cleanup time; force cleanup bypasses';


--
-- Name: COLUMN harness_raw_snapshots.deletion_state; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.harness_raw_snapshots.deletion_state IS 'task-1886: retained | purged | blocked';


--
-- Name: harness_sessions; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_sessions (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    source_id uuid NOT NULL,
    source_session_id text NOT NULL,
    title text,
    cwd_label text,
    started_at timestamp with time zone,
    ended_at timestamp with time zone,
    source_hash character varying(128) NOT NULL,
    cursor text,
    owner_user_id uuid NOT NULL,
    visibility character varying(16) DEFAULT 'private'::character varying NOT NULL,
    last_imported_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    source_format_version integer,
    adapter_version character varying(64),
    normalized_schema_version character varying(64),
    completeness character varying(16) DEFAULT 'full'::character varying NOT NULL,
    projection_domain character varying(128),
    CONSTRAINT ck_harness_sessions_completeness CHECK (((completeness)::text = ANY ((ARRAY['full'::character varying, 'partial'::character varying, 'metadata_only'::character varying])::text[]))),
    CONSTRAINT ck_harness_sessions_source_format_version CHECK (((source_format_version IS NULL) OR (source_format_version > 0))),
    CONSTRAINT ck_harness_sessions_source_hash CHECK (((source_hash)::text <> ''::text)),
    CONSTRAINT ck_harness_sessions_visibility CHECK (((visibility)::text = ANY ((ARRAY['private'::character varying, 'workspace_shared'::character varying])::text[])))
);

ALTER TABLE ONLY public.harness_sessions FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_sessions; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_sessions IS 'task-1819: source session projection; not an XH session';


--
-- Name: COLUMN harness_sessions.completeness; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.harness_sessions.completeness IS 'task-1884: full, partial or metadata_only projection completeness';


--
-- Name: harness_sources; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.harness_sources (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    source_kind character varying(32) NOT NULL,
    source_id text NOT NULL,
    label character varying(255) NOT NULL,
    owner_user_id uuid NOT NULL,
    visibility character varying(16) DEFAULT 'private'::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    last_import_at timestamp with time zone,
    format_family character varying(64),
    detected_format_version integer,
    adapter_version character varying(64),
    detection_confidence character varying(16),
    detection_evidence text,
    capabilities jsonb DEFAULT '[]'::jsonb NOT NULL,
    last_detected_at timestamp with time zone,
    CONSTRAINT ck_harness_sources_detection_confidence CHECK (((detection_confidence IS NULL) OR ((detection_confidence)::text = ANY ((ARRAY['high'::character varying, 'low'::character varying, 'unverified'::character varying])::text[])))),
    CONSTRAINT ck_harness_sources_format_version CHECK (((detected_format_version IS NULL) OR (detected_format_version > 0))),
    CONSTRAINT ck_harness_sources_id CHECK ((source_id <> ''::text)),
    CONSTRAINT ck_harness_sources_kind CHECK (((source_kind)::text <> ''::text)),
    CONSTRAINT ck_harness_sources_label CHECK (((label)::text <> ''::text)),
    CONSTRAINT ck_harness_sources_visibility CHECK (((visibility)::text = ANY ((ARRAY['private'::character varying, 'workspace_shared'::character varying])::text[])))
);

ALTER TABLE ONLY public.harness_sources FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE harness_sources; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.harness_sources IS 'task-1819: read-only external harness source; private by default';


--
-- Name: COLUMN harness_sources.format_family; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.harness_sources.format_family IS 'task-1884: detected source storage family, for example dsh.session';


--
-- Name: human_notifications; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.human_notifications (
    id uuid NOT NULL,
    workspace_id uuid,
    recipient_user_id uuid NOT NULL,
    source_event_id uuid,
    delivery_id uuid,
    title character varying(200),
    body character varying(2000),
    read_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    notification_type character varying(40) DEFAULT 'trigger'::character varying NOT NULL,
    audit_log_id uuid,
    actor_user_id uuid,
    agent_principal_id uuid,
    security_resource_type character varying(40),
    security_resource_id character varying(200),
    reason character varying(500),
    accessed_at timestamp with time zone,
    CONSTRAINT ck_human_notifications_security_shape CHECK (((((notification_type)::text = 'trigger'::text) AND (workspace_id IS NOT NULL) AND (source_event_id IS NOT NULL) AND (delivery_id IS NOT NULL) AND (title IS NOT NULL) AND (audit_log_id IS NULL) AND (actor_user_id IS NULL) AND (agent_principal_id IS NULL) AND (security_resource_type IS NULL) AND (security_resource_id IS NULL) AND (reason IS NULL) AND (accessed_at IS NULL)) OR (((notification_type)::text = ANY ((ARRAY['agent_owner_access'::character varying, 'instance_admin_access'::character varying])::text[])) AND (workspace_id IS NULL) AND (source_event_id IS NULL) AND (delivery_id IS NULL) AND (audit_log_id IS NOT NULL) AND (actor_user_id IS NOT NULL) AND ((security_resource_type)::text = ANY ((ARRAY['memory'::character varying, 'calendar_event'::character varying, 'scratchpad_notebook'::character varying])::text[])) AND (security_resource_id IS NOT NULL) AND (reason IS NOT NULL) AND (accessed_at IS NOT NULL)))),
    CONSTRAINT ck_human_notifications_type CHECK (((notification_type)::text = ANY ((ARRAY['trigger'::character varying, 'agent_owner_access'::character varying, 'instance_admin_access'::character varying])::text[])))
);


--
-- Name: TABLE human_notifications; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.human_notifications IS 'task-1704: minimal durable notify_human record; announcements remain a separate domain';


--
-- Name: inbox; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.inbox (
    id uuid NOT NULL,
    to_session_id uuid NOT NULL,
    type character varying(64) NOT NULL,
    ref uuid NOT NULL,
    payload_pointer jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    injected_run_id uuid,
    CONSTRAINT ck_inbox_payload_pointer CHECK (((jsonb_typeof(payload_pointer) = 'object'::text) AND ((((payload_pointer - 'sessionId'::text) - 'runId'::text) - 'state'::text) = '{}'::jsonb))),
    CONSTRAINT ck_inbox_type CHECK (((type)::text = 'child_terminal'::text))
);


--
-- Name: instance_identity; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.instance_identity (
    id smallint NOT NULL,
    instance_id uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_instance_identity_singleton CHECK ((id = 1))
);


--
-- Name: instance_owner; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.instance_owner (
    id smallint NOT NULL,
    owner_user_id uuid,
    assigned_at timestamp with time zone,
    assigned_by uuid,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_instance_owner_consistency CHECK (((owner_user_id IS NULL) = (assigned_at IS NULL))),
    CONSTRAINT ck_instance_owner_singleton CHECK ((id = 1))
);


--
-- Name: inter_session_messages; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.inter_session_messages (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    root_session_id uuid NOT NULL,
    from_session_id uuid NOT NULL,
    from_run_id uuid,
    to_session_id uuid NOT NULL,
    body text NOT NULL,
    context_eligible boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    injected_at timestamp with time zone,
    injected_run_id uuid,
    CONSTRAINT chk_inter_session_messages_distinct_sessions CHECK ((from_session_id <> to_session_id)),
    CONSTRAINT chk_inter_session_messages_injection_pair CHECK (((injected_run_id IS NULL) OR (injected_at IS NOT NULL))),
    CONSTRAINT inter_session_messages_body_check CHECK (((length(body) >= 1) AND (length(body) <= 8000)))
);


--
-- Name: judge_decisions; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.judge_decisions (
    id uuid NOT NULL,
    session_id uuid NOT NULL,
    run_id uuid,
    participant_id uuid NOT NULL,
    trigger_source text NOT NULL,
    input_window text NOT NULL,
    verdict jsonb NOT NULL,
    model_provider text NOT NULL,
    model_name text NOT NULL,
    latency_ms integer NOT NULL,
    prompt_tokens bigint,
    completion_tokens bigint,
    outcome text DEFAULT 'succeeded'::text NOT NULL,
    error text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_judge_decisions_outcome CHECK ((outcome = ANY (ARRAY['succeeded'::text, 'failed'::text, 'timeout'::text, 'throttled'::text]))),
    CONSTRAINT ck_judge_decisions_trigger CHECK ((trigger_source = ANY (ARRAY['user'::text, 'mention'::text, 'schedule'::text, 'judge'::text, 'guard'::text, 'chain'::text])))
);


--
-- Name: mcp_attempts; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_attempts (
    id uuid NOT NULL,
    invocation_id uuid NOT NULL,
    stage character varying(24) NOT NULL,
    retry_no integer DEFAULT 0 NOT NULL,
    module character varying(24) NOT NULL,
    request_id uuid,
    status character varying(24) NOT NULL,
    http_status integer,
    error_code character varying(64),
    result_ref text,
    duration_ms bigint,
    started_at timestamp with time zone NOT NULL,
    finished_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_mcp_attempts_stage CHECK (((stage)::text = ANY ((ARRAY['cp_forward'::character varying, 'agent_tool'::character varying])::text[]))),
    CONSTRAINT ck_mcp_attempts_status CHECK (((status)::text = ANY ((ARRAY['started'::character varying, 'succeeded'::character varying, 'failed'::character varying, 'timed_out'::character varying, 'cancelled'::character varying, 'unknown'::character varying, 'late_confirmed'::character varying])::text[])))
);


--
-- Name: mcp_budget_caps; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_budget_caps (
    scope_kind character varying(16) NOT NULL,
    scope_id uuid NOT NULL,
    server_name character varying(255) NOT NULL,
    max_calls bigint,
    max_tokens bigint,
    max_bytes bigint,
    soft_pct smallint DEFAULT 80 NOT NULL,
    CONSTRAINT ck_mcp_budget_caps_kind CHECK (((scope_kind)::text = ANY ((ARRAY['workspace'::character varying, 'session'::character varying, 'run'::character varying])::text[]))),
    CONSTRAINT ck_mcp_budget_caps_server_name CHECK (((length(btrim((server_name)::text)) > 0) AND ((server_name)::text !~~ like_escape('\_\_%'::text, '\'::text)))),
    CONSTRAINT ck_mcp_budget_caps_soft_pct CHECK (((soft_pct >= 0) AND (soft_pct <= 100))),
    CONSTRAINT ck_mcp_budget_caps_values CHECK ((((max_calls IS NULL) OR (max_calls >= 0)) AND ((max_tokens IS NULL) OR (max_tokens >= 0)) AND ((max_bytes IS NULL) OR (max_bytes >= 0))))
);


--
-- Name: mcp_budget_counters; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_budget_counters (
    scope_kind character varying(16) NOT NULL,
    scope_id uuid NOT NULL,
    server_name character varying(255) NOT NULL,
    window_start timestamp with time zone NOT NULL,
    reserved_calls bigint DEFAULT 0 NOT NULL,
    reserved_tokens bigint DEFAULT 0 NOT NULL,
    reserved_bytes bigint DEFAULT 0 NOT NULL,
    settled_calls bigint DEFAULT 0 NOT NULL,
    settled_tokens bigint DEFAULT 0 NOT NULL,
    settled_bytes bigint DEFAULT 0 NOT NULL,
    CONSTRAINT ck_mcp_budget_counters_kind CHECK (((scope_kind)::text = ANY ((ARRAY['instance'::character varying, 'workspace'::character varying, 'session'::character varying, 'run'::character varying])::text[]))),
    CONSTRAINT ck_mcp_budget_counters_nonneg CHECK (((reserved_calls >= 0) AND (reserved_tokens >= 0) AND (reserved_bytes >= 0) AND (settled_calls >= 0) AND (settled_tokens >= 0) AND (settled_bytes >= 0)))
);


--
-- Name: mcp_budget_entries; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_budget_entries (
    id uuid NOT NULL,
    operation_item_id uuid NOT NULL,
    phase character varying(16) NOT NULL,
    workspace_id uuid,
    server_name character varying(255) NOT NULL,
    principal_id uuid,
    run_id uuid,
    session_id uuid,
    session_path text,
    calls bigint DEFAULT 0 NOT NULL,
    tokens bigint DEFAULT 0 NOT NULL,
    bytes bigint DEFAULT 0 NOT NULL,
    outcome character varying(16),
    cap_level character varying(16),
    created_at timestamp with time zone NOT NULL,
    CONSTRAINT ck_mcp_budget_entries_cap_level CHECK (((cap_level IS NULL) OR ((cap_level)::text = ANY ((ARRAY['instance'::character varying, 'workspace'::character varying, 'session'::character varying, 'run'::character varying])::text[])))),
    CONSTRAINT ck_mcp_budget_entries_cost CHECK (((calls >= 0) AND (tokens >= 0) AND (bytes >= 0))),
    CONSTRAINT ck_mcp_budget_entries_outcome CHECK (((outcome IS NULL) OR ((outcome)::text = ANY ((ARRAY['success'::character varying, 'failed'::character varying, 'timeout'::character varying, 'rejected'::character varying])::text[])))),
    CONSTRAINT ck_mcp_budget_entries_path CHECK ((length(btrim(session_path)) > 0)),
    CONSTRAINT ck_mcp_budget_entries_phase CHECK (((phase)::text = ANY ((ARRAY['reserved'::character varying, 'settled'::character varying, 'released'::character varying])::text[])))
);


--
-- Name: mcp_budget_instance_limits; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_budget_instance_limits (
    server_name character varying(255) NOT NULL,
    period character varying(16) NOT NULL,
    max_calls bigint,
    max_tokens bigint,
    max_bytes bigint,
    depth_limit smallint DEFAULT 3 NOT NULL,
    run_fanout_limit smallint DEFAULT 8 NOT NULL,
    CONSTRAINT ck_mcp_budget_instance_limits_depth CHECK ((depth_limit > 0)),
    CONSTRAINT ck_mcp_budget_instance_limits_fanout CHECK ((run_fanout_limit > 0)),
    CONSTRAINT ck_mcp_budget_instance_limits_period CHECK (((period)::text = ANY ((ARRAY['day'::character varying, 'month'::character varying])::text[]))),
    CONSTRAINT ck_mcp_budget_instance_limits_server_name CHECK ((length(btrim((server_name)::text)) > 0)),
    CONSTRAINT ck_mcp_budget_instance_limits_values CHECK ((((max_calls IS NULL) OR (max_calls >= 0)) AND ((max_tokens IS NULL) OR (max_tokens >= 0)) AND ((max_bytes IS NULL) OR (max_bytes >= 0))))
);


--
-- Name: mcp_dispatch_history; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_dispatch_history (
    id uuid NOT NULL,
    invocation_id uuid NOT NULL,
    attempt_id uuid,
    sequence bigint NOT NULL,
    event_type character varying(48) NOT NULL,
    from_status character varying(24),
    to_status character varying(24),
    actor_type character varying(16) NOT NULL,
    payload text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_mcp_dispatch_history_actor CHECK (((actor_type)::text = ANY ((ARRAY['system'::character varying, 'agent'::character varying, 'cp'::character varying, 'runtime'::character varying, 'user'::character varying])::text[])))
);


--
-- Name: mcp_instance_servers; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_instance_servers (
    id uuid NOT NULL,
    name character varying(255) NOT NULL,
    transport character varying(16) NOT NULL,
    endpoint character varying(512),
    enabled boolean DEFAULT true NOT NULL,
    tool_allowlist text[],
    credential_id uuid,
    credential_scope character varying(16) DEFAULT 'instance'::character varying NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    command character varying(512),
    args text[],
    cwd character varying(1024),
    package_id character varying(128),
    package_version character varying(64),
    package_digest character varying(64),
    catalog_id character varying(128),
    CONSTRAINT ck_mcp_instance_servers_credential_scope CHECK (((credential_scope)::text = ANY ((ARRAY['instance'::character varying, 'workspace'::character varying, 'user'::character varying])::text[]))),
    CONSTRAINT ck_mcp_instance_servers_endpoint CHECK ((((transport)::text = 'stdio'::text) OR (endpoint IS NOT NULL))),
    CONSTRAINT ck_mcp_instance_servers_name CHECK (((length(btrim((name)::text)) >= 1) AND (length(btrim((name)::text)) <= 255))),
    CONSTRAINT ck_mcp_instance_servers_name_reserved CHECK (("left"((name)::text, 2) <> '__'::text)),
    CONSTRAINT ck_mcp_instance_servers_tool_allowlist CHECK (((tool_allowlist IS NULL) OR (array_ndims(tool_allowlist) IS NULL) OR (array_ndims(tool_allowlist) = 1))),
    CONSTRAINT ck_mcp_instance_servers_transport CHECK (((transport)::text = ANY ((ARRAY['http'::character varying, 'sse'::character varying, 'stdio'::character varying])::text[])))
);


--
-- Name: mcp_invocations; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_invocations (
    id uuid NOT NULL,
    tool_call_id uuid NOT NULL,
    run_id uuid,
    session_id uuid,
    workspace_id uuid NOT NULL,
    user_id uuid NOT NULL,
    source character varying(16) NOT NULL,
    tool_name character varying(128) NOT NULL,
    arguments_preview text,
    policy_decision character varying(16),
    policy_summary text,
    approval_request_id uuid,
    status character varying(24) NOT NULL,
    error_code character varying(64),
    request_id uuid,
    started_at timestamp with time zone NOT NULL,
    finished_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_mcp_invocations_source CHECK (((source)::text = ANY ((ARRAY['agent'::character varying, 'direct_user'::character varying])::text[]))),
    CONSTRAINT ck_mcp_invocations_status CHECK (((status)::text = ANY ((ARRAY['active'::character varying, 'completed'::character varying, 'failed'::character varying, 'unknown'::character varying, 'cancelled'::character varying])::text[])))
);


--
-- Name: mcp_packages; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_packages (
    id uuid NOT NULL,
    package_id character varying(128) NOT NULL,
    version character varying(64) NOT NULL,
    digest character varying(64) NOT NULL,
    source_kind character varying(16) NOT NULL,
    source_ref character varying(1024) NOT NULL,
    install_path character varying(1024) NOT NULL,
    manifest jsonb NOT NULL,
    size_bytes bigint NOT NULL,
    installed_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT ck_mcp_packages_size CHECK ((size_bytes >= 0)),
    CONSTRAINT ck_mcp_packages_source_kind CHECK (((source_kind)::text = ANY ((ARRAY['url'::character varying, 'directory'::character varying])::text[])))
);


--
-- Name: mcp_remote_servers; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_remote_servers (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    name character varying(255) NOT NULL,
    endpoint character varying(512) NOT NULL,
    auth_mode character varying(16) DEFAULT 'oauth'::character varying NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    tool_timeout_s integer,
    oauth_client_id character varying(255),
    oauth_authorization_endpoint character varying(512),
    oauth_token_endpoint character varying(512),
    oauth_redirect_uri character varying(512),
    oauth_scope character varying(1024),
    CONSTRAINT ck_mcp_remote_servers_auth_mode CHECK (((auth_mode)::text = ANY ((ARRAY['oauth'::character varying, 'no-auth'::character varying])::text[]))),
    CONSTRAINT ck_mcp_remote_servers_tool_timeout CHECK (((tool_timeout_s IS NULL) OR (tool_timeout_s > 0)))
);


--
-- Name: mcp_stdio_servers; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_stdio_servers (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    workspace_id uuid NOT NULL,
    name character varying(255) NOT NULL,
    config jsonb NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_mcp_stdio_servers_config CHECK ((jsonb_typeof(config) = 'object'::text))
);


--
-- Name: mcp_tool_aliases; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_tool_aliases (
    workspace_id uuid NOT NULL,
    issued_name character varying(255) NOT NULL,
    server_id uuid NOT NULL,
    backend_name character varying(255) NOT NULL,
    generation bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: mcp_workspace_materialization_state; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_workspace_materialization_state (
    workspace_id uuid NOT NULL,
    catalog_hash character(64) NOT NULL,
    synced_at timestamp with time zone NOT NULL
);


--
-- Name: mcp_workspace_materializations; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.mcp_workspace_materializations (
    workspace_id uuid NOT NULL,
    instance_id uuid NOT NULL,
    transport character varying(16) NOT NULL,
    server_name character varying(255) NOT NULL,
    row_id uuid NOT NULL,
    synced_at timestamp with time zone NOT NULL,
    CONSTRAINT ck_mcp_workspace_materializations_transport CHECK (((transport)::text = ANY ((ARRAY['http'::character varying, 'sse'::character varying, 'stdio'::character varying])::text[])))
);


--
-- Name: memories; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.memories (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    owner_kind character varying(16) NOT NULL,
    user_id uuid,
    principal_id uuid,
    subject_user_id uuid,
    content text NOT NULL,
    content_sha256 character varying(64) NOT NULL,
    origin character varying(32) NOT NULL,
    source_ref character varying(256) NOT NULL,
    lifecycle_state character varying(16) DEFAULT 'active'::character varying NOT NULL,
    pinned boolean DEFAULT false NOT NULL,
    pinned_by character varying(16),
    importance real DEFAULT 0.5 NOT NULL,
    confidence real DEFAULT 0.5 NOT NULL,
    conflict_group_id uuid,
    supersedes_memory_id uuid,
    token_budget integer,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    deleted_at timestamp with time zone,
    valid_from timestamp with time zone,
    valid_to timestamp with time zone,
    expires_at timestamp with time zone,
    decay_class character varying(16),
    last_accessed_at timestamp with time zone,
    access_count bigint DEFAULT 0 NOT NULL,
    memory_kind character varying(16) DEFAULT 'general'::character varying NOT NULL,
    injectable boolean DEFAULT true NOT NULL,
    slot_key character varying(128),
    CONSTRAINT ck_memories_content CHECK (((length(btrim(content)) > 0) AND (length(content) <= 8000))),
    CONSTRAINT ck_memories_lifecycle_passive CHECK ((((origin)::text !~~ 'passive.%'::text) OR ((lifecycle_state)::text <> 'active'::text))),
    CONSTRAINT ck_memories_owner_agent CHECK ((((owner_kind)::text <> 'agent'::text) OR ((user_id IS NULL) AND (principal_id IS NOT NULL) AND (subject_user_id IS NULL)))),
    CONSTRAINT ck_memories_owner_agent_user CHECK ((((owner_kind)::text <> 'agent_user'::text) OR ((user_id IS NULL) AND (principal_id IS NOT NULL) AND (subject_user_id IS NOT NULL)))),
    CONSTRAINT ck_memories_owner_kind CHECK (((owner_kind)::text = ANY ((ARRAY['user'::character varying, 'agent'::character varying, 'agent_user'::character varying])::text[]))),
    CONSTRAINT ck_memories_owner_user CHECK ((((owner_kind)::text <> 'user'::text) OR ((user_id IS NOT NULL) AND (principal_id IS NULL) AND (subject_user_id IS NULL)))),
    CONSTRAINT ck_memories_pin CHECK (((pinned AND (pinned_by IS NOT NULL)) OR ((NOT pinned) AND (pinned_by IS NULL)))),
    CONSTRAINT ck_memories_pin_requires_active CHECK (((NOT pinned) OR ((lifecycle_state)::text = 'active'::text))),
    CONSTRAINT ck_memories_validity_window CHECK (((valid_from IS NULL) OR (valid_to IS NULL) OR (valid_to >= valid_from))),
    CONSTRAINT memories_access_count_check CHECK ((access_count >= 0)),
    CONSTRAINT memories_confidence_check CHECK (((confidence >= (0)::double precision) AND (confidence <= (1)::double precision))),
    CONSTRAINT memories_content_sha256_check CHECK (((content_sha256)::text ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT memories_decay_class_check CHECK (((decay_class IS NULL) OR ((decay_class)::text = ANY ((ARRAY['none'::character varying, 'slow'::character varying, 'normal'::character varying, 'fast'::character varying])::text[])))),
    CONSTRAINT memories_importance_check CHECK (((importance >= (0)::double precision) AND (importance <= (1)::double precision))),
    CONSTRAINT memories_lifecycle_state_check CHECK (((lifecycle_state)::text = ANY ((ARRAY['candidate'::character varying, 'active'::character varying, 'stale'::character varying, 'superseded'::character varying, 'invalidated'::character varying])::text[]))),
    CONSTRAINT memories_memory_kind_check CHECK (((memory_kind)::text = ANY ((ARRAY['general'::character varying, 'credential'::character varying, 'permission'::character varying, 'identity'::character varying, 'private_note'::character varying])::text[]))),
    CONSTRAINT memories_origin_check CHECK (((origin)::text = ANY ((ARRAY['tool'::character varying, 'ui'::character varying, 'cli'::character varying, 'passive.summary'::character varying, 'passive.judge'::character varying])::text[]))),
    CONSTRAINT memories_pinned_by_check CHECK (((pinned_by)::text = ANY ((ARRAY['ui'::character varying, 'cli'::character varying])::text[]))),
    CONSTRAINT memories_slot_key_check CHECK (((slot_key IS NULL) OR (length(btrim((slot_key)::text)) > 0))),
    CONSTRAINT memories_source_ref_check CHECK ((length(btrim((source_ref)::text)) > 0)),
    CONSTRAINT memories_token_budget_check CHECK (((token_budget IS NULL) OR (token_budget >= 0)))
);


--
-- Name: TABLE memories; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.memories IS 'task-1916/task-2005: one memory assertion, owner_kind = user|agent|agent_user; workspace is authorization context only.';


--
-- Name: COLUMN memories.decay_class; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.memories.decay_class IS 'task-2050/task-1917: bounded decay class; NULL = no decay policy declared.';


--
-- Name: COLUMN memories.memory_kind; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.memories.memory_kind IS 'task-2050/task-1931: general by default (no inferred sensitive classification); credential|permission|identity|private_note require the injection gate.';


--
-- Name: COLUMN memories.injectable; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.memories.injectable IS 'task-2050/task-1931: explicit injection marker; defaults true to preserve current active-row injection semantics.';


--
-- Name: COLUMN memories.slot_key; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.memories.slot_key IS 'task-1917: explicit semantic slot; source_ref remains provenance and is never a slot.';


--
-- Name: memory_refs; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.memory_refs (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    memory_id uuid NOT NULL,
    ref_kind character varying(32) NOT NULL,
    ref_id character varying(256) NOT NULL,
    workspace_id uuid,
    session_id uuid,
    run_id uuid,
    locator character varying(512),
    excerpt_hash character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT memory_refs_excerpt_hash_check CHECK (((excerpt_hash IS NULL) OR ((excerpt_hash)::text ~ '^[0-9a-f]{64}$'::text))),
    CONSTRAINT memory_refs_ref_id_check CHECK ((length(btrim((ref_id)::text)) > 0)),
    CONSTRAINT memory_refs_ref_kind_check CHECK (((ref_kind)::text = ANY ((ARRAY['message'::character varying, 'session'::character varying, 'run'::character varying, 'file'::character varying, 'artifact'::character varying, 'tool'::character varying, 'event'::character varying, 'other'::character varying])::text[])))
);


--
-- Name: TABLE memory_refs; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.memory_refs IS 'task-1916/task-2005: structured provenance references; task-2006 owns writes, task-2007 owns invalidation.';


--
-- Name: message_attachments; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.message_attachments (
    message_id uuid NOT NULL,
    file_id uuid NOT NULL,
    "position" integer NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_message_attachments_position CHECK (("position" >= 0))
);


--
-- Name: messages; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.messages (
    id uuid NOT NULL,
    session_id uuid NOT NULL,
    run_id uuid,
    role character varying(20) NOT NULL,
    content text NOT NULL,
    attachments text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    branch_id uuid NOT NULL,
    tool_calls jsonb,
    visibility character varying(16) DEFAULT 'user'::character varying NOT NULL,
    delivery jsonb,
    participant_id uuid,
    reasoning text,
    CONSTRAINT ck_messages_role CHECK (((role)::text = ANY ((ARRAY['USER'::character varying, 'ASSISTANT'::character varying, 'SYSTEM'::character varying])::text[]))),
    CONSTRAINT ck_messages_visibility CHECK (((visibility)::text = ANY ((ARRAY['user'::character varying, 'internal'::character varying])::text[])))
);


--
-- Name: oauth_credentials; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.oauth_credentials (
    id uuid NOT NULL,
    user_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    server_id uuid NOT NULL,
    client_id character varying(255) NOT NULL,
    token_endpoint character varying(512) NOT NULL,
    redirect_uri character varying(512) NOT NULL,
    scope character varying(1024) NOT NULL,
    refresh_token_ciphertext text NOT NULL,
    encryption_key_version character varying(32) NOT NULL,
    status character varying(32) DEFAULT 'AUTHORIZED'::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: org_unit_members; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.org_unit_members (
    org_unit_id uuid NOT NULL,
    member_kind character varying(16) NOT NULL,
    member_id uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT org_unit_members_member_kind_check CHECK (((member_kind)::text = ANY ((ARRAY['human'::character varying, 'agent_principal'::character varying])::text[])))
);


--
-- Name: org_unit_preset_bindings; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.org_unit_preset_bindings (
    id uuid NOT NULL,
    org_unit_id uuid NOT NULL,
    role_id uuid NOT NULL,
    granted_by uuid,
    granted_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: org_units; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.org_units (
    id uuid NOT NULL,
    parent_id uuid,
    name character varying(120) NOT NULL,
    path public.ltree NOT NULL,
    depth integer NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    name_key character varying(120),
    kind text DEFAULT 'team'::text NOT NULL,
    CONSTRAINT ck_org_units_kind CHECK ((kind = ANY (ARRAY['root'::text, 'central'::text, 'team'::text]))),
    CONSTRAINT ck_org_units_path_no_hyphen CHECK (((path)::text !~ '-'::text)),
    CONSTRAINT ck_org_units_root CHECK (((parent_id IS NULL) = (depth = 0))),
    CONSTRAINT org_units_depth_check CHECK ((depth >= 0))
);


--
-- Name: COLUMN org_units.name_key; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.org_units.name_key IS 'PLAN-0773 / DSD-1520 D3(c): i18n key for a SEEDED unit name. NULL = nothing to translate (every user-created or user-renamed unit). Translated at the read face by config/OrgUnitNameKeys.java; the wire response stays a single string.';


--
-- Name: COLUMN org_units.kind; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.org_units.kind IS 'task-1909: root / central / team. central stops ancestor grant inheritance (the recursive walk in repository/OrgUnitGrantRowsRepository stops AT a central row); team is every ordinary unit and the default, so an existing database keeps its behaviour.';


--
-- Name: permission_sets; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.permission_sets (
    hash character(64) NOT NULL,
    atoms jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: TABLE permission_sets; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.permission_sets IS 'task-875: canonical atom sets keyed by sha256; referenced from workspace_agents.permissions_snapshot / sessions.agent_permissions_snapshot as {"$permSet":"<hash>"}';


--
-- Name: COLUMN permission_sets.hash; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.permission_sets.hash IS 'sha256 of the canonical JSON (atoms sorted by actionClass,resource and de-duplicated)';


--
-- Name: COLUMN permission_sets.atoms; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.permission_sets.atoms IS 'the canonical atom array itself; the single source for every carrier that references this hash';


--
-- Name: plugin_bindings; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.plugin_bindings (
    id uuid NOT NULL,
    plugin_id character varying(128) NOT NULL,
    digest character varying(80) NOT NULL,
    version character varying(64) NOT NULL,
    workspace_id uuid NOT NULL,
    scope_type character varying(16) DEFAULT 'workspace'::character varying NOT NULL,
    state character varying(16) DEFAULT 'pending'::character varying NOT NULL,
    granted_atoms jsonb DEFAULT '[]'::jsonb NOT NULL,
    grant_source character varying(32) DEFAULT 'plugin_binding'::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_plugin_bindings_grant_source CHECK (((grant_source)::text = ANY ((ARRAY['default'::character varying, 'plugin_binding'::character varying])::text[]))),
    CONSTRAINT ck_plugin_bindings_granted_atoms_array CHECK ((jsonb_typeof(granted_atoms) = 'array'::text)),
    CONSTRAINT ck_plugin_bindings_scope_type CHECK (((scope_type)::text = 'workspace'::text)),
    CONSTRAINT ck_plugin_bindings_state CHECK (((state)::text = ANY ((ARRAY['pending'::character varying, 'enabled'::character varying, 'degraded'::character varying, 'suspended'::character varying, 'disabled'::character varying])::text[])))
);


--
-- Name: plugin_index_declarations; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.plugin_index_declarations (
    binding_id uuid NOT NULL,
    collection character varying(32) NOT NULL,
    index_name character varying(32) NOT NULL,
    fields text[] NOT NULL,
    unique_flag boolean DEFAULT false NOT NULL,
    state character varying(16) DEFAULT 'pending'::character varying NOT NULL,
    applied_at timestamp with time zone,
    error text,
    CONSTRAINT ck_plugin_index_declarations_fields CHECK (((cardinality(fields) >= 1) AND (cardinality(fields) <= 4))),
    CONSTRAINT ck_plugin_index_declarations_state CHECK (((state)::text = ANY ((ARRAY['pending'::character varying, 'applied'::character varying, 'failed'::character varying])::text[])))
);


--
-- Name: plugin_kv; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.plugin_kv (
    binding_id uuid NOT NULL,
    namespace character varying(64) NOT NULL,
    key character varying(256) NOT NULL,
    value jsonb NOT NULL,
    version bigint DEFAULT 1 NOT NULL,
    expires_at timestamp with time zone,
    orphaned_at timestamp with time zone,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_plugin_kv_version CHECK ((version >= 1))
);


--
-- Name: plugin_records; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.plugin_records (
    binding_id uuid NOT NULL,
    collection character varying(32) NOT NULL,
    id text NOT NULL,
    doc jsonb NOT NULL,
    version bigint DEFAULT 1 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: plugins; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.plugins (
    id character varying(128) NOT NULL,
    digest character varying(80) NOT NULL,
    version character varying(64) NOT NULL,
    state character varying(16) DEFAULT 'disabled'::character varying NOT NULL,
    source character varying(16) NOT NULL,
    manifest jsonb NOT NULL,
    is_current boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_plugins_manifest_object CHECK ((jsonb_typeof(manifest) = 'object'::text))
);


--
-- Name: policy_revision; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.policy_revision (
    id smallint NOT NULL,
    seq bigint NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT ck_policy_revision_single_row CHECK ((id = 1))
);


--
-- Name: policy_rules; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.policy_rules (
    id uuid NOT NULL,
    layer character varying(16) NOT NULL,
    owner_id character varying(36),
    action_class character varying(64) NOT NULL,
    resource character varying(512) NOT NULL,
    effect character varying(8) NOT NULL,
    priority integer NOT NULL,
    locked boolean NOT NULL,
    created_by character varying(36) NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT ck_policy_rules_effect CHECK (((effect)::text = ANY ((ARRAY['allow'::character varying, 'ask'::character varying, 'deny'::character varying])::text[]))),
    CONSTRAINT ck_policy_rules_layer CHECK (((layer)::text = ANY ((ARRAY['instance'::character varying, 'user'::character varying, 'workspace'::character varying])::text[]))),
    CONSTRAINT ck_policy_rules_locked CHECK (((NOT locked) OR ((effect)::text = ANY ((ARRAY['ask'::character varying, 'deny'::character varying])::text[])))),
    CONSTRAINT ck_policy_rules_owner CHECK (((((layer)::text = 'instance'::text) AND (owner_id IS NULL)) OR (((layer)::text <> 'instance'::text) AND (owner_id IS NOT NULL))))
);


--
-- Name: provider_connection_audit; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.provider_connection_audit (
    id uuid NOT NULL,
    provider_connection_id uuid,
    owner_type character varying(16) NOT NULL,
    owner_id character varying(64) NOT NULL,
    provider_id character varying(128) NOT NULL,
    action character varying(32) NOT NULL,
    changed_by character varying(64) NOT NULL,
    from_status character varying(32),
    to_status character varying(32),
    credential_present boolean DEFAULT false NOT NULL,
    credential_last4 character varying(4),
    connection_revision bigint NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    source character varying(16) NOT NULL,
    consumer_user_id character varying(64),
    consumer_workspace_id character varying(64)
);


--
-- Name: provider_connection_model_limits; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.provider_connection_model_limits (
    connection_id uuid NOT NULL,
    provider text NOT NULL,
    model text NOT NULL,
    max_inflight integer,
    window_token_budget bigint,
    window_seconds integer,
    CONSTRAINT ck_provider_connection_model_limits CHECK ((((max_inflight IS NULL) OR (max_inflight > 0)) AND ((window_token_budget IS NULL) OR (window_token_budget > 0)) AND ((window_seconds IS NULL) OR (window_seconds > 0))))
);


--
-- Name: provider_connection_profiles; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.provider_connection_profiles (
    connection_id uuid NOT NULL,
    profile_version smallint DEFAULT 1 NOT NULL,
    profile_json jsonb NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_provider_connection_profiles_json CHECK ((jsonb_typeof(profile_json) = 'object'::text)),
    CONSTRAINT ck_provider_connection_profiles_version CHECK ((profile_version = 1))
);


--
-- Name: TABLE provider_connection_profiles; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.provider_connection_profiles IS 'task-1833 provider profile: endpoint grants, capability snapshot/evidence and non-sensitive transport headers.';


--
-- Name: COLUMN provider_connection_profiles.profile_json; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.provider_connection_profiles.profile_json IS 'schemaVersion=1 profile document; model discovery remains provider_connections.model_discovery.';


--
-- Name: provider_connections; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.provider_connections (
    id uuid NOT NULL,
    owner_type character varying(16) NOT NULL,
    owner_id character varying(64) NOT NULL,
    provider_id character varying(128) NOT NULL,
    label character varying(128) NOT NULL,
    base_url character varying(2048),
    enabled boolean DEFAULT true NOT NULL,
    status character varying(32) DEFAULT 'UNVERIFIED'::character varying NOT NULL,
    model_discovery character varying(32) DEFAULT 'remote-models'::character varying NOT NULL,
    manual_models jsonb,
    revision bigint DEFAULT 1 NOT NULL,
    last_verified_at timestamp with time zone,
    last_error_code character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    connection_key character varying(64) NOT NULL,
    api_type_id character varying(64) NOT NULL,
    api_type_version integer NOT NULL,
    credential_id uuid,
    max_inflight integer,
    max_queue integer,
    window_token_budget bigint,
    window_seconds integer,
    model_discovery_url character varying(2048),
    proxy_selection character varying(80),
    CONSTRAINT ck_provider_connection_discovery CHECK (((model_discovery)::text = ANY ((ARRAY['auto'::character varying, 'remote-models'::character varying, 'curated'::character varying, 'manual'::character varying])::text[]))),
    CONSTRAINT ck_provider_connection_owner_type CHECK (((owner_type)::text = ANY ((ARRAY['SYSTEM'::character varying, 'WORKSPACE'::character varying, 'USER'::character varying, 'INSTANCE'::character varying])::text[]))),
    CONSTRAINT ck_provider_connection_status CHECK (((status)::text = ANY ((ARRAY['UNVERIFIED'::character varying, 'VERIFYING'::character varying, 'READY'::character varying, 'INVALID_CREDENTIALS'::character varying, 'UNREACHABLE'::character varying, 'DISABLED'::character varying])::text[]))),
    CONSTRAINT ck_provider_connections_limits CHECK ((((max_inflight IS NULL) OR (max_inflight > 0)) AND ((max_queue IS NULL) OR (max_queue >= 0)) AND ((window_token_budget IS NULL) OR (window_token_budget > 0)) AND ((window_seconds IS NULL) OR (window_seconds > 0)))),
    CONSTRAINT ck_provider_connections_proxy_selection CHECK (((proxy_selection IS NULL) OR ((proxy_selection)::text = ANY ((ARRAY['system'::character varying, 'direct'::character varying])::text[])) OR ((proxy_selection)::text ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$'::text)))
);


--
-- Name: COLUMN provider_connections.model_discovery_url; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.provider_connections.model_discovery_url IS 'Optional absolute http(s) model-list URL; NULL falls back to {base_url}/models. Only used when model_discovery = remote-models.';


--
-- Name: COLUMN provider_connections.proxy_selection; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.provider_connections.proxy_selection IS 'D-2034 Provider outbound mode: NULL/system follows the host proxy; direct bypasses it. proxy:<key> is post-MVP.';


--
-- Name: provider_credential_leases; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.provider_credential_leases (
    id uuid NOT NULL,
    lease_hash character varying(128) NOT NULL,
    provider_connection_id uuid NOT NULL,
    user_id uuid NOT NULL,
    workspace_id uuid,
    session_id uuid,
    run_id uuid,
    provider_id character varying(128) NOT NULL,
    model character varying(255) NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    redeemed_at timestamp with time zone,
    revoked_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: proxy_instance_policy; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.proxy_instance_policy (
    exit_kind character varying(32) NOT NULL,
    default_selection character varying(74) NOT NULL,
    approved_proxy_keys text[] DEFAULT '{}'::text[] NOT NULL,
    allow_direct boolean DEFAULT true NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_proxy_instance_policy_approved CHECK (((array_ndims(approved_proxy_keys) IS NULL) OR (array_ndims(approved_proxy_keys) = 1))),
    CONSTRAINT ck_proxy_instance_policy_default_selection CHECK ((((default_selection)::text = ANY ((ARRAY['system'::character varying, 'direct'::character varying])::text[])) OR ((default_selection)::text ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$'::text))),
    CONSTRAINT ck_proxy_instance_policy_exit_kind CHECK (((exit_kind)::text = ANY ((ARRAY['provider_connection'::character varying, 'remote_mcp'::character varying, 'node_download'::character varying])::text[])))
);


--
-- Name: TABLE proxy_instance_policy; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.proxy_instance_policy IS 'D-2034 instance outbound mode: system follows the host proxy, direct bypasses it; registry narrowing is post-MVP.';


--
-- Name: proxy_registry; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.proxy_registry (
    id uuid NOT NULL,
    proxy_key character varying(64) NOT NULL,
    label character varying(255) NOT NULL,
    protocol character varying(16) NOT NULL,
    host character varying(255) NOT NULL,
    port integer NOT NULL,
    credential_id uuid,
    no_proxy text[],
    exit_kind character varying(32) NOT NULL,
    health_status character varying(24) DEFAULT 'unknown'::character varying NOT NULL,
    health_message character varying(512),
    health_checked_at timestamp with time zone,
    enabled boolean DEFAULT true NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_proxy_registry_exit_kind CHECK (((exit_kind)::text = ANY ((ARRAY['provider_connection'::character varying, 'remote_mcp'::character varying, 'node_download'::character varying])::text[]))),
    CONSTRAINT ck_proxy_registry_health_status CHECK (((health_status)::text = ANY ((ARRAY['unknown'::character varying, 'healthy'::character varying, 'unreachable'::character varying, 'auth_failed'::character varying, 'disabled'::character varying])::text[]))),
    CONSTRAINT ck_proxy_registry_host CHECK (((length(btrim((host)::text)) >= 1) AND (length(btrim((host)::text)) <= 255))),
    CONSTRAINT ck_proxy_registry_key CHECK ((((proxy_key)::text ~ '^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$'::text) AND ("right"((proxy_key)::text, 1) !~ '[._-]'::text))),
    CONSTRAINT ck_proxy_registry_label CHECK (((length(btrim((label)::text)) >= 1) AND (length(btrim((label)::text)) <= 255))),
    CONSTRAINT ck_proxy_registry_no_proxy_dimensions CHECK (((no_proxy IS NULL) OR (array_ndims(no_proxy) IS NULL) OR (array_ndims(no_proxy) = 1))),
    CONSTRAINT ck_proxy_registry_port CHECK (((port >= 1) AND (port <= 65535))),
    CONSTRAINT ck_proxy_registry_protocol CHECK (((protocol)::text = ANY ((ARRAY['http'::character varying, 'https'::character varying, 'connect'::character varying, 'socks5'::character varying])::text[])))
);


--
-- Name: TABLE proxy_registry; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.proxy_registry IS 'D-2004 §2 instance proxy registry: one approved proxy per exit kind; credentials are references only.';


--
-- Name: COLUMN proxy_registry.no_proxy; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.proxy_registry.no_proxy IS 'Host suffixes / CIDR entries that bypass this proxy; matching happens in ProxyNoProxyMatcher.';


--
-- Name: proxy_run_freeze; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.proxy_run_freeze (
    run_id uuid NOT NULL,
    exit_kind character varying(32) NOT NULL,
    selection character varying(74) NOT NULL,
    registry_revision bigint DEFAULT 0 NOT NULL,
    frozen_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_proxy_run_freeze_exit_kind CHECK (((exit_kind)::text = ANY ((ARRAY['provider_connection'::character varying, 'remote_mcp'::character varying, 'node_download'::character varying])::text[]))),
    CONSTRAINT ck_proxy_run_freeze_selection CHECK ((((selection)::text = ANY ((ARRAY['system'::character varying, 'direct'::character varying])::text[])) OR ((selection)::text ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$'::text)))
);


--
-- Name: TABLE proxy_run_freeze; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.proxy_run_freeze IS 'D-2004 §4 Run-frozen proxy selection; later registry or default edits never change this row.';


--
-- Name: proxy_session_selection; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.proxy_session_selection (
    session_id uuid NOT NULL,
    exit_kind character varying(32) NOT NULL,
    selection character varying(74) NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_proxy_session_selection_exit_kind CHECK (((exit_kind)::text = ANY ((ARRAY['provider_connection'::character varying, 'remote_mcp'::character varying, 'node_download'::character varying])::text[]))),
    CONSTRAINT ck_proxy_session_selection_selection CHECK ((((selection)::text = ANY ((ARRAY['system'::character varying, 'direct'::character varying])::text[])) OR ((selection)::text ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$'::text)))
);


--
-- Name: TABLE proxy_session_selection; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.proxy_session_selection IS 'D-2004 §2 session final proxy selection; no new boundaries can be declared here.';


--
-- Name: proxy_workspace_policy; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.proxy_workspace_policy (
    workspace_id uuid NOT NULL,
    exit_kind character varying(32) NOT NULL,
    selection character varying(74),
    revision bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_proxy_workspace_policy_exit_kind CHECK (((exit_kind)::text = ANY ((ARRAY['provider_connection'::character varying, 'remote_mcp'::character varying, 'node_download'::character varying])::text[]))),
    CONSTRAINT ck_proxy_workspace_policy_selection CHECK (((selection IS NULL) OR ((selection)::text = ANY ((ARRAY['system'::character varying, 'direct'::character varying])::text[])) OR ((selection)::text ~ '^proxy:[A-Za-z0-9][A-Za-z0-9._-]{0,63}$'::text)))
);


--
-- Name: TABLE proxy_workspace_policy; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.proxy_workspace_policy IS 'D-2004 §2 workspace narrowing inside the instance approved set; NULL inherits the instance default.';


--
-- Name: run_checkpoints; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.run_checkpoints (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    slice_ref text,
    captured_at timestamp with time zone,
    source_run_id uuid,
    source_session_id uuid,
    predecessor_ref text,
    changed_files text DEFAULT '[]'::text NOT NULL,
    opaque_nested_repos text DEFAULT '[]'::text NOT NULL,
    state character varying(32) DEFAULT 'captured'::character varying NOT NULL,
    unrollable_reason character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    revert_state character varying(16) DEFAULT 'none'::character varying NOT NULL,
    revert_ref text,
    revert_summary text,
    reverted_at timestamp with time zone,
    revert_attempt_count integer DEFAULT 0 NOT NULL,
    root_id character varying(64) NOT NULL,
    CONSTRAINT ck_run_checkpoints_revert_state CHECK (((revert_state)::text = ANY ((ARRAY['none'::character varying, 'rolled_back'::character varying, 'partial'::character varying, 'failed'::character varying])::text[]))),
    CONSTRAINT ck_run_checkpoints_state CHECK (((state)::text = ANY ((ARRAY['captured'::character varying, 'abnormal-captured'::character varying, 'degraded'::character varying, 'expired'::character varying])::text[])))
);


--
-- Name: scheduled_tasks; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.scheduled_tasks (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    user_id uuid NOT NULL,
    trigger_kind character varying(16) NOT NULL,
    cron_expr character varying(120),
    timezone character varying(64) NOT NULL,
    target_kind character varying(24) NOT NULL,
    target_session_id uuid,
    prompt text,
    payload jsonb,
    status character varying(16) NOT NULL,
    next_fire_at timestamp with time zone,
    expires_at timestamp with time zone,
    missed_count integer DEFAULT 0 NOT NULL,
    last_missed_at timestamp with time zone,
    missed_reason character varying(64),
    last_run_id uuid,
    cancel_reason character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    agent_principal_id uuid,
    interval_seconds integer,
    origin text DEFAULT 'user'::text NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    CONSTRAINT ck_scheduled_tasks_cron_expr CHECK (((((trigger_kind)::text = 'cron'::text) AND (cron_expr IS NOT NULL)) OR (((trigger_kind)::text = 'delay_once'::text) AND (cron_expr IS NULL)) OR (((trigger_kind)::text = 'interval'::text) AND (cron_expr IS NULL)))),
    CONSTRAINT ck_scheduled_tasks_expires_at CHECK (((((trigger_kind)::text = 'delay_once'::text) AND (expires_at IS NOT NULL)) OR (((trigger_kind)::text = 'cron'::text) AND (expires_at IS NULL)) OR (((trigger_kind)::text = 'interval'::text) AND (expires_at IS NULL)))),
    CONSTRAINT ck_scheduled_tasks_interval CHECK (((((trigger_kind)::text = 'interval'::text) AND (interval_seconds IS NOT NULL) AND (interval_seconds >= 60)) OR (((trigger_kind)::text <> 'interval'::text) AND (interval_seconds IS NULL)))),
    CONSTRAINT ck_scheduled_tasks_prompt CHECK (((((target_kind)::text = 'session_wakeup'::text) AND (prompt IS NOT NULL)) OR (((target_kind)::text = 'participant_wake'::text) AND (payload IS NOT NULL)) OR (((target_kind)::text = 'calendar_reminder'::text) AND (payload IS NOT NULL)) OR (((target_kind)::text = 'job_dispatch'::text) AND (payload IS NOT NULL)))),
    CONSTRAINT ck_scheduled_tasks_session_target CHECK ((((target_kind)::text = 'session_wakeup'::text) OR (((target_kind)::text = 'participant_wake'::text) AND (target_session_id IS NOT NULL) AND (prompt IS NULL)) OR (((target_kind)::text = 'calendar_reminder'::text) AND (target_session_id IS NULL) AND (prompt IS NULL)) OR (((target_kind)::text = 'job_dispatch'::text) AND (target_session_id IS NULL) AND (prompt IS NULL)))),
    CONSTRAINT ck_scheduled_tasks_status CHECK (((status)::text = ANY ((ARRAY['scheduled'::character varying, 'firing'::character varying, 'missed'::character varying, 'expired'::character varying, 'cancelled'::character varying, 'completed'::character varying])::text[]))),
    CONSTRAINT ck_scheduled_tasks_target_kind CHECK (((target_kind)::text = ANY ((ARRAY['session_wakeup'::character varying, 'job_dispatch'::character varying, 'participant_wake'::character varying, 'calendar_reminder'::character varying])::text[]))),
    CONSTRAINT ck_scheduled_tasks_trigger_kind CHECK (((trigger_kind)::text = ANY ((ARRAY['delay_once'::character varying, 'cron'::character varying, 'interval'::character varying])::text[])))
);


--
-- Name: COLUMN scheduled_tasks.status; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.scheduled_tasks.status IS 'legacy time-source/disposition vocabulary; firing/missed are not action outcomes after task-1712';


--
-- Name: COLUMN scheduled_tasks.next_fire_at; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.scheduled_tasks.next_fire_at IS 'Next scheduled fire instant (UTC). NULL = no scheduled instant (event-triggered rows, D-1706 ③); a NULL row is invisible to the due scan and unclaimable by claimToFiring.';


--
-- Name: COLUMN scheduled_tasks.missed_count; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.scheduled_tasks.missed_count IS 'legacy time-source stall count; never an action retry ledger';


--
-- Name: COLUMN scheduled_tasks.enabled; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.scheduled_tasks.enabled IS 'task-1712: due-scan gate; terminal/disposed rows are disabled';


--
-- Name: scratchpad_containers; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.scratchpad_containers (
    id uuid NOT NULL,
    owner_principal_type character varying(24) NOT NULL,
    owner_principal_id uuid NOT NULL,
    home_scope character varying(16) DEFAULT 'instance'::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT scratchpad_notebooks_home_scope_check CHECK (((home_scope)::text = 'instance'::text)),
    CONSTRAINT scratchpad_notebooks_owner_principal_type_check CHECK (((owner_principal_type)::text = ANY ((ARRAY['user'::character varying, 'agent_principal'::character varying])::text[])))
);

ALTER TABLE ONLY public.scratchpad_containers FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE scratchpad_containers; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.scratchpad_containers IS 'task-2205: one private scratchpad container per owner principal; owner is the only visibility boundary.';


--
-- Name: scratchpad_notebooks; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.scratchpad_notebooks (
    id uuid NOT NULL,
    container_id uuid NOT NULL,
    title character varying(200) NOT NULL,
    body_markdown text DEFAULT ''::text NOT NULL,
    revision bigint DEFAULT 0 NOT NULL,
    last_op_key character varying(128),
    last_op_hash character varying(64),
    ttl_days smallint DEFAULT 7 NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    archived_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_scratchpad_notebook_capacity CHECK ((octet_length(body_markdown) <= 1048576)),
    CONSTRAINT scratchpad_notebooks_last_op_hash_check1 CHECK (((last_op_hash IS NULL) OR ((last_op_hash)::text ~ '^[0-9a-f]{64}$'::text))),
    CONSTRAINT scratchpad_notebooks_revision_check1 CHECK ((revision >= 0)),
    CONSTRAINT scratchpad_notebooks_title_check CHECK (((length(btrim((title)::text)) >= 1) AND (length(btrim((title)::text)) <= 200))),
    CONSTRAINT scratchpad_notebooks_ttl_days_check1 CHECK ((ttl_days = ANY (ARRAY[3, 7, 14])))
);

ALTER TABLE ONLY public.scratchpad_notebooks FORCE ROW LEVEL SECURITY;


--
-- Name: TABLE scratchpad_notebooks; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.scratchpad_notebooks IS 'task-2205: independent private text units inside one scratchpad container; archived_at is recoverable soft delete.';


--
-- Name: session_allowed_config; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_allowed_config (
    session_id uuid NOT NULL,
    key text NOT NULL,
    constraint_json jsonb NOT NULL,
    source_layer text NOT NULL,
    snapshot_at timestamp with time zone NOT NULL,
    CONSTRAINT session_allowed_config_constraint_json_check CHECK ((jsonb_typeof(constraint_json) = 'object'::text))
);


--
-- Name: session_branches; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_branches (
    id uuid NOT NULL,
    session_id uuid NOT NULL,
    parent_branch_id uuid,
    fork_point_message_id uuid,
    fork_point_run_id uuid,
    fork_point_sequence bigint,
    idempotency_key character varying(128),
    request_hash character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_session_branches_child_fields CHECK (((parent_branch_id IS NULL) OR ((fork_point_message_id IS NOT NULL) AND (fork_point_run_id IS NOT NULL) AND (fork_point_sequence IS NOT NULL) AND (idempotency_key IS NOT NULL) AND (request_hash IS NOT NULL)))),
    CONSTRAINT ck_session_branches_root_fields CHECK (((parent_branch_id IS NOT NULL) OR ((fork_point_message_id IS NULL) AND (fork_point_run_id IS NULL) AND (fork_point_sequence IS NULL) AND (idempotency_key IS NULL) AND (request_hash IS NULL))))
);


--
-- Name: session_config_overrides; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_config_overrides (
    session_id uuid NOT NULL,
    config_key character varying(200) NOT NULL,
    value text,
    revision bigint DEFAULT 1 NOT NULL,
    updated_by character varying(64),
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: TABLE session_config_overrides; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.session_config_overrides IS 'task-1859: Session desired values; sessions.config_snapshot stores the clamped effective values';


--
-- Name: session_draft_files; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_draft_files (
    session_id uuid NOT NULL,
    file_id uuid NOT NULL,
    "position" integer NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_session_draft_files_position CHECK (("position" >= 0))
);


--
-- Name: session_follow_up_items; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_follow_up_items (
    id uuid NOT NULL,
    session_id uuid NOT NULL,
    queue_sequence bigint NOT NULL,
    idempotency_key character varying(128) NOT NULL,
    request_hash character varying(64) NOT NULL,
    content text,
    attachment_refs jsonb DEFAULT '[]'::jsonb NOT NULL,
    branch_id uuid NOT NULL,
    tool_mode character varying(20) DEFAULT 'none'::character varying NOT NULL,
    tool_timeouts jsonb DEFAULT '{}'::jsonb NOT NULL,
    provider character varying(50),
    model character varying(100),
    status character varying(16) DEFAULT 'queued'::character varying NOT NULL,
    pause_reason character varying(64),
    anchor_run_id uuid,
    pause_run_id uuid,
    child_run_id uuid,
    child_message_id uuid,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    admitted_at timestamp with time zone,
    completed_at timestamp with time zone,
    withdrawn_at timestamp with time zone,
    source_kind character varying(16),
    from_session_id uuid,
    expected_revision integer,
    CONSTRAINT ck_follow_up_expected_revision CHECK (((expected_revision IS NULL) OR (expected_revision >= 0))),
    CONSTRAINT ck_follow_up_source_kind CHECK (((source_kind IS NULL) OR ((source_kind)::text = ANY ((ARRAY['human'::character varying, 'agent_steer'::character varying])::text[])))),
    CONSTRAINT ck_follow_up_steer_requires_source CHECK ((((source_kind)::text IS DISTINCT FROM 'agent_steer'::text) OR (from_session_id IS NOT NULL))),
    CONSTRAINT ck_session_follow_up_items_attachment_refs_array CHECK ((jsonb_typeof(attachment_refs) = 'array'::text)),
    CONSTRAINT ck_session_follow_up_items_provider_model_pair CHECK (((provider IS NULL) = (model IS NULL))),
    CONSTRAINT ck_session_follow_up_items_queue_sequence CHECK ((queue_sequence > 0)),
    CONSTRAINT ck_session_follow_up_items_status CHECK (((status)::text = ANY ((ARRAY['queued'::character varying, 'paused'::character varying, 'admitted'::character varying, 'completed'::character varying, 'withdrawn'::character varying])::text[]))),
    CONSTRAINT ck_session_follow_up_items_tool_mode CHECK (((tool_mode)::text = ANY ((ARRAY['none'::character varying, 'workspace'::character varying])::text[]))),
    CONSTRAINT ck_session_follow_up_items_tool_timeouts_object CHECK ((jsonb_typeof(tool_timeouts) = 'object'::text))
);


--
-- Name: TABLE session_follow_up_items; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.session_follow_up_items IS 'CP-owned durable FIFO of user Follow-up request payloads before ChatRun admission';


--
-- Name: COLUMN session_follow_up_items.attachment_refs; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.session_follow_up_items.attachment_refs IS 'JSON array of File UUID strings; admission revalidates ownership and links each File to the child user Message';


--
-- Name: COLUMN session_follow_up_items.branch_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.session_follow_up_items.branch_id IS 'Logical branch reference fixed at enqueue; admission revalidates visibility/existence and pauses instead of switching branches';


--
-- Name: COLUMN session_follow_up_items.status; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.session_follow_up_items.status IS 'Queue state owned by FollowUpQueueService; ChatRun status remains execution source after admission';


--
-- Name: COLUMN session_follow_up_items.source_kind; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.session_follow_up_items.source_kind IS 'task-188 S3 steer attribution: NULL = pre-existing/human Follow-up | human | agent_steer (Lead 指挥插话)';


--
-- Name: COLUMN session_follow_up_items.from_session_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.session_follow_up_items.from_session_id IS 'the steering Session for agent_steer rows; NULL otherwise (no FK: attribution survives the steering Session)';


--
-- Name: COLUMN session_follow_up_items.expected_revision; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.session_follow_up_items.expected_revision IS 'ADVISORY-ONLY (D-1830): the board revision the steering Lead assumed; echoed for the reader, never a queue CAS gate. It gets its own column because tool_timeouts is a tool-name-to-seconds map that admission actually reads — parking an unrelated integer there would fake a tool called "expectedRevision".';


--
-- Name: session_fork_requests; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_fork_requests (
    child_session_id uuid NOT NULL,
    source_session_id uuid NOT NULL,
    idempotency_key character varying(128) NOT NULL,
    request_hash character varying(64) NOT NULL,
    state character varying(24) NOT NULL,
    cleanup_ref text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    last_error_code character varying(128),
    CONSTRAINT ck_session_fork_requests_hash CHECK ((length((request_hash)::text) = 64)),
    CONSTRAINT ck_session_fork_requests_state CHECK (((state)::text = ANY ((ARRAY['copying'::character varying, 'cleanup_pending'::character varying, 'retryable'::character varying, 'completed'::character varying])::text[])))
);


--
-- Name: session_grants; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_grants (
    session_id uuid NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    mcp_servers jsonb,
    tool_names jsonb,
    skill_ids jsonb,
    credential_ids jsonb,
    updated_by uuid,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_session_grants_credential_ids CHECK (((credential_ids IS NULL) OR (jsonb_typeof(credential_ids) = 'array'::text))),
    CONSTRAINT ck_session_grants_mcp_servers CHECK (((mcp_servers IS NULL) OR (jsonb_typeof(mcp_servers) = 'array'::text))),
    CONSTRAINT ck_session_grants_revision CHECK ((revision >= 1)),
    CONSTRAINT ck_session_grants_skill_ids CHECK (((skill_ids IS NULL) OR (jsonb_typeof(skill_ids) = 'array'::text))),
    CONSTRAINT ck_session_grants_tool_names CHECK (((tool_names IS NULL) OR (jsonb_typeof(tool_names) = 'array'::text)))
);


--
-- Name: TABLE session_grants; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.session_grants IS 'task-2207: the Session''s own grant (narrowing only); NULL=inherit, []=none';


--
-- Name: session_participant_cursors; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_participant_cursors (
    participant_id uuid NOT NULL,
    last_read_event_seq bigint DEFAULT 0 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL
);


--
-- Name: session_participants; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_participants (
    id uuid NOT NULL,
    session_id uuid NOT NULL,
    principal_kind text NOT NULL,
    principal_id uuid NOT NULL,
    role text NOT NULL,
    order_index integer NOT NULL,
    wake_policy text DEFAULT 'MENTION'::text NOT NULL,
    respond_policy text DEFAULT 'WHEN_MENTIONED'::text NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    disabled_at timestamp with time zone,
    wake_config jsonb,
    delivery_defaults text[],
    session_permission text[],
    CONSTRAINT ck_session_participants_delivery_defaults CHECK (((delivery_defaults IS NULL) OR ((delivery_defaults <@ ARRAY['to'::text, 'cc'::text, 'mention_only'::text]) AND ((array_ndims(delivery_defaults) IS NULL) OR (array_ndims(delivery_defaults) = 1)) AND (array_position(delivery_defaults, NULL::text) IS NULL) AND (cardinality(array_positions(delivery_defaults, 'to'::text)) <= 1) AND (cardinality(array_positions(delivery_defaults, 'cc'::text)) <= 1) AND (cardinality(array_positions(delivery_defaults, 'mention_only'::text)) <= 1)))),
    CONSTRAINT ck_session_participants_kind CHECK ((principal_kind = ANY (ARRAY['HUMAN'::text, 'AGENT'::text]))),
    CONSTRAINT ck_session_participants_respond CHECK ((respond_policy = ANY (ARRAY['ALWAYS'::text, 'WHEN_MENTIONED'::text, 'JUDGE'::text, 'MUTED'::text]))),
    CONSTRAINT ck_session_participants_role CHECK ((role = ANY (ARRAY['MEMBER'::text, 'GUARD'::text]))),
    CONSTRAINT ck_session_participants_schedule_needs_config CHECK (((wake_policy <> 'SCHEDULE'::text) OR (wake_config IS NOT NULL))),
    CONSTRAINT ck_session_participants_wake CHECK ((wake_policy = ANY (ARRAY['ALL_MESSAGES'::text, 'MENTION'::text, 'SCHEDULE'::text])))
);


--
-- Name: COLUMN session_participants.session_permission; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.session_participants.session_permission IS 'task-1688: compact JSON permission atoms; NULL inherits the principal base permission';


--
-- Name: session_plugin_bindings; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_plugin_bindings (
    session_id uuid NOT NULL,
    binding_id uuid NOT NULL,
    snapshot jsonb NOT NULL,
    revision integer DEFAULT 1 NOT NULL,
    attached_at timestamp with time zone DEFAULT now() NOT NULL,
    detached_at timestamp with time zone,
    CONSTRAINT ck_session_plugin_bindings_detach_order CHECK (((detached_at IS NULL) OR (detached_at >= attached_at))),
    CONSTRAINT ck_session_plugin_bindings_revision CHECK ((revision >= 1)),
    CONSTRAINT ck_session_plugin_bindings_snapshot_object CHECK ((jsonb_typeof(snapshot) = 'object'::text))
);


--
-- Name: session_temporary_grants; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.session_temporary_grants (
    id uuid NOT NULL,
    session_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    principal_id uuid NOT NULL,
    permissions jsonb NOT NULL,
    granted_by_user_id uuid NOT NULL,
    granted_at timestamp with time zone DEFAULT now() NOT NULL,
    expires_at timestamp with time zone NOT NULL,
    revoked_at timestamp with time zone,
    revoked_by_user_id uuid,
    CONSTRAINT ck_stg_expiry CHECK ((expires_at > granted_at)),
    CONSTRAINT ck_stg_revocation CHECK (((revoked_at IS NULL) = (revoked_by_user_id IS NULL)))
);


--
-- Name: TABLE session_temporary_grants; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.session_temporary_grants IS 'task-124 / DSD-1509: session-scoped temporary capability tokens (exec-sensitive paths). Live rows are a session-only override of the per-level atom holding test; expiry and revocation are filtered in SQL, never by a scheduled sweep.';


--
-- Name: COLUMN session_temporary_grants.principal_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.session_temporary_grants.principal_id IS 'Leaf agent principal the token was issued to; a token never follows a delegation to another principal (leaf-only, DSD-1509 G3).';


--
-- Name: COLUMN session_temporary_grants.permissions; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.session_temporary_grants.permissions IS 'Atom array in the grants.permissions shape: [{actionClass, resource?}]. resource is matched with the same matcher grants use (ResourceIdentity for fs: declaration keys, LayeredPolicyResolver otherwise).';


--
-- Name: COLUMN session_temporary_grants.expires_at; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.session_temporary_grants.expires_at IS 'Hard TTL: the row authorizes nothing at or after this instant (SQL predicate, no clock-dependent job). Bounded to 60s..8h by the creation face.';


--
-- Name: COLUMN session_temporary_grants.revoked_at; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.session_temporary_grants.revoked_at IS 'Set by DELETE .../temporary-grants/{grantId}; a revoked row authorizes nothing from the same transaction on (the evaluation read is uncached).';


--
-- Name: sessions; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.sessions (
    id uuid NOT NULL,
    workspace_id uuid,
    user_id uuid NOT NULL,
    title character varying(255),
    model_provider character varying(50),
    model_name character varying(100),
    provider_connection_id uuid,
    connection_revision bigint,
    archived boolean DEFAULT false NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    approval_mode character varying(16),
    spawned_from_session_id uuid,
    spawned_from_run_id uuid,
    spawned_at timestamp with time zone,
    kind character varying(16),
    delete_requested_at timestamp with time zone,
    context_template_layer character varying(16),
    context_template_id uuid,
    context_template_version integer,
    conversation_thread_id uuid,
    config_snapshot jsonb NOT NULL,
    isolation_mode text DEFAULT 'workspace'::text NOT NULL,
    working_root_id uuid,
    CONSTRAINT ck_sessions_approval_mode CHECK (((approval_mode IS NULL) OR ((approval_mode)::text = ANY ((ARRAY['manual'::character varying, 'auto'::character varying])::text[])))),
    CONSTRAINT ck_sessions_context_template_layer CHECK (((context_template_layer)::text = ANY ((ARRAY['instance'::character varying, 'user'::character varying, 'workspace'::character varying])::text[]))),
    CONSTRAINT ck_sessions_context_template_tuple CHECK ((((context_template_layer IS NULL) AND (context_template_id IS NULL) AND (context_template_version IS NULL)) OR ((context_template_layer IS NOT NULL) AND (context_template_id IS NOT NULL) AND (context_template_version IS NOT NULL)))),
    CONSTRAINT ck_sessions_context_template_version CHECK ((context_template_version > 0)),
    CONSTRAINT ck_sessions_isolation_mode CHECK ((isolation_mode = ANY (ARRAY['scoped'::text, 'workspace'::text]))),
    CONSTRAINT ck_sessions_kind CHECK (((kind IS NULL) OR ((kind)::text = ANY ((ARRAY['spawn'::character varying, 'fork'::character varying])::text[])))),
    CONSTRAINT ck_sessions_provenance_shape CHECK ((((spawned_from_session_id IS NULL) AND (spawned_from_run_id IS NULL) AND (spawned_at IS NULL) AND (kind IS NULL)) OR ((spawned_from_session_id IS NOT NULL) AND (spawned_from_run_id IS NOT NULL) AND (spawned_at IS NOT NULL) AND (kind IS NOT NULL))))
);


--
-- Name: COLUMN sessions.approval_mode; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.sessions.approval_mode IS 'task-1697: explicit manual/auto session override; NULL inherits approval-policy.mode';


--
-- Name: COLUMN sessions.context_template_layer; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.sessions.context_template_layer IS 'Explicit source layer for the immutable Context Template revision bound to this Session';


--
-- Name: COLUMN sessions.context_template_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.sessions.context_template_id IS 'Stable Context Template UUID; revisions are append-only in the referenced config layer';


--
-- Name: COLUMN sessions.context_template_version; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.sessions.context_template_version IS 'Immutable Context Template revision pinned for this Session';


--
-- Name: COLUMN sessions.conversation_thread_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.sessions.conversation_thread_id IS 'PLAN-0646 MVP: the thread this session belongs to (nullable; existing sessions stay unchanged).';


--
-- Name: COLUMN sessions.config_snapshot; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.sessions.config_snapshot IS 'DEV-017 §3: frozen session configuration document; every creation path writes one, child sessions inherit the parent (src=inherited), upper-layer changes never rewrite it';


--
-- Name: COLUMN sessions.isolation_mode; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.sessions.isolation_mode IS 'D-1982: scoped = per-run minimal root set; workspace = whole workspace at write. Only affects the next run.';


--
-- Name: COLUMN sessions.working_root_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.sessions.working_root_id IS 'task-2088 optional Session working-root override; NULL inherits the Workspace default at Run admission.';


--
-- Name: skill_bindings; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.skill_bindings (
    id uuid NOT NULL,
    skill_id uuid NOT NULL,
    subject_type character varying(24) NOT NULL,
    subject_id uuid NOT NULL,
    scope_type character varying(16) NOT NULL,
    scope_id uuid,
    created_by_user_id uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_skill_bindings_scope CHECK (((((scope_type)::text = 'instance'::text) AND (scope_id IS NULL)) OR (((scope_type)::text = 'workspace'::text) AND (scope_id IS NOT NULL)))),
    CONSTRAINT ck_skill_bindings_scope_type CHECK (((scope_type)::text = ANY ((ARRAY['instance'::character varying, 'workspace'::character varying])::text[]))),
    CONSTRAINT ck_skill_bindings_subject_type CHECK (((subject_type)::text = ANY ((ARRAY['user'::character varying, 'agent_principal'::character varying])::text[])))
);


--
-- Name: skills; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.skills (
    id uuid NOT NULL,
    name text NOT NULL,
    definition_scope_type character varying(16) NOT NULL,
    definition_scope_id uuid,
    description text NOT NULL,
    body text NOT NULL,
    body_tokens_est integer NOT NULL,
    oversize boolean DEFAULT false NOT NULL,
    attachments jsonb DEFAULT '[]'::jsonb NOT NULL,
    trusted boolean DEFAULT false NOT NULL,
    source_path text NOT NULL,
    content_hash text NOT NULL,
    version integer DEFAULT 1 NOT NULL,
    created_by_user_id uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    definition_scope_user_id uuid,
    CONSTRAINT ck_skills_definition_scope CHECK (((((definition_scope_type)::text = 'instance'::text) AND (definition_scope_id IS NULL) AND (definition_scope_user_id IS NULL)) OR (((definition_scope_type)::text = 'workspace'::text) AND (definition_scope_id IS NOT NULL) AND (definition_scope_user_id IS NULL)) OR (((definition_scope_type)::text = 'user'::text) AND (definition_scope_id IS NULL) AND (definition_scope_user_id IS NOT NULL)))),
    CONSTRAINT ck_skills_oversize CHECK ((oversize = (body_tokens_est > 5000))),
    CONSTRAINT skills_attachments_check CHECK ((jsonb_typeof(attachments) = 'array'::text)),
    CONSTRAINT skills_body_check CHECK (((length(btrim(body, ' 	
'::text)) > 0) AND (octet_length(body) <= 262144))),
    CONSTRAINT skills_body_tokens_est_check CHECK ((body_tokens_est >= 0)),
    CONSTRAINT skills_content_hash_check CHECK ((content_hash ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT skills_description_check CHECK (((char_length(btrim(description, ' 	
'::text)) >= 1) AND (char_length(btrim(description, ' 	
'::text)) <= 1024))),
    CONSTRAINT skills_name_check CHECK ((name ~ '^[a-z0-9][a-z0-9._-]{0,63}$'::text)),
    CONSTRAINT skills_source_path_check CHECK (((length(source_path) >= 1) AND (length(source_path) <= 512))),
    CONSTRAINT skills_version_check CHECK ((version >= 1))
);


--
-- Name: task_execution_links; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.task_execution_links (
    id uuid NOT NULL,
    task_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    session_id uuid,
    run_id uuid,
    agent_principal_id uuid,
    retired_at timestamp with time zone,
    retired_by_user_id uuid,
    created_by_user_id uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_task_execution_links_target CHECK (((session_id IS NOT NULL) OR (run_id IS NOT NULL) OR (agent_principal_id IS NOT NULL)))
);


--
-- Name: TABLE task_execution_links; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.task_execution_links IS 'task-1649 many-to-many execution slice; retiring one old Session link never deletes the task';


--
-- Name: task_items; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.task_items (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    task_plan_id uuid NOT NULL,
    title text NOT NULL,
    status character varying(32) DEFAULT 'pending'::character varying NOT NULL,
    depends_on uuid,
    evidence text,
    "position" integer DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_task_items_status CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'in_progress'::character varying, 'completed'::character varying, 'blocked'::character varying, 'cancelled'::character varying])::text[])))
);


--
-- Name: task_plans; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.task_plans (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    run_id uuid NOT NULL,
    session_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    goal text,
    current_item_id uuid,
    state character varying(32) DEFAULT 'active'::character varying NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_task_plans_state CHECK (((state)::text = ANY ((ARRAY['active'::character varying, 'completed'::character varying, 'cancelled'::character varying])::text[])))
);


--
-- Name: team_tasks; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.team_tasks (
    id uuid NOT NULL,
    task_no bigint NOT NULL,
    subject character varying(200) NOT NULL,
    description text,
    status character varying(16) DEFAULT 'pending'::character varying NOT NULL,
    owner_session_id uuid,
    owner_name character varying(64),
    blocked_by jsonb DEFAULT '[]'::jsonb NOT NULL,
    write_scopes jsonb DEFAULT '[]'::jsonb NOT NULL,
    created_by_session_id uuid NOT NULL,
    created_by_participant_id uuid,
    team_root_session_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    revision bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT team_tasks_status_check CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'in_progress'::character varying, 'completed'::character varying, 'deleted'::character varying])::text[])))
);


--
-- Name: TABLE team_tasks; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.team_tasks IS 'task-188 MVP⑤ shared team-task board: one board per tree (root session); advisory CAS lifecycle, no leased claims (bl-354)';


--
-- Name: COLUMN team_tasks.team_root_session_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.team_tasks.team_root_session_id IS 'the tree root session that owns the board; recomputed on every read by DelegationChainWalker — the stored value is the write-time snapshot';


--
-- Name: COLUMN team_tasks.revision; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.team_tasks.revision IS 'advisory CAS revision: monotonic +1 on every successful mutation; readers see it but never gate on it';


--
-- Name: terminal_sandboxes; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.terminal_sandboxes (
    id uuid NOT NULL,
    invocation_id uuid NOT NULL,
    terminal_id text,
    sandbox_id text,
    ephemeral_workspace_path text,
    run_id uuid NOT NULL,
    session_id uuid,
    workspace_id uuid NOT NULL,
    user_id uuid NOT NULL,
    agent_user_name text,
    agent_user_sid text,
    status character varying(16) NOT NULL,
    status_reason character varying(64),
    started_at timestamp with time zone NOT NULL,
    failed_at timestamp with time zone,
    released_at timestamp with time zone,
    release_reason character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_terminal_sandboxes_status CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'active'::character varying, 'failed'::character varying, 'unknown'::character varying, 'released'::character varying, 'orphaned'::character varying])::text[])))
);


--
-- Name: TABLE terminal_sandboxes; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.terminal_sandboxes IS 'task-1726: CP projection of Runtime IsolationSession terminals; not an authorization source';


--
-- Name: COLUMN terminal_sandboxes.invocation_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.terminal_sandboxes.invocation_id IS 'Stable MCP invocation identity; one invocation owns at most one terminal row';


--
-- Name: COLUMN terminal_sandboxes.ephemeral_workspace_path; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.terminal_sandboxes.ephemeral_workspace_path IS 'Shared staging directory returned by MXC provision; caller and sandbox agent user can see it';


--
-- Name: COLUMN terminal_sandboxes.run_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.terminal_sandboxes.run_id IS 'One ChatRun owns at most one state-aware terminal sandbox, including after release';


--
-- Name: COLUMN terminal_sandboxes.agent_user_name; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.terminal_sandboxes.agent_user_name IS 'OS fact only; never mapped to an XH user or agent principal';


--
-- Name: tool_descriptors; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.tool_descriptors (
    id text NOT NULL,
    display_name text NOT NULL,
    description text NOT NULL,
    source text NOT NULL,
    parameter_schema jsonb NOT NULL,
    instance_defaults jsonb NOT NULL,
    hard_bounds jsonb NOT NULL,
    configurable_levels text NOT NULL,
    capability_atom text NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_tool_descriptors_atom CHECK ((length(capability_atom) > 0)),
    CONSTRAINT ck_tool_descriptors_bounds CHECK ((jsonb_typeof(hard_bounds) = 'object'::text)),
    CONSTRAINT ck_tool_descriptors_defaults CHECK ((jsonb_typeof(instance_defaults) = 'object'::text)),
    CONSTRAINT ck_tool_descriptors_levels CHECK ((configurable_levels = ANY (ARRAY[''::text, 'instance'::text, 'workspace'::text, 'session'::text, 'instance,workspace'::text, 'instance,session'::text, 'instance,workspace,session'::text]))),
    CONSTRAINT ck_tool_descriptors_schema CHECK ((jsonb_typeof(parameter_schema) = 'object'::text)),
    CONSTRAINT ck_tool_descriptors_source CHECK ((source = ANY (ARRAY['RUNTIME'::text, 'MCP'::text])))
);


--
-- Name: TABLE tool_descriptors; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.tool_descriptors IS 'task-1857 tool descriptor: parameter schema, instance defaults, hard bounds, levels and capability atom.';


--
-- Name: tool_faces; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.tool_faces (
    id uuid NOT NULL,
    scope character varying(16) NOT NULL,
    owner_id character varying(36),
    tool character varying(128) NOT NULL,
    action_class character varying(64) NOT NULL,
    shape character varying(16) NOT NULL,
    created_by character varying(36) NOT NULL,
    created_at timestamp with time zone NOT NULL,
    updated_at timestamp with time zone NOT NULL,
    CONSTRAINT ck_tool_faces_owner CHECK (((((scope)::text = 'instance'::text) AND (owner_id IS NULL)) OR (((scope)::text <> 'instance'::text) AND (owner_id IS NOT NULL)))),
    CONSTRAINT ck_tool_faces_scope CHECK (((scope)::text = ANY ((ARRAY['instance'::character varying, 'workspace'::character varying])::text[]))),
    CONSTRAINT ck_tool_faces_shape CHECK (((shape)::text = ANY ((ARRAY['structured'::character varying, 'interpreter'::character varying, 'opaque'::character varying])::text[])))
);


--
-- Name: tool_settings; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.tool_settings (
    tool_id text NOT NULL,
    layer text NOT NULL,
    scope_id text NOT NULL,
    values_json jsonb NOT NULL,
    bounds_json jsonb DEFAULT '{}'::jsonb NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    updated_by text NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_tool_settings_bounds CHECK ((jsonb_typeof(bounds_json) = 'object'::text)),
    CONSTRAINT ck_tool_settings_layer CHECK ((layer = ANY (ARRAY['instance'::text, 'workspace'::text, 'session'::text]))),
    CONSTRAINT ck_tool_settings_scope CHECK ((((layer = 'instance'::text) AND (scope_id = '-'::text)) OR ((layer = 'workspace'::text) AND (scope_id <> '-'::text)) OR ((layer = 'session'::text) AND (scope_id <> '-'::text)))),
    CONSTRAINT ck_tool_settings_values CHECK ((jsonb_typeof(values_json) = 'object'::text))
);


--
-- Name: TABLE tool_settings; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.tool_settings IS 'task-1857 three-layer tool settings; workspace bounds may only narrow instance hard bounds.';


--
-- Name: trigger_deliveries; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.trigger_deliveries (
    id uuid NOT NULL,
    event_id uuid NOT NULL,
    subscription_id uuid NOT NULL,
    handler_kind character varying(16) NOT NULL,
    action_kind character varying(32) NOT NULL,
    status character varying(16) DEFAULT 'pending'::character varying NOT NULL,
    attempts smallint DEFAULT 0 NOT NULL,
    next_attempt_at timestamp with time zone DEFAULT now() NOT NULL,
    last_error character varying(1000),
    dead_letter_at timestamp with time zone,
    lease_owner character varying(80),
    lease_expires_at timestamp with time zone,
    started_at timestamp with time zone,
    finished_at timestamp with time zone,
    result_ref character varying(200),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_trigger_deliveries_action CHECK (((action_kind)::text = ANY ((ARRAY['advise'::character varying, 'decide_on_behalf'::character varying, 'notify_human'::character varying, 'wake_agent'::character varying, 'start_agent_run'::character varying, 'start_workspace_job'::character varying])::text[]))),
    CONSTRAINT ck_trigger_deliveries_attempts CHECK (((attempts >= 0) AND (attempts <= 8))),
    CONSTRAINT ck_trigger_deliveries_dead_letter CHECK ((((status)::text = 'dead_letter'::text) = (dead_letter_at IS NOT NULL))),
    CONSTRAINT ck_trigger_deliveries_handler CHECK (((handler_kind)::text = ANY ((ARRAY['advice'::character varying, 'decision'::character varying, 'automation'::character varying])::text[]))),
    CONSTRAINT ck_trigger_deliveries_status CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'leased'::character varying, 'succeeded'::character varying, 'dead_letter'::character varying, 'cancelled'::character varying])::text[])))
);


--
-- Name: TABLE trigger_deliveries; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.trigger_deliveries IS 'task-1704/1911: stable delivery id is the downstream idempotency key; advice and decision settle once, automation uses lease+CAS';


--
-- Name: trigger_events; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.trigger_events (
    id uuid NOT NULL,
    event_key character varying(200) NOT NULL,
    type character varying(80) NOT NULL,
    schema_version smallint DEFAULT 1 NOT NULL,
    workspace_id uuid NOT NULL,
    source_kind character varying(32) NOT NULL,
    source_id text NOT NULL,
    actor_kind character varying(16) NOT NULL,
    actor_id text NOT NULL,
    subject_type character varying(64) NOT NULL,
    subject_id text NOT NULL,
    subject_revision bigint,
    visibility character varying(16) NOT NULL,
    occurred_at timestamp with time zone NOT NULL,
    recorded_at timestamp with time zone DEFAULT now() NOT NULL,
    payload jsonb NOT NULL,
    correlation_id character varying(200),
    causation_event_id uuid,
    root_event_id uuid,
    automation_depth smallint DEFAULT 0 NOT NULL,
    fanout_at timestamp with time zone,
    CONSTRAINT ck_trigger_events_actor_kind CHECK (((actor_kind)::text = ANY ((ARRAY['user'::character varying, 'agent'::character varying, 'system'::character varying])::text[]))),
    CONSTRAINT ck_trigger_events_depth CHECK (((automation_depth >= 0) AND (automation_depth <= 4))),
    CONSTRAINT ck_trigger_events_payload CHECK ((jsonb_typeof(payload) = 'object'::text)),
    CONSTRAINT ck_trigger_events_schema_version CHECK ((schema_version = 1)),
    CONSTRAINT ck_trigger_events_source_kind CHECK (((source_kind)::text = ANY ((ARRAY['approval'::character varying, 'user_question'::character varying, 'run_context'::character varying, 'tool_surface'::character varying, 'skill_surface'::character varying, 'chat_run'::character varying, 'workspace_job'::character varying, 'file'::character varying, 'schedule'::character varying, 'calendar'::character varying, 'workspace_task'::character varying, 'webhook'::character varying])::text[]))),
    CONSTRAINT ck_trigger_events_type CHECK (((type)::text = ANY ((ARRAY['approval.requested'::character varying, 'user.question.asked'::character varying, 'run.context.assembled'::character varying, 'tool.surface.assembled'::character varying, 'skill.surface.assembled'::character varying, 'chat.run.terminal'::character varying, 'job.terminal'::character varying, 'workspace.file.changed'::character varying, 'schedule.due'::character varying, 'calendar.event.starting_soon'::character varying, 'workspace_task.completed'::character varying, 'webhook.received'::character varying])::text[]))),
    CONSTRAINT ck_trigger_events_visibility CHECK (((visibility)::text = ANY ((ARRAY['session'::character varying, 'workspace'::character varying, 'owner'::character varying, 'participants'::character varying])::text[])))
);


--
-- Name: TABLE trigger_events; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.trigger_events IS 'task-1704: immutable event fact and automation outbox; no business state lives here';


--
-- Name: COLUMN trigger_events.event_key; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.trigger_events.event_key IS 'global idempotency key; duplicate insert is the same fact, not a second event';


--
-- Name: COLUMN trigger_events.fanout_at; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.trigger_events.fanout_at IS 'set in the fan-out transaction; NULL means the event still needs a subscription snapshot';


--
-- Name: trigger_schedule_occurrences; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.trigger_schedule_occurrences (
    id uuid NOT NULL,
    schedule_id uuid NOT NULL,
    occurrence_key character varying(160) NOT NULL,
    scheduled_for timestamp with time zone NOT NULL,
    status character varying(16) DEFAULT 'claimed'::character varying NOT NULL,
    event_id uuid,
    claimed_at timestamp with time zone NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_trigger_schedule_occurrences_published_event CHECK (((((status)::text = 'claimed'::text) AND (event_id IS NULL)) OR (((status)::text = 'published'::text) AND (event_id IS NOT NULL)) OR ((status)::text = 'cancelled'::text))),
    CONSTRAINT ck_trigger_schedule_occurrences_status CHECK (((status)::text = ANY ((ARRAY['claimed'::character varying, 'published'::character varying, 'cancelled'::character varying])::text[])))
);


--
-- Name: TABLE trigger_schedule_occurrences; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.trigger_schedule_occurrences IS 'task-1712: one concrete time occurrence; task-1705 calendar reminders must consume this table';


--
-- Name: COLUMN trigger_schedule_occurrences.occurrence_key; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.trigger_schedule_occurrences.occurrence_key IS 'stable from schedule_id + scheduled_for; unique with schedule_id';


--
-- Name: COLUMN trigger_schedule_occurrences.event_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.trigger_schedule_occurrences.event_id IS 'the schedule.due fact written in the same transaction; NULL only before publishing commits';


--
-- Name: trigger_subscriptions; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.trigger_subscriptions (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    owner_principal_kind character varying(16) NOT NULL,
    owner_principal_id uuid NOT NULL,
    event_type character varying(80) NOT NULL,
    filter_json jsonb DEFAULT '{}'::jsonb NOT NULL,
    handler_kind character varying(16) NOT NULL,
    action_kind character varying(32) NOT NULL,
    action_spec jsonb NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    enabled_since timestamp with time zone DEFAULT now() NOT NULL,
    revision integer DEFAULT 0 NOT NULL,
    created_by_principal_kind character varying(16) NOT NULL,
    created_by_principal_id uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_trigger_subscriptions_action CHECK (((action_kind)::text = ANY ((ARRAY['advise'::character varying, 'decide_on_behalf'::character varying, 'notify_human'::character varying, 'wake_agent'::character varying, 'start_agent_run'::character varying, 'start_workspace_job'::character varying])::text[]))),
    CONSTRAINT ck_trigger_subscriptions_action_matrix CHECK (((((handler_kind)::text = 'advice'::text) AND ((action_kind)::text = 'advise'::text) AND ((event_type)::text = ANY ((ARRAY['approval.requested'::character varying, 'user.question.asked'::character varying, 'run.context.assembled'::character varying, 'tool.surface.assembled'::character varying, 'skill.surface.assembled'::character varying])::text[]))) OR (((handler_kind)::text = 'decision'::text) AND ((action_kind)::text = 'decide_on_behalf'::text) AND ((event_type)::text = ANY ((ARRAY['approval.requested'::character varying, 'user.question.asked'::character varying])::text[]))) OR (((handler_kind)::text = 'automation'::text) AND ((((action_kind)::text = ANY ((ARRAY['notify_human'::character varying, 'start_agent_run'::character varying])::text[])) AND ((event_type)::text <> ALL ((ARRAY['approval.requested'::character varying, 'user.question.asked'::character varying, 'run.context.assembled'::character varying, 'tool.surface.assembled'::character varying, 'skill.surface.assembled'::character varying])::text[]))) OR (((action_kind)::text = 'wake_agent'::text) AND ((event_type)::text = ANY ((ARRAY['chat.run.terminal'::character varying, 'schedule.due'::character varying, 'calendar.event.starting_soon'::character varying, 'workspace_task.completed'::character varying])::text[]))) OR (((action_kind)::text = 'start_workspace_job'::text) AND ((event_type)::text = ANY ((ARRAY['job.terminal'::character varying, 'workspace.file.changed'::character varying, 'schedule.due'::character varying, 'workspace_task.completed'::character varying, 'webhook.received'::character varying])::text[]))))))),
    CONSTRAINT ck_trigger_subscriptions_action_spec CHECK ((jsonb_typeof(action_spec) = 'object'::text)),
    CONSTRAINT ck_trigger_subscriptions_creator_kind CHECK (((created_by_principal_kind)::text = ANY ((ARRAY['user'::character varying, 'agent'::character varying, 'system'::character varying])::text[]))),
    CONSTRAINT ck_trigger_subscriptions_event_type CHECK (((event_type)::text = ANY ((ARRAY['approval.requested'::character varying, 'user.question.asked'::character varying, 'run.context.assembled'::character varying, 'tool.surface.assembled'::character varying, 'skill.surface.assembled'::character varying, 'chat.run.terminal'::character varying, 'job.terminal'::character varying, 'workspace.file.changed'::character varying, 'schedule.due'::character varying, 'calendar.event.starting_soon'::character varying, 'workspace_task.completed'::character varying, 'webhook.received'::character varying])::text[]))),
    CONSTRAINT ck_trigger_subscriptions_filter CHECK ((jsonb_typeof(filter_json) = 'object'::text)),
    CONSTRAINT ck_trigger_subscriptions_handler CHECK (((handler_kind)::text = ANY ((ARRAY['advice'::character varying, 'decision'::character varying, 'automation'::character varying])::text[]))),
    CONSTRAINT ck_trigger_subscriptions_owner_kind CHECK (((owner_principal_kind)::text = ANY ((ARRAY['user'::character varying, 'agent'::character varying])::text[]))),
    CONSTRAINT ck_trigger_subscriptions_revision CHECK ((revision >= 0))
);


--
-- Name: TABLE trigger_subscriptions; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.trigger_subscriptions IS 'task-1704/1911/1924: closed event catalog, fixed advice/decision/automation channels, typed actions; guards materialize disabled subscriptions until explicit opt-in';


--
-- Name: COLUMN trigger_subscriptions.action_spec; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.trigger_subscriptions.action_spec IS 'task-1704/1709: typed action input; advice uses only {"advisorKind":"<kind>"}';


--
-- Name: user_layout_preferences; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.user_layout_preferences (
    id uuid DEFAULT gen_random_uuid() NOT NULL,
    user_id uuid NOT NULL,
    scope_kind character varying(16) NOT NULL,
    workspace_id uuid,
    nav_width integer,
    tree_width integer,
    dock_width integer,
    org_tree_width integer,
    session_order jsonb DEFAULT '[]'::jsonb NOT NULL,
    pinned_panel_views jsonb DEFAULT '[]'::jsonb NOT NULL,
    main_floor_hint_shown boolean DEFAULT false NOT NULL,
    schema_version integer DEFAULT 1 NOT NULL,
    revision bigint DEFAULT 1 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_user_layout_schema_version CHECK ((schema_version >= 1)),
    CONSTRAINT ck_user_layout_scope CHECK (((((scope_kind)::text = 'global'::text) AND (workspace_id IS NULL)) OR (((scope_kind)::text = 'workspace'::text) AND (workspace_id IS NOT NULL)))),
    CONSTRAINT ck_user_layout_widths CHECK ((((nav_width IS NULL) OR (nav_width >= 0)) AND ((tree_width IS NULL) OR (tree_width >= 0)) AND ((dock_width IS NULL) OR (dock_width >= 0)) AND ((org_tree_width IS NULL) OR (org_tree_width >= 0))))
);


--
-- Name: TABLE user_layout_preferences; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.user_layout_preferences IS 'task-1867: durable per-user layout preferences; per-tab view state is browser sessionStorage';


--
-- Name: COLUMN user_layout_preferences.scope_kind; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.user_layout_preferences.scope_kind IS 'global or workspace; workspace_id is null for global and required for workspace';


--
-- Name: COLUMN user_layout_preferences.revision; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.user_layout_preferences.revision IS 'optimistic concurrency token; PATCH must submit the revision it read';


--
-- Name: user_questions; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.user_questions (
    id uuid NOT NULL,
    session_id uuid NOT NULL,
    run_id uuid NOT NULL,
    asked_by_participant_id uuid,
    addressee_user_id uuid NOT NULL,
    prompt text NOT NULL,
    state text NOT NULL,
    expires_at timestamp with time zone,
    answer text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    first_delivered_at timestamp with time zone,
    settled_at timestamp with time zone,
    CONSTRAINT ck_user_questions_state CHECK ((state = ANY (ARRAY['pending'::text, 'answered'::text, 'expired'::text, 'cancelled'::text])))
);


--
-- Name: users; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.users (
    id uuid NOT NULL,
    email character varying(255),
    password_hash character varying(255) NOT NULL,
    name character varying(100),
    avatar character varying(512),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    username character varying(32) NOT NULL,
    token_version integer DEFAULT 0 NOT NULL,
    status character varying(16) DEFAULT 'ACTIVE'::character varying NOT NULL,
    deleted_at timestamp with time zone,
    session_version integer DEFAULT 0 NOT NULL,
    CONSTRAINT ck_users_deleted_status CHECK (((deleted_at IS NULL) OR ((status)::text = 'DISABLED'::text))),
    CONSTRAINT ck_users_status CHECK (((status)::text = ANY ((ARRAY['ACTIVE'::character varying, 'DISABLED'::character varying])::text[])))
);


--
-- Name: COLUMN users.email; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.users.email IS 'Optional account email (task-1413). NULL for accounts that registered without one; uniqueness is preserved by uq_users_email (multiple NULLs allowed).';


--
-- Name: COLUMN users.status; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.users.status IS 'PLAN-0581: ACTIVE|DISABLED (ck_users_status). Non-ACTIVE users cannot log in or refresh.';


--
-- Name: COLUMN users.deleted_at; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.users.deleted_at IS 'PLAN-0581: soft-delete marker; non-null implies status=DISABLED (ck_users_deleted_status). v1 is irreversible.';


--
-- Name: COLUMN users.session_version; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.users.session_version IS 'PLAN-0581: refresh-token epoch carried as the `sv` claim; bumped with token_version on disable/soft-delete/password-reset.';


--
-- Name: workspace_jobs; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspace_jobs (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    user_id uuid NOT NULL,
    session_id uuid,
    run_id uuid,
    tool_call_id uuid,
    source character varying(32) NOT NULL,
    scope character varying(16) NOT NULL,
    idempotency_key character varying(128),
    input_hash character varying(64),
    status character varying(24) NOT NULL,
    state jsonb NOT NULL,
    cancel_reason character varying(64),
    error_code character varying(64),
    runtime_job_id character varying(128),
    started_at timestamp with time zone,
    ended_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    trigger_context jsonb,
    CONSTRAINT ck_workspace_jobs_scope CHECK (((scope)::text = ANY ((ARRAY['run'::character varying, 'session'::character varying, 'workspace'::character varying])::text[]))),
    CONSTRAINT ck_workspace_jobs_status CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'running'::character varying, 'succeeded'::character varying, 'cancelled'::character varying, 'timeout'::character varying, 'orphaned'::character varying, 'interrupted'::character varying])::text[])))
);


--
-- Name: COLUMN workspace_jobs.trigger_context; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.workspace_jobs.trigger_context IS 'D-1980: {rootEventId, causationEventId, automationDepth} for an automation-created job';


--
-- Name: v_audit_entries; Type: VIEW; Schema: public; Owner: -
--

CREATE VIEW public.v_audit_entries AS
 SELECT 'chat_run'::character varying(24) AS type,
    r.id AS entry_id,
    r.user_id,
    r.session_id,
    r.workspace_id,
    r.id AS run_id,
    r.status,
    (r.model)::text AS summary,
    r.origin AS source,
    r.error_code,
    r.created_at,
    NULL::timestamp with time zone AS started_at,
    r.terminal_at AS finished_at,
    r.terminal_outcome,
    NULL::character varying(16) AS scope,
    NULL::character varying(64) AS cancel_reason,
    NULL::uuid AS tool_call_id,
    NULL::uuid AS approval_request_id,
    r.idempotency_key,
    NULL::uuid AS request_id,
    NULL::character varying(128) AS runtime_job_id,
    NULL::text AS details
   FROM public.chat_runs r
UNION ALL
 SELECT 'workspace_job'::character varying(24) AS type,
    j.id AS entry_id,
    j.user_id,
    j.session_id,
    j.workspace_id,
    j.run_id,
    j.status,
    NULL::text AS summary,
    j.source,
    j.error_code,
    j.created_at,
    j.started_at,
    j.ended_at AS finished_at,
    NULL::character varying(24) AS terminal_outcome,
    j.scope,
    j.cancel_reason,
    j.tool_call_id,
    NULL::uuid AS approval_request_id,
    j.idempotency_key,
    NULL::uuid AS request_id,
    j.runtime_job_id,
    NULL::text AS details
   FROM public.workspace_jobs j
UNION ALL
 SELECT 'mcp_invocation'::character varying(24) AS type,
    m.id AS entry_id,
    m.user_id,
    m.session_id,
    m.workspace_id,
    m.run_id,
    m.status,
    (m.tool_name)::text AS summary,
    m.source,
    m.error_code,
    m.created_at,
    m.started_at,
    m.finished_at,
    NULL::character varying(24) AS terminal_outcome,
    NULL::character varying(16) AS scope,
    NULL::character varying(64) AS cancel_reason,
    m.tool_call_id,
    m.approval_request_id,
    NULL::character varying(128) AS idempotency_key,
    m.request_id,
    NULL::character varying(128) AS runtime_job_id,
    NULL::text AS details
   FROM public.mcp_invocations m
UNION ALL
 SELECT 'approval'::character varying(24) AS type,
    a.request_id AS entry_id,
    a.user_id,
    a.session_id,
    a.workspace_id,
    a.run_id,
    a.state AS status,
    (a.tool)::text AS summary,
    a.origin AS source,
    a.dispatch_error_code AS error_code,
    a.created_at,
    NULL::timestamp with time zone AS started_at,
    a.decided_at AS finished_at,
    NULL::character varying(24) AS terminal_outcome,
    NULL::character varying(16) AS scope,
    NULL::character varying(64) AS cancel_reason,
    NULL::uuid AS tool_call_id,
    NULL::uuid AS approval_request_id,
    NULL::character varying(128) AS idempotency_key,
    NULL::uuid AS request_id,
    NULL::character varying(128) AS runtime_job_id,
    NULL::text AS details
   FROM public.approval_requests a
UNION ALL
 SELECT 'tool_bridge'::character varying(24) AS type,
    bt.id AS entry_id,
    bt.user_id,
    ("substring"(bt.details, 'sessionId=([0-9A-Fa-f-]{36})'::text))::uuid AS session_id,
    bt.workspace_id,
    ("substring"(bt.details, 'runId=([0-9A-Fa-f-]{36})'::text))::uuid AS run_id,
    (bt.action)::character varying(24) AS status,
        CASE
            WHEN ((bt.action)::text = 'tool_bridge_search'::text) THEN 'tool_search'::text
            WHEN ((bt.action)::text = 'tool_bridge_refuse'::text) THEN 'tool_call_rejected'::text
            ELSE 'tool_call'::text
        END AS summary,
    'tool_bridge'::text AS source,
    NULL::character varying(64) AS error_code,
    bt.created_at,
    NULL::timestamp with time zone AS started_at,
    NULL::timestamp with time zone AS finished_at,
    NULL::character varying(24) AS terminal_outcome,
    NULL::character varying(16) AS scope,
    NULL::character varying(64) AS cancel_reason,
    NULL::uuid AS tool_call_id,
    NULL::uuid AS approval_request_id,
    NULL::character varying(128) AS idempotency_key,
    NULL::uuid AS request_id,
    NULL::character varying(128) AS runtime_job_id,
    bt.details
   FROM public.audit_logs bt
  WHERE (((bt.resource_type)::text = 'tool_bridge'::text) AND (bt.workspace_id IS NOT NULL));


--
-- Name: v_instance_audit_entries; Type: VIEW; Schema: public; Owner: -
--

CREATE VIEW public.v_instance_audit_entries AS
 SELECT 'audit_log'::character varying(24) AS entry_type,
    'audit_logs'::character varying(24) AS source,
    a.id AS entry_id,
    a.action,
    COALESCE(a.resource_type, 'audit'::character varying) AS resource_type,
    a.resource_id,
    a.user_id AS actor_user_id,
    a.on_behalf_of_user_id,
    a.workspace_id,
    a.details,
    a.created_at,
    a.request_id,
    NULL::character varying(64) AS environment,
    NULL::character varying(24) AS layer,
    NULL::character varying(32) AS domain,
    NULL::character varying(64) AS config_key,
    NULL::text AS old_value,
    NULL::text AS new_value
   FROM public.audit_logs a
  WHERE ((a.audit_scope)::text = 'instance'::text)
UNION ALL
 SELECT 'config_audit'::character varying(24) AS entry_type,
    'config_audit'::character varying(24) AS source,
    c.id AS entry_id,
    'config_updated'::character varying(100) AS action,
    'config'::character varying(50) AS resource_type,
    (c.config_id)::character varying(36) AS resource_id,
        CASE
            WHEN ((c.changed_by)::text ~ '^[0-9a-fA-F-]{36}$'::text) THEN (c.changed_by)::uuid
            ELSE NULL::uuid
        END AS actor_user_id,
    NULL::uuid AS on_behalf_of_user_id,
    NULL::uuid AS workspace_id,
    NULL::text AS details,
    c.changed_at AS created_at,
    NULL::character varying(128) AS request_id,
    c.environment,
    c.layer,
    c.domain,
    c.config_key,
    NULL::text AS old_value,
    NULL::text AS new_value
   FROM public.config_audit c
  WHERE ((c.layer)::text = 'instance'::text);


--
-- Name: VIEW v_instance_audit_entries; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON VIEW public.v_instance_audit_entries IS 'task-2248: instance ledger includes only audit_logs explicitly tagged instance plus instance config_audit; unattributed historical rows are excluded.';


--
-- Name: webhook_endpoints; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.webhook_endpoints (
    id uuid NOT NULL,
    subscription_id uuid NOT NULL,
    secret_ciphertext text NOT NULL,
    key_version character varying(16) NOT NULL,
    enabled boolean DEFAULT true NOT NULL,
    created_by uuid NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_webhook_endpoints_key_version CHECK ((length((key_version)::text) > 0)),
    CONSTRAINT ck_webhook_endpoints_secret CHECK ((length(secret_ciphertext) > 0))
);


--
-- Name: TABLE webhook_endpoints; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.webhook_endpoints IS 'task-1715: one authenticated external ingress per trigger subscription; secret is encrypted';


--
-- Name: COLUMN webhook_endpoints.secret_ciphertext; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.webhook_endpoints.secret_ciphertext IS 'envelope-encrypted signing secret; plaintext is disclosed only on create';


--
-- Name: webhook_receipts; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.webhook_receipts (
    id uuid NOT NULL,
    endpoint_id uuid NOT NULL,
    event_id uuid NOT NULL,
    nonce character varying(128) NOT NULL,
    external_event_id character varying(200) NOT NULL,
    request_timestamp bigint NOT NULL,
    body_sha256 character(64) NOT NULL,
    received_at timestamp with time zone NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_webhook_receipts_body_sha256 CHECK ((body_sha256 ~ '^[0-9a-f]{64}$'::text)),
    CONSTRAINT ck_webhook_receipts_external_event CHECK ((length((external_event_id)::text) > 0)),
    CONSTRAINT ck_webhook_receipts_nonce CHECK ((length((nonce)::text) > 0))
);


--
-- Name: TABLE webhook_receipts; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.webhook_receipts IS 'task-1715: persistent nonce and external event identity; same transaction as trigger_events';


--
-- Name: workspace_agents; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspace_agents (
    principal_id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    permissions_snapshot jsonb NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    cap_source character varying(16) DEFAULT 'explicit'::character varying NOT NULL,
    CONSTRAINT workspace_agents_cap_source_check CHECK (((cap_source)::text = ANY ((ARRAY['baseline'::character varying, 'explicit'::character varying])::text[])))
);


--
-- Name: COLUMN workspace_agents.cap_source; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.workspace_agents.cap_source IS 'D-1109 (2026-11-13): provenance of the frozen cap. explicit = the caller supplied the permissions array ([] = zero cap); baseline = the caller omitted it and the cap was derived from the role baseline in this workspace.';


--
-- Name: workspace_execution_specs; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspace_execution_specs (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    generation integer NOT NULL,
    sandbox_spec_hash character varying(64) NOT NULL,
    sandbox_spec jsonb NOT NULL,
    storage_backend character varying(32) DEFAULT 'host_directory'::character varying NOT NULL,
    storage_ref character varying(64) NOT NULL,
    actor character varying(255),
    reason character varying(512),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    roots jsonb
);


--
-- Name: workspace_imports; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspace_imports (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    owner_id character varying(36) NOT NULL,
    source_path text NOT NULL,
    exclude_rules text DEFAULT '[]'::text NOT NULL,
    idempotency_key character varying(255) NOT NULL,
    status character varying(32) DEFAULT 'queued'::character varying NOT NULL,
    files_scanned bigint DEFAULT 0 NOT NULL,
    files_copied bigint DEFAULT 0 NOT NULL,
    files_skipped bigint DEFAULT 0 NOT NULL,
    bytes_copied bigint DEFAULT 0 NOT NULL,
    bytes_skipped bigint DEFAULT 0 NOT NULL,
    current_file_path text,
    error_code character varying(96),
    error_detail text,
    created_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    updated_at timestamp with time zone DEFAULT CURRENT_TIMESTAMP NOT NULL,
    started_at timestamp with time zone,
    completed_at timestamp with time zone,
    CONSTRAINT ck_workspace_imports_status CHECK (((status)::text = ANY ((ARRAY['queued'::character varying, 'running'::character varying, 'completed'::character varying, 'cancelled'::character varying, 'failed'::character varying])::text[])))
);


--
-- Name: workspace_job_history; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspace_job_history (
    id uuid NOT NULL,
    job_id uuid NOT NULL,
    sequence bigint NOT NULL,
    event_type character varying(24) NOT NULL,
    from_status character varying(24),
    to_status character varying(24) NOT NULL,
    cancel_reason character varying(64),
    error_code character varying(64),
    payload text,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_workspace_job_history_event CHECK (((event_type)::text = ANY ((ARRAY['start'::character varying, 'running'::character varying, 'settle'::character varying, 'cancel'::character varying, 'orphaned'::character varying, 'interrupted'::character varying])::text[])))
);


--
-- Name: workspace_lifecycle_operations; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspace_lifecycle_operations (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    user_id uuid NOT NULL,
    idempotency_key character varying(128),
    status character varying(24) NOT NULL,
    reason character varying(32),
    error_code character varying(64),
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    ended_at timestamp with time zone,
    CONSTRAINT ck_workspace_lifecycle_operations_status CHECK (((status)::text = ANY ((ARRAY['accepted'::character varying, 'running'::character varying, 'completed'::character varying, 'failed'::character varying, 'interrupted'::character varying])::text[])))
);


--
-- Name: workspace_mcp_disabled; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspace_mcp_disabled (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    server_name character varying(255) NOT NULL,
    created_at timestamp with time zone NOT NULL,
    CONSTRAINT ck_workspace_mcp_disabled_server_name CHECK (((length(btrim((server_name)::text)) >= 1) AND (length(btrim((server_name)::text)) <= 255)))
);


--
-- Name: workspace_member_permission_defaults; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspace_member_permission_defaults (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    principal_kind text NOT NULL,
    principal_id uuid NOT NULL,
    permission text[] NOT NULL,
    updated_by uuid,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_workspace_member_permission_defaults_kind CHECK ((principal_kind = ANY (ARRAY['HUMAN'::text, 'AGENT'::text])))
);


--
-- Name: TABLE workspace_member_permission_defaults; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.workspace_member_permission_defaults IS 'task-1689: new-session permission template; not an upper bound for existing sessions';


--
-- Name: COLUMN workspace_member_permission_defaults.permission; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.workspace_member_permission_defaults.permission IS 'Compact JSON permission atoms; [] explicitly means no initial permission';


--
-- Name: workspace_roots; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspace_roots (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    "position" integer NOT NULL,
    alias character varying(128),
    host_path text NOT NULL,
    created_by character varying(64) NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    deleted_at timestamp with time zone,
    access text DEFAULT 'write'::text NOT NULL,
    CONSTRAINT ck_workspace_roots_access CHECK ((access = ANY (ARRAY['read'::text, 'write'::text]))),
    CONSTRAINT workspace_roots_position_check CHECK (("position" >= 0))
);


--
-- Name: COLUMN workspace_roots.access; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.workspace_roots.access IS 'D-1982: access of one additional root. read|write; no delete/exec axis.';


--
-- Name: workspace_tasks; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspace_tasks (
    id uuid NOT NULL,
    workspace_id uuid NOT NULL,
    task_no bigint NOT NULL,
    subject character varying(200) NOT NULL,
    description text,
    acceptance_criteria text,
    status character varying(16) DEFAULT 'pending'::character varying NOT NULL,
    blocked_by jsonb DEFAULT '[]'::jsonb NOT NULL,
    refs jsonb DEFAULT '[]'::jsonb NOT NULL,
    owner_kind character varying(16),
    owner_principal_id uuid,
    owner_name character varying(128),
    created_by_user_id uuid NOT NULL,
    completed_by_user_id uuid,
    completed_at timestamp with time zone,
    revision bigint DEFAULT 0 NOT NULL,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    CONSTRAINT ck_workspace_tasks_completed_shape CHECK (((((status)::text = 'completed'::text) AND (completed_at IS NOT NULL)) OR (((status)::text <> 'completed'::text) AND (completed_at IS NULL)))),
    CONSTRAINT ck_workspace_tasks_owner_pair CHECK ((((owner_kind IS NULL) AND (owner_principal_id IS NULL)) OR ((owner_kind IS NOT NULL) AND (owner_principal_id IS NOT NULL)))),
    CONSTRAINT workspace_tasks_blocked_by_check CHECK ((jsonb_typeof(blocked_by) = 'array'::text)),
    CONSTRAINT workspace_tasks_owner_kind_check CHECK (((owner_kind IS NULL) OR ((owner_kind)::text = ANY ((ARRAY['human'::character varying, 'agent'::character varying])::text[])))),
    CONSTRAINT workspace_tasks_refs_check CHECK ((jsonb_typeof(refs) = 'array'::text)),
    CONSTRAINT workspace_tasks_status_check CHECK (((status)::text = ANY ((ARRAY['pending'::character varying, 'in_progress'::character varying, 'completed'::character varying, 'deleted'::character varying])::text[])))
);


--
-- Name: TABLE workspace_tasks; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON TABLE public.workspace_tasks IS 'task-1649 workspace-level authoritative task; TeamTask remains the separate read-only session tree board';


--
-- Name: COLUMN workspace_tasks.blocked_by; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.workspace_tasks.blocked_by IS 'workspace_tasks.id array; blocked is derived from unfinished dependencies and gates start';


--
-- Name: COLUMN workspace_tasks.refs; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.workspace_tasks.refs IS 'typed {kind,id} pointers to decisions/announcements; bodies are never copied into the task';


--
-- Name: COLUMN workspace_tasks.revision; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.workspace_tasks.revision IS 'monotonic CAS revision; all mutations require the expected revision';


--
-- Name: workspaces; Type: TABLE; Schema: public; Owner: -
--

CREATE TABLE public.workspaces (
    id uuid NOT NULL,
    name character varying(255) NOT NULL,
    description text,
    storage_backend character varying(32) DEFAULT 'host_directory'::character varying NOT NULL,
    storage_ref character varying(64),
    storage_mode character varying(32) DEFAULT 'managed_import'::character varying NOT NULL,
    host_path text,
    execution_mode character varying(32) DEFAULT 'docker'::character varying NOT NULL,
    create_idempotency_key character varying(128),
    create_request_hash character varying(64),
    generation integer DEFAULT 0 NOT NULL,
    sandbox_spec_hash character varying(64),
    sandbox_spec jsonb,
    deleted_at timestamp with time zone,
    created_at timestamp with time zone DEFAULT now() NOT NULL,
    updated_at timestamp with time zone DEFAULT now() NOT NULL,
    access text DEFAULT 'write'::text NOT NULL,
    default_working_root_id uuid,
    CONSTRAINT ck_workspaces_direct_attach_path CHECK ((((storage_mode)::text = 'managed_import'::text) OR (host_path IS NOT NULL))),
    CONSTRAINT ck_workspaces_execution_mode CHECK (((execution_mode)::text = ANY ((ARRAY['docker'::character varying, 'windows-mxc'::character varying, 'windows-host'::character varying])::text[]))),
    CONSTRAINT ck_workspaces_root_access CHECK ((access = ANY (ARRAY['read'::text, 'write'::text]))),
    CONSTRAINT ck_workspaces_storage_backend CHECK (((storage_backend)::text = 'host_directory'::text)),
    CONSTRAINT ck_workspaces_storage_mode CHECK (((storage_mode)::text = ANY ((ARRAY['managed_import'::character varying, 'direct_attach'::character varying])::text[])))
);


--
-- Name: COLUMN workspaces.access; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.workspaces.access IS 'D-1982: access of the primary root (workspaces.host_path). read|write; no delete/exec axis.';


--
-- Name: COLUMN workspaces.default_working_root_id; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON COLUMN public.workspaces.default_working_root_id IS 'task-2088 Workspace default working root; must reference an active declared root of this workspace.';


--
-- Name: agent_graph_checkpoint_lineages agent_graph_checkpoint_lineages_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoint_lineages
    ADD CONSTRAINT agent_graph_checkpoint_lineages_pkey PRIMARY KEY (lineage_id);


--
-- Name: agent_lineage_invocations agent_lineage_invocations_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_lineage_invocations
    ADD CONSTRAINT agent_lineage_invocations_pkey PRIMARY KEY (id);


--
-- Name: agent_principals agent_principals_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_principals
    ADD CONSTRAINT agent_principals_pkey PRIMARY KEY (id);


--
-- Name: agent_run_tokens agent_run_tokens_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_run_tokens
    ADD CONSTRAINT agent_run_tokens_pkey PRIMARY KEY (id);


--
-- Name: agent_run_tokens agent_run_tokens_run_id_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_run_tokens
    ADD CONSTRAINT agent_run_tokens_run_id_key UNIQUE (run_id);


--
-- Name: agent_run_tokens agent_run_tokens_token_hash_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_run_tokens
    ADD CONSTRAINT agent_run_tokens_token_hash_key UNIQUE (token_hash);


--
-- Name: agent_template_presets agent_template_presets_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_template_presets
    ADD CONSTRAINT agent_template_presets_pkey PRIMARY KEY (id);


--
-- Name: agent_templates agent_templates_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_templates
    ADD CONSTRAINT agent_templates_pkey PRIMARY KEY (id);


--
-- Name: agent_user_data_consents agent_user_data_consents_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_user_data_consents
    ADD CONSTRAINT agent_user_data_consents_pkey PRIMARY KEY (id);


--
-- Name: announcement_reads announcement_reads_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.announcement_reads
    ADD CONSTRAINT announcement_reads_pkey PRIMARY KEY (announcement_id, user_id);


--
-- Name: announcement_subscriptions announcement_subscriptions_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.announcement_subscriptions
    ADD CONSTRAINT announcement_subscriptions_pkey PRIMARY KEY (user_id, channel);


--
-- Name: announcements announcements_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.announcements
    ADD CONSTRAINT announcements_pkey PRIMARY KEY (id);


--
-- Name: approval_history approval_history_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.approval_history
    ADD CONSTRAINT approval_history_pkey PRIMARY KEY (id);


--
-- Name: approval_requests approval_requests_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.approval_requests
    ADD CONSTRAINT approval_requests_pkey PRIMARY KEY (request_id);


--
-- Name: audit_logs audit_logs_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.audit_logs
    ADD CONSTRAINT audit_logs_pkey PRIMARY KEY (id);


--
-- Name: blob_objects blob_objects_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.blob_objects
    ADD CONSTRAINT blob_objects_pkey PRIMARY KEY (id);


--
-- Name: calendar_events calendar_events_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_events
    ADD CONSTRAINT calendar_events_pkey PRIMARY KEY (id);


--
-- Name: calendar_reminder_configs calendar_reminder_configs_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_reminder_configs
    ADD CONSTRAINT calendar_reminder_configs_pkey PRIMARY KEY (id);


--
-- Name: calendar_reminder_configs calendar_reminder_configs_scheduled_task_id_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_reminder_configs
    ADD CONSTRAINT calendar_reminder_configs_scheduled_task_id_key UNIQUE (scheduled_task_id);


--
-- Name: calendars calendars_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendars
    ADD CONSTRAINT calendars_pkey PRIMARY KEY (id);


--
-- Name: chat_run_grants chat_run_grants_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_grants
    ADD CONSTRAINT chat_run_grants_pkey PRIMARY KEY (run_id);


--
-- Name: chat_run_history chat_run_history_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_history
    ADD CONSTRAINT chat_run_history_pkey PRIMARY KEY (id);


--
-- Name: chat_run_provider_requests chat_run_provider_requests_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_provider_requests
    ADD CONSTRAINT chat_run_provider_requests_pkey PRIMARY KEY (run_id, provider_step);


--
-- Name: chat_run_transport_attempts chat_run_transport_attempts_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_transport_attempts
    ADD CONSTRAINT chat_run_transport_attempts_pkey PRIMARY KEY (attempt_id);


--
-- Name: chat_runs chat_runs_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_runs
    ADD CONSTRAINT chat_runs_pkey PRIMARY KEY (id);


--
-- Name: collab_decisions collab_decisions_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.collab_decisions
    ADD CONSTRAINT collab_decisions_pkey PRIMARY KEY (id);


--
-- Name: config_audit config_audit_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.config_audit
    ADD CONSTRAINT config_audit_pkey PRIMARY KEY (id);


--
-- Name: config_keys config_keys_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.config_keys
    ADD CONSTRAINT config_keys_pkey PRIMARY KEY (key);


--
-- Name: config_layer_bounds config_layer_bounds_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.config_layer_bounds
    ADD CONSTRAINT config_layer_bounds_pkey PRIMARY KEY (id);


--
-- Name: config_locks config_locks_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.config_locks
    ADD CONSTRAINT config_locks_pkey PRIMARY KEY (id);


--
-- Name: config config_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.config
    ADD CONSTRAINT config_pkey PRIMARY KEY (id);


--
-- Name: context_events context_events_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_events
    ADD CONSTRAINT context_events_pkey PRIMARY KEY (id);


--
-- Name: context_projections context_projections_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_projections
    ADD CONSTRAINT context_projections_pkey PRIMARY KEY (id);


--
-- Name: context_source_hashes context_source_hashes_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_source_hashes
    ADD CONSTRAINT context_source_hashes_pkey PRIMARY KEY (id);


--
-- Name: conversation_threads conversation_threads_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.conversation_threads
    ADD CONSTRAINT conversation_threads_pkey PRIMARY KEY (id);


--
-- Name: credential_events credential_events_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.credential_events
    ADD CONSTRAINT credential_events_pkey PRIMARY KEY (id);


--
-- Name: credential_leases credential_leases_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.credential_leases
    ADD CONSTRAINT credential_leases_pkey PRIMARY KEY (id);


--
-- Name: credentials credentials_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.credentials
    ADD CONSTRAINT credentials_pkey PRIMARY KEY (id);


--
-- Name: decision_guard_profiles decision_guard_profiles_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.decision_guard_profiles
    ADD CONSTRAINT decision_guard_profiles_pkey PRIMARY KEY (id);


--
-- Name: decision_records decision_records_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.decision_records
    ADD CONSTRAINT decision_records_pkey PRIMARY KEY (id);


--
-- Name: document_chunks document_chunks_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.document_chunks
    ADD CONSTRAINT document_chunks_pkey PRIMARY KEY (id);


--
-- Name: files files_pkey1; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.files
    ADD CONSTRAINT files_pkey1 PRIMARY KEY (id);


--
-- Name: grants grants_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.grants
    ADD CONSTRAINT grants_pkey PRIMARY KEY (id);


--
-- Name: guard_surface_applications guard_surface_applications_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.guard_surface_applications
    ADD CONSTRAINT guard_surface_applications_pkey PRIMARY KEY (id);


--
-- Name: harness_attachment_links harness_attachment_links_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_attachment_links
    ADD CONSTRAINT harness_attachment_links_pkey PRIMARY KEY (id);


--
-- Name: harness_dsh_v4_attachments harness_dsh_v4_attachments_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_attachments
    ADD CONSTRAINT harness_dsh_v4_attachments_pkey PRIMARY KEY (id);


--
-- Name: harness_dsh_v4_events harness_dsh_v4_events_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_events
    ADD CONSTRAINT harness_dsh_v4_events_pkey PRIMARY KEY (id);


--
-- Name: harness_dsh_v4_session_edges harness_dsh_v4_session_edges_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_session_edges
    ADD CONSTRAINT harness_dsh_v4_session_edges_pkey PRIMARY KEY (id);


--
-- Name: harness_dsh_v4_sessions harness_dsh_v4_sessions_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_sessions
    ADD CONSTRAINT harness_dsh_v4_sessions_pkey PRIMARY KEY (id);


--
-- Name: harness_dsh_v4_subagents harness_dsh_v4_subagents_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_subagents
    ADD CONSTRAINT harness_dsh_v4_subagents_pkey PRIMARY KEY (id);


--
-- Name: harness_dsh_v4_tasks harness_dsh_v4_tasks_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_tasks
    ADD CONSTRAINT harness_dsh_v4_tasks_pkey PRIMARY KEY (id);


--
-- Name: harness_dsh_v4_todos harness_dsh_v4_todos_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_todos
    ADD CONSTRAINT harness_dsh_v4_todos_pkey PRIMARY KEY (id);


--
-- Name: harness_event_chunks harness_event_chunks_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_event_chunks
    ADD CONSTRAINT harness_event_chunks_pkey PRIMARY KEY (id);


--
-- Name: harness_events harness_events_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_events
    ADD CONSTRAINT harness_events_pkey PRIMARY KEY (id);


--
-- Name: harness_import_items harness_import_items_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_import_items
    ADD CONSTRAINT harness_import_items_pkey PRIMARY KEY (id);


--
-- Name: harness_imports harness_imports_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_imports
    ADD CONSTRAINT harness_imports_pkey PRIMARY KEY (id);


--
-- Name: harness_raw_frames harness_raw_frames_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_raw_frames
    ADD CONSTRAINT harness_raw_frames_pkey PRIMARY KEY (id);


--
-- Name: harness_raw_snapshots harness_raw_snapshots_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_raw_snapshots
    ADD CONSTRAINT harness_raw_snapshots_pkey PRIMARY KEY (id);


--
-- Name: harness_sessions harness_sessions_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_sessions
    ADD CONSTRAINT harness_sessions_pkey PRIMARY KEY (id);


--
-- Name: harness_sources harness_sources_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_sources
    ADD CONSTRAINT harness_sources_pkey PRIMARY KEY (id);


--
-- Name: human_notifications human_notifications_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.human_notifications
    ADD CONSTRAINT human_notifications_pkey PRIMARY KEY (id);


--
-- Name: inbox inbox_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.inbox
    ADD CONSTRAINT inbox_pkey PRIMARY KEY (id);


--
-- Name: inter_session_messages inter_session_messages_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.inter_session_messages
    ADD CONSTRAINT inter_session_messages_pkey PRIMARY KEY (id);


--
-- Name: judge_decisions judge_decisions_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.judge_decisions
    ADD CONSTRAINT judge_decisions_pkey PRIMARY KEY (id);


--
-- Name: mcp_attempts mcp_attempts_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_attempts
    ADD CONSTRAINT mcp_attempts_pkey PRIMARY KEY (id);


--
-- Name: mcp_budget_caps mcp_budget_caps_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_budget_caps
    ADD CONSTRAINT mcp_budget_caps_pkey PRIMARY KEY (scope_kind, scope_id, server_name);


--
-- Name: mcp_budget_counters mcp_budget_counters_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_budget_counters
    ADD CONSTRAINT mcp_budget_counters_pkey PRIMARY KEY (scope_kind, scope_id, server_name, window_start);


--
-- Name: mcp_budget_entries mcp_budget_entries_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_budget_entries
    ADD CONSTRAINT mcp_budget_entries_pkey PRIMARY KEY (id);


--
-- Name: mcp_budget_instance_limits mcp_budget_instance_limits_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_budget_instance_limits
    ADD CONSTRAINT mcp_budget_instance_limits_pkey PRIMARY KEY (server_name, period);


--
-- Name: mcp_dispatch_history mcp_dispatch_history_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_dispatch_history
    ADD CONSTRAINT mcp_dispatch_history_pkey PRIMARY KEY (id);


--
-- Name: mcp_instance_servers mcp_instance_servers_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_instance_servers
    ADD CONSTRAINT mcp_instance_servers_pkey PRIMARY KEY (id);


--
-- Name: mcp_invocations mcp_invocations_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_invocations
    ADD CONSTRAINT mcp_invocations_pkey PRIMARY KEY (id);


--
-- Name: mcp_packages mcp_packages_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_packages
    ADD CONSTRAINT mcp_packages_pkey PRIMARY KEY (id);


--
-- Name: mcp_remote_servers mcp_remote_servers_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_remote_servers
    ADD CONSTRAINT mcp_remote_servers_pkey PRIMARY KEY (id);


--
-- Name: mcp_stdio_servers mcp_stdio_servers_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_stdio_servers
    ADD CONSTRAINT mcp_stdio_servers_pkey PRIMARY KEY (id);


--
-- Name: mcp_tool_aliases mcp_tool_aliases_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_tool_aliases
    ADD CONSTRAINT mcp_tool_aliases_pkey PRIMARY KEY (workspace_id, issued_name);


--
-- Name: mcp_workspace_materialization_state mcp_workspace_materialization_state_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_workspace_materialization_state
    ADD CONSTRAINT mcp_workspace_materialization_state_pkey PRIMARY KEY (workspace_id);


--
-- Name: mcp_workspace_materializations mcp_workspace_materializations_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_workspace_materializations
    ADD CONSTRAINT mcp_workspace_materializations_pkey PRIMARY KEY (workspace_id, instance_id);


--
-- Name: memories memories_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memories
    ADD CONSTRAINT memories_pkey PRIMARY KEY (id);


--
-- Name: memory_refs memory_refs_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memory_refs
    ADD CONSTRAINT memory_refs_pkey PRIMARY KEY (id);


--
-- Name: messages messages_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.messages
    ADD CONSTRAINT messages_pkey PRIMARY KEY (id);


--
-- Name: oauth_credentials oauth_credentials_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.oauth_credentials
    ADD CONSTRAINT oauth_credentials_pkey PRIMARY KEY (id);


--
-- Name: org_unit_members org_unit_members_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.org_unit_members
    ADD CONSTRAINT org_unit_members_pkey PRIMARY KEY (member_kind, member_id);


--
-- Name: org_unit_preset_bindings org_unit_role_bindings_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.org_unit_preset_bindings
    ADD CONSTRAINT org_unit_role_bindings_pkey PRIMARY KEY (id);


--
-- Name: org_units org_units_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.org_units
    ADD CONSTRAINT org_units_pkey PRIMARY KEY (id);


--
-- Name: permission_sets permission_sets_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.permission_sets
    ADD CONSTRAINT permission_sets_pkey PRIMARY KEY (hash);


--
-- Name: agent_graph_checkpoint_writes pk_agent_graph_checkpoint_writes; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoint_writes
    ADD CONSTRAINT pk_agent_graph_checkpoint_writes PRIMARY KEY (write_row_id);


--
-- Name: agent_graph_checkpoints pk_agent_graph_checkpoints; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoints
    ADD CONSTRAINT pk_agent_graph_checkpoints PRIMARY KEY (checkpoint_row_id);


--
-- Name: chat_run_child_joins pk_chat_run_child_joins; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_child_joins
    ADD CONSTRAINT pk_chat_run_child_joins PRIMARY KEY (parent_run_id, child_run_id);


--
-- Name: chat_run_guidance pk_chat_run_guidance; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_guidance
    ADD CONSTRAINT pk_chat_run_guidance PRIMARY KEY (id);


--
-- Name: instance_identity pk_instance_identity; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.instance_identity
    ADD CONSTRAINT pk_instance_identity PRIMARY KEY (id);


--
-- Name: instance_owner pk_instance_owner; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.instance_owner
    ADD CONSTRAINT pk_instance_owner PRIMARY KEY (id);


--
-- Name: message_attachments pk_message_attachments; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.message_attachments
    ADD CONSTRAINT pk_message_attachments PRIMARY KEY (message_id, file_id);


--
-- Name: plugin_bindings pk_plugin_bindings; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.plugin_bindings
    ADD CONSTRAINT pk_plugin_bindings PRIMARY KEY (id);


--
-- Name: plugin_index_declarations pk_plugin_index_declarations; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.plugin_index_declarations
    ADD CONSTRAINT pk_plugin_index_declarations PRIMARY KEY (binding_id, collection, index_name);


--
-- Name: plugin_kv pk_plugin_kv; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.plugin_kv
    ADD CONSTRAINT pk_plugin_kv PRIMARY KEY (binding_id, namespace, key);


--
-- Name: plugin_records pk_plugin_records; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.plugin_records
    ADD CONSTRAINT pk_plugin_records PRIMARY KEY (binding_id, collection, id);


--
-- Name: plugins pk_plugins; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.plugins
    ADD CONSTRAINT pk_plugins PRIMARY KEY (id, digest);


--
-- Name: policy_revision pk_policy_revision; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.policy_revision
    ADD CONSTRAINT pk_policy_revision PRIMARY KEY (id);


--
-- Name: policy_rules pk_policy_rules; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.policy_rules
    ADD CONSTRAINT pk_policy_rules PRIMARY KEY (id);


--
-- Name: provider_connection_model_limits pk_provider_connection_model_limits; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_connection_model_limits
    ADD CONSTRAINT pk_provider_connection_model_limits PRIMARY KEY (connection_id, provider, model);


--
-- Name: grant_preset_atoms pk_role_permissions; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.grant_preset_atoms
    ADD CONSTRAINT pk_role_permissions PRIMARY KEY (role_id, action_class, resource_pattern);


--
-- Name: session_draft_files pk_session_draft_files; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_draft_files
    ADD CONSTRAINT pk_session_draft_files PRIMARY KEY (session_id, file_id);


--
-- Name: session_follow_up_items pk_session_follow_up_items; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_follow_up_items
    ADD CONSTRAINT pk_session_follow_up_items PRIMARY KEY (id);


--
-- Name: session_fork_requests pk_session_fork_requests; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_fork_requests
    ADD CONSTRAINT pk_session_fork_requests PRIMARY KEY (child_session_id);


--
-- Name: session_plugin_bindings pk_session_plugin_bindings; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_plugin_bindings
    ADD CONSTRAINT pk_session_plugin_bindings PRIMARY KEY (session_id, binding_id);


--
-- Name: tool_faces pk_tool_faces; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.tool_faces
    ADD CONSTRAINT pk_tool_faces PRIMARY KEY (id);


--
-- Name: workspace_agents pk_workspace_agents; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_agents
    ADD CONSTRAINT pk_workspace_agents PRIMARY KEY (principal_id, workspace_id);


--
-- Name: provider_connection_audit provider_connection_audit_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_connection_audit
    ADD CONSTRAINT provider_connection_audit_pkey PRIMARY KEY (id);


--
-- Name: provider_connection_profiles provider_connection_profiles_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_connection_profiles
    ADD CONSTRAINT provider_connection_profiles_pkey PRIMARY KEY (connection_id);


--
-- Name: provider_connections provider_connections_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_connections
    ADD CONSTRAINT provider_connections_pkey PRIMARY KEY (id);


--
-- Name: provider_credential_leases provider_credential_leases_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_credential_leases
    ADD CONSTRAINT provider_credential_leases_pkey PRIMARY KEY (id);


--
-- Name: proxy_instance_policy proxy_instance_policy_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.proxy_instance_policy
    ADD CONSTRAINT proxy_instance_policy_pkey PRIMARY KEY (exit_kind);


--
-- Name: proxy_registry proxy_registry_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.proxy_registry
    ADD CONSTRAINT proxy_registry_pkey PRIMARY KEY (id);


--
-- Name: proxy_run_freeze proxy_run_freeze_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.proxy_run_freeze
    ADD CONSTRAINT proxy_run_freeze_pkey PRIMARY KEY (run_id, exit_kind);


--
-- Name: proxy_session_selection proxy_session_selection_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.proxy_session_selection
    ADD CONSTRAINT proxy_session_selection_pkey PRIMARY KEY (session_id, exit_kind);


--
-- Name: proxy_workspace_policy proxy_workspace_policy_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.proxy_workspace_policy
    ADD CONSTRAINT proxy_workspace_policy_pkey PRIMARY KEY (workspace_id, exit_kind);


--
-- Name: grant_preset_bindings role_bindings_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.grant_preset_bindings
    ADD CONSTRAINT role_bindings_pkey PRIMARY KEY (id);


--
-- Name: grant_presets roles_name_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.grant_presets
    ADD CONSTRAINT roles_name_key UNIQUE (name);


--
-- Name: grant_presets roles_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.grant_presets
    ADD CONSTRAINT roles_pkey PRIMARY KEY (id);


--
-- Name: run_checkpoints run_checkpoints_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.run_checkpoints
    ADD CONSTRAINT run_checkpoints_pkey PRIMARY KEY (id);


--
-- Name: scheduled_tasks scheduled_tasks_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.scheduled_tasks
    ADD CONSTRAINT scheduled_tasks_pkey PRIMARY KEY (id);


--
-- Name: scratchpad_containers scratchpad_containers_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.scratchpad_containers
    ADD CONSTRAINT scratchpad_containers_pkey PRIMARY KEY (id);


--
-- Name: scratchpad_notebooks scratchpad_notebooks_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.scratchpad_notebooks
    ADD CONSTRAINT scratchpad_notebooks_pkey PRIMARY KEY (id);


--
-- Name: session_allowed_config session_allowed_config_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_allowed_config
    ADD CONSTRAINT session_allowed_config_pkey PRIMARY KEY (session_id, key);


--
-- Name: session_branches session_branches_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_branches
    ADD CONSTRAINT session_branches_pkey PRIMARY KEY (id);


--
-- Name: session_config_overrides session_config_overrides_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_config_overrides
    ADD CONSTRAINT session_config_overrides_pkey PRIMARY KEY (session_id, config_key);


--
-- Name: session_grants session_grants_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_grants
    ADD CONSTRAINT session_grants_pkey PRIMARY KEY (session_id);


--
-- Name: session_participant_cursors session_participant_cursors_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_participant_cursors
    ADD CONSTRAINT session_participant_cursors_pkey PRIMARY KEY (participant_id);


--
-- Name: session_participants session_participants_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_participants
    ADD CONSTRAINT session_participants_pkey PRIMARY KEY (id);


--
-- Name: session_temporary_grants session_temporary_grants_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_temporary_grants
    ADD CONSTRAINT session_temporary_grants_pkey PRIMARY KEY (id);


--
-- Name: sessions sessions_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.sessions
    ADD CONSTRAINT sessions_pkey PRIMARY KEY (id);


--
-- Name: skill_bindings skill_bindings_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.skill_bindings
    ADD CONSTRAINT skill_bindings_pkey PRIMARY KEY (id);


--
-- Name: skills skills_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.skills
    ADD CONSTRAINT skills_pkey PRIMARY KEY (id);


--
-- Name: task_execution_links task_execution_links_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.task_execution_links
    ADD CONSTRAINT task_execution_links_pkey PRIMARY KEY (id);


--
-- Name: task_items task_items_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.task_items
    ADD CONSTRAINT task_items_pkey PRIMARY KEY (id);


--
-- Name: task_plans task_plans_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.task_plans
    ADD CONSTRAINT task_plans_pkey PRIMARY KEY (id);


--
-- Name: team_tasks team_tasks_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.team_tasks
    ADD CONSTRAINT team_tasks_pkey PRIMARY KEY (id);


--
-- Name: terminal_sandboxes terminal_sandboxes_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.terminal_sandboxes
    ADD CONSTRAINT terminal_sandboxes_pkey PRIMARY KEY (id);


--
-- Name: tool_descriptors tool_descriptors_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.tool_descriptors
    ADD CONSTRAINT tool_descriptors_pkey PRIMARY KEY (id);


--
-- Name: tool_settings tool_settings_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.tool_settings
    ADD CONSTRAINT tool_settings_pkey PRIMARY KEY (tool_id, layer, scope_id);


--
-- Name: trigger_deliveries trigger_deliveries_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_deliveries
    ADD CONSTRAINT trigger_deliveries_pkey PRIMARY KEY (id);


--
-- Name: trigger_events trigger_events_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_events
    ADD CONSTRAINT trigger_events_pkey PRIMARY KEY (id);


--
-- Name: trigger_schedule_occurrences trigger_schedule_occurrences_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_schedule_occurrences
    ADD CONSTRAINT trigger_schedule_occurrences_pkey PRIMARY KEY (id);


--
-- Name: trigger_subscriptions trigger_subscriptions_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_subscriptions
    ADD CONSTRAINT trigger_subscriptions_pkey PRIMARY KEY (id);


--
-- Name: agent_graph_checkpoints uq_agent_graph_checkpoint_lineage_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoints
    ADD CONSTRAINT uq_agent_graph_checkpoint_lineage_key UNIQUE (lineage_id, thread_id, checkpoint_ns, checkpoint_id);


--
-- Name: agent_graph_checkpoint_lineages uq_agent_graph_checkpoint_lineage_scope; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoint_lineages
    ADD CONSTRAINT uq_agent_graph_checkpoint_lineage_scope UNIQUE (lineage_id, thread_id);


--
-- Name: agent_graph_checkpoint_lineages uq_agent_graph_checkpoint_lineage_thread; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoint_lineages
    ADD CONSTRAINT uq_agent_graph_checkpoint_lineage_thread UNIQUE (thread_id);


--
-- Name: agent_graph_checkpoint_writes uq_agent_graph_checkpoint_writes_saver_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoint_writes
    ADD CONSTRAINT uq_agent_graph_checkpoint_writes_saver_key UNIQUE (thread_id, checkpoint_ns, checkpoint_id, task_id, write_index);


--
-- Name: agent_graph_checkpoints uq_agent_graph_checkpoints_saver_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoints
    ADD CONSTRAINT uq_agent_graph_checkpoints_saver_key UNIQUE (thread_id, checkpoint_ns, checkpoint_id);


--
-- Name: agent_lineage_invocations uq_agent_lineage_invocation_origin; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_lineage_invocations
    ADD CONSTRAINT uq_agent_lineage_invocation_origin UNIQUE (lineage_id, originating_tool_call_id);


--
-- Name: agent_template_presets uq_agent_template_presets_scope_preset; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_template_presets
    ADD CONSTRAINT uq_agent_template_presets_scope_preset UNIQUE (scope, scope_id, preset_id);


--
-- Name: blob_objects uq_blob_objects_root_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.blob_objects
    ADD CONSTRAINT uq_blob_objects_root_key UNIQUE (storage_root_id, storage_key);


--
-- Name: blob_objects uq_blob_objects_sha256; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.blob_objects
    ADD CONSTRAINT uq_blob_objects_sha256 UNIQUE (sha256);


--
-- Name: calendar_reminder_configs uq_calendar_reminder_configs_offset; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_reminder_configs
    ADD CONSTRAINT uq_calendar_reminder_configs_offset UNIQUE (calendar_event_id, offset_sec);


--
-- Name: chat_run_child_joins uq_chat_run_child_joins_child; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_child_joins
    ADD CONSTRAINT uq_chat_run_child_joins_child UNIQUE (child_run_id);


--
-- Name: chat_run_child_joins uq_chat_run_child_joins_tool; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_child_joins
    ADD CONSTRAINT uq_chat_run_child_joins_tool UNIQUE (parent_run_id, tool_call_id);


--
-- Name: chat_run_guidance uq_chat_run_guidance_run_idempotency; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_guidance
    ADD CONSTRAINT uq_chat_run_guidance_run_idempotency UNIQUE (run_id, idempotency_key);


--
-- Name: chat_run_guidance uq_chat_run_guidance_run_sequence; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_guidance
    ADD CONSTRAINT uq_chat_run_guidance_run_sequence UNIQUE (run_id, sequence);


--
-- Name: chat_run_transport_attempts uq_chat_run_transport_attempts_run_seq; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_transport_attempts
    ADD CONSTRAINT uq_chat_run_transport_attempts_run_seq UNIQUE (run_id, seq);


--
-- Name: chat_runs uq_chat_runs_session_id_branch; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_runs
    ADD CONSTRAINT uq_chat_runs_session_id_branch UNIQUE (session_id, id, branch_id);


--
-- Name: chat_runs uq_chat_runs_user_session_idempotency; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_runs
    ADD CONSTRAINT uq_chat_runs_user_session_idempotency UNIQUE (user_id, session_id, idempotency_key);


--
-- Name: config_layer_bounds uq_config_layer_bounds_scope; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.config_layer_bounds
    ADD CONSTRAINT uq_config_layer_bounds_scope UNIQUE (layer, scope_id, config_key);


--
-- Name: config_locks uq_config_locks_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.config_locks
    ADD CONSTRAINT uq_config_locks_key UNIQUE (domain, config_key);


--
-- Name: context_events uq_context_events_session_sequence; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_events
    ADD CONSTRAINT uq_context_events_session_sequence UNIQUE (session_id, sequence);


--
-- Name: context_projections uq_context_projections_session_type_branch; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_projections
    ADD CONSTRAINT uq_context_projections_session_type_branch UNIQUE (session_id, projection_type, branch_id);


--
-- Name: context_source_hashes uq_context_source_hashes_workspace_root_source; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_source_hashes
    ADD CONSTRAINT uq_context_source_hashes_workspace_root_source UNIQUE (workspace_id, root_id, source_key);


--
-- Name: harness_dsh_v4_attachments uq_dsh_v4_attachments_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_attachments
    ADD CONSTRAINT uq_dsh_v4_attachments_key UNIQUE (workspace_id, session_id, event_seq, source_ref);


--
-- Name: harness_dsh_v4_session_edges uq_dsh_v4_edges_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_session_edges
    ADD CONSTRAINT uq_dsh_v4_edges_key UNIQUE (workspace_id, parent_session_id, child_session_id, relation_type);


--
-- Name: harness_dsh_v4_events uq_dsh_v4_events_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_events
    ADD CONSTRAINT uq_dsh_v4_events_key UNIQUE (workspace_id, session_id, source_seq);


--
-- Name: harness_dsh_v4_sessions uq_dsh_v4_sessions_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_sessions
    ADD CONSTRAINT uq_dsh_v4_sessions_key UNIQUE (workspace_id, source_session_id);


--
-- Name: harness_dsh_v4_sessions uq_dsh_v4_sessions_scope_id; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_sessions
    ADD CONSTRAINT uq_dsh_v4_sessions_scope_id UNIQUE (workspace_id, id);


--
-- Name: harness_dsh_v4_subagents uq_dsh_v4_subagents_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_subagents
    ADD CONSTRAINT uq_dsh_v4_subagents_key UNIQUE (workspace_id, session_id, child_session_id, kind);


--
-- Name: harness_dsh_v4_tasks uq_dsh_v4_tasks_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_tasks
    ADD CONSTRAINT uq_dsh_v4_tasks_key UNIQUE (workspace_id, session_id, team_id, task_id);


--
-- Name: harness_dsh_v4_todos uq_dsh_v4_todos_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_todos
    ADD CONSTRAINT uq_dsh_v4_todos_key UNIQUE (workspace_id, session_id, "position");


--
-- Name: guard_surface_applications uq_guard_surface_delivery; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.guard_surface_applications
    ADD CONSTRAINT uq_guard_surface_delivery UNIQUE (delivery_id);


--
-- Name: harness_attachment_links uq_harness_attachment_links_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_attachment_links
    ADD CONSTRAINT uq_harness_attachment_links_key UNIQUE (workspace_id, harness_event_id, source_kind, source_ref);


--
-- Name: harness_event_chunks uq_harness_event_chunks_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_event_chunks
    ADD CONSTRAINT uq_harness_event_chunks_key UNIQUE (workspace_id, event_id, chunk_no);


--
-- Name: harness_events uq_harness_events_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_events
    ADD CONSTRAINT uq_harness_events_key UNIQUE (workspace_id, session_id, source_event_id);


--
-- Name: harness_events uq_harness_events_scope_id; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_events
    ADD CONSTRAINT uq_harness_events_scope_id UNIQUE (workspace_id, id);


--
-- Name: harness_import_items uq_harness_import_items_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_import_items
    ADD CONSTRAINT uq_harness_import_items_key UNIQUE (workspace_id, import_id, source_session_id);


--
-- Name: harness_imports uq_harness_imports_scope_id; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_imports
    ADD CONSTRAINT uq_harness_imports_scope_id UNIQUE (workspace_id, id);


--
-- Name: harness_sessions uq_harness_sessions_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_sessions
    ADD CONSTRAINT uq_harness_sessions_key UNIQUE (workspace_id, source_id, source_session_id);


--
-- Name: harness_sessions uq_harness_sessions_scope_id; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_sessions
    ADD CONSTRAINT uq_harness_sessions_scope_id UNIQUE (workspace_id, id);


--
-- Name: harness_sources uq_harness_sources_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_sources
    ADD CONSTRAINT uq_harness_sources_key UNIQUE (workspace_id, source_kind, source_id);


--
-- Name: harness_sources uq_harness_sources_scope_id; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_sources
    ADD CONSTRAINT uq_harness_sources_scope_id UNIQUE (workspace_id, id);


--
-- Name: human_notifications uq_human_notifications_delivery_recipient; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.human_notifications
    ADD CONSTRAINT uq_human_notifications_delivery_recipient UNIQUE (delivery_id, recipient_user_id);


--
-- Name: inbox uq_inbox_session_type_ref; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.inbox
    ADD CONSTRAINT uq_inbox_session_type_ref UNIQUE (to_session_id, type, ref);


--
-- Name: instance_identity uq_instance_identity_instance; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.instance_identity
    ADD CONSTRAINT uq_instance_identity_instance UNIQUE (instance_id);


--
-- Name: mcp_budget_entries uq_mcp_budget_entries_phase; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_budget_entries
    ADD CONSTRAINT uq_mcp_budget_entries_phase UNIQUE (operation_item_id, phase);


--
-- Name: mcp_instance_servers uq_mcp_instance_servers_name; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_instance_servers
    ADD CONSTRAINT uq_mcp_instance_servers_name UNIQUE (name);


--
-- Name: mcp_packages uq_mcp_packages_id_digest; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_packages
    ADD CONSTRAINT uq_mcp_packages_id_digest UNIQUE (package_id, digest);


--
-- Name: mcp_packages uq_mcp_packages_id_version; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_packages
    ADD CONSTRAINT uq_mcp_packages_id_version UNIQUE (package_id, version);


--
-- Name: mcp_stdio_servers uq_mcp_stdio_servers_workspace_name; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_stdio_servers
    ADD CONSTRAINT uq_mcp_stdio_servers_workspace_name UNIQUE (workspace_id, name);


--
-- Name: message_attachments uq_message_attachments_position; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.message_attachments
    ADD CONSTRAINT uq_message_attachments_position UNIQUE (message_id, "position");


--
-- Name: messages uq_messages_session_id_id_branch_run; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.messages
    ADD CONSTRAINT uq_messages_session_id_id_branch_run UNIQUE (session_id, id, branch_id, run_id);


--
-- Name: oauth_credentials uq_oauth_credential_binding; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.oauth_credentials
    ADD CONSTRAINT uq_oauth_credential_binding UNIQUE (user_id, workspace_id, server_id);


--
-- Name: org_unit_preset_bindings uq_org_unit_role_bindings; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.org_unit_preset_bindings
    ADD CONSTRAINT uq_org_unit_role_bindings UNIQUE (org_unit_id, role_id);


--
-- Name: org_units uq_org_units_path; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.org_units
    ADD CONSTRAINT uq_org_units_path UNIQUE (path);


--
-- Name: org_units uq_org_units_sibling_name; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.org_units
    ADD CONSTRAINT uq_org_units_sibling_name UNIQUE NULLS NOT DISTINCT (parent_id, name);


--
-- Name: plugin_bindings uq_plugin_bindings_workspace_plugin; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.plugin_bindings
    ADD CONSTRAINT uq_plugin_bindings_workspace_plugin UNIQUE (workspace_id, plugin_id);


--
-- Name: provider_connections uq_provider_connections_owner_provider_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_connections
    ADD CONSTRAINT uq_provider_connections_owner_provider_key UNIQUE (owner_type, owner_id, provider_id, connection_key);


--
-- Name: provider_credential_leases uq_provider_credential_leases_hash; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_credential_leases
    ADD CONSTRAINT uq_provider_credential_leases_hash UNIQUE (lease_hash);


--
-- Name: proxy_registry uq_proxy_registry_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.proxy_registry
    ADD CONSTRAINT uq_proxy_registry_key UNIQUE (proxy_key);


--
-- Name: harness_raw_frames uq_raw_frames_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_raw_frames
    ADD CONSTRAINT uq_raw_frames_key UNIQUE (workspace_id, snapshot_id, frame_no);


--
-- Name: harness_raw_snapshots uq_raw_snapshots_scope_id; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_raw_snapshots
    ADD CONSTRAINT uq_raw_snapshots_scope_id UNIQUE (workspace_id, id);


--
-- Name: harness_raw_snapshots uq_raw_snapshots_session; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_raw_snapshots
    ADD CONSTRAINT uq_raw_snapshots_session UNIQUE (workspace_id, source_session_id);


--
-- Name: grant_preset_bindings uq_role_bindings; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.grant_preset_bindings
    ADD CONSTRAINT uq_role_bindings UNIQUE NULLS NOT DISTINCT (role_id, subject_type, subject_id, scope_type, scope_id);


--
-- Name: run_checkpoints uq_run_checkpoints_workspace_root_source_run; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.run_checkpoints
    ADD CONSTRAINT uq_run_checkpoints_workspace_root_source_run UNIQUE (workspace_id, root_id, source_run_id);


--
-- Name: run_checkpoints uq_run_checkpoints_workspace_slice; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.run_checkpoints
    ADD CONSTRAINT uq_run_checkpoints_workspace_slice UNIQUE (workspace_id, slice_ref);


--
-- Name: scratchpad_containers uq_scratchpad_container_owner; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.scratchpad_containers
    ADD CONSTRAINT uq_scratchpad_container_owner UNIQUE (owner_principal_type, owner_principal_id);


--
-- Name: scratchpad_notebooks uq_scratchpad_notebook_container_title; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.scratchpad_notebooks
    ADD CONSTRAINT uq_scratchpad_notebook_container_title UNIQUE (container_id, title);


--
-- Name: session_branches uq_session_branches_session_id_id; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_branches
    ADD CONSTRAINT uq_session_branches_session_id_id UNIQUE (session_id, id);


--
-- Name: session_draft_files uq_session_draft_files_position; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_draft_files
    ADD CONSTRAINT uq_session_draft_files_position UNIQUE (session_id, "position");


--
-- Name: session_follow_up_items uq_session_follow_up_items_session_idempotency; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_follow_up_items
    ADD CONSTRAINT uq_session_follow_up_items_session_idempotency UNIQUE (session_id, idempotency_key);


--
-- Name: session_follow_up_items uq_session_follow_up_items_session_sequence; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_follow_up_items
    ADD CONSTRAINT uq_session_follow_up_items_session_sequence UNIQUE (session_id, queue_sequence);


--
-- Name: session_fork_requests uq_session_fork_requests_source_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_fork_requests
    ADD CONSTRAINT uq_session_fork_requests_source_key UNIQUE (source_session_id, idempotency_key);


--
-- Name: skill_bindings uq_skill_bindings; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.skill_bindings
    ADD CONSTRAINT uq_skill_bindings UNIQUE NULLS NOT DISTINCT (skill_id, subject_type, subject_id, scope_type, scope_id);


--
-- Name: skills uq_skills_qualified_name; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.skills
    ADD CONSTRAINT uq_skills_qualified_name UNIQUE NULLS NOT DISTINCT (name, definition_scope_type, definition_scope_id, definition_scope_user_id);


--
-- Name: team_tasks uq_team_tasks_board_no; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.team_tasks
    ADD CONSTRAINT uq_team_tasks_board_no UNIQUE (team_root_session_id, task_no);


--
-- Name: terminal_sandboxes uq_terminal_sandboxes_invocation; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.terminal_sandboxes
    ADD CONSTRAINT uq_terminal_sandboxes_invocation UNIQUE (invocation_id);


--
-- Name: terminal_sandboxes uq_terminal_sandboxes_run; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.terminal_sandboxes
    ADD CONSTRAINT uq_terminal_sandboxes_run UNIQUE (run_id);


--
-- Name: terminal_sandboxes uq_terminal_sandboxes_terminal; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.terminal_sandboxes
    ADD CONSTRAINT uq_terminal_sandboxes_terminal UNIQUE (terminal_id);


--
-- Name: trigger_deliveries uq_trigger_deliveries_subscription_event; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_deliveries
    ADD CONSTRAINT uq_trigger_deliveries_subscription_event UNIQUE (subscription_id, event_id);


--
-- Name: trigger_events uq_trigger_events_key; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_events
    ADD CONSTRAINT uq_trigger_events_key UNIQUE (event_key);


--
-- Name: trigger_schedule_occurrences uq_trigger_schedule_occurrences_identity; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_schedule_occurrences
    ADD CONSTRAINT uq_trigger_schedule_occurrences_identity UNIQUE (schedule_id, occurrence_key);


--
-- Name: users uq_users_email; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.users
    ADD CONSTRAINT uq_users_email UNIQUE (email);


--
-- Name: webhook_endpoints uq_webhook_endpoints_subscription; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.webhook_endpoints
    ADD CONSTRAINT uq_webhook_endpoints_subscription UNIQUE (subscription_id);


--
-- Name: webhook_receipts uq_webhook_receipts_event; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.webhook_receipts
    ADD CONSTRAINT uq_webhook_receipts_event UNIQUE (endpoint_id, external_event_id);


--
-- Name: webhook_receipts uq_webhook_receipts_nonce; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.webhook_receipts
    ADD CONSTRAINT uq_webhook_receipts_nonce UNIQUE (endpoint_id, nonce);


--
-- Name: workspace_execution_specs uq_workspace_execution_specs_workspace_generation; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_execution_specs
    ADD CONSTRAINT uq_workspace_execution_specs_workspace_generation UNIQUE (workspace_id, generation);


--
-- Name: workspace_imports uq_workspace_imports_owner_idempotency; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_imports
    ADD CONSTRAINT uq_workspace_imports_owner_idempotency UNIQUE (owner_id, idempotency_key);


--
-- Name: workspace_mcp_disabled uq_workspace_mcp_disabled_workspace_server; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_mcp_disabled
    ADD CONSTRAINT uq_workspace_mcp_disabled_workspace_server UNIQUE (workspace_id, server_name);


--
-- Name: workspace_member_permission_defaults uq_workspace_member_permission_defaults_principal; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_member_permission_defaults
    ADD CONSTRAINT uq_workspace_member_permission_defaults_principal UNIQUE (workspace_id, principal_kind, principal_id);


--
-- Name: workspace_roots uq_workspace_roots_id_workspace; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_roots
    ADD CONSTRAINT uq_workspace_roots_id_workspace UNIQUE (id, workspace_id);


--
-- Name: workspace_tasks uq_workspace_tasks_no; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_tasks
    ADD CONSTRAINT uq_workspace_tasks_no UNIQUE (workspace_id, task_no);


--
-- Name: user_layout_preferences user_layout_preferences_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.user_layout_preferences
    ADD CONSTRAINT user_layout_preferences_pkey PRIMARY KEY (id);


--
-- Name: user_questions user_questions_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.user_questions
    ADD CONSTRAINT user_questions_pkey PRIMARY KEY (id);


--
-- Name: users users_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.users
    ADD CONSTRAINT users_pkey PRIMARY KEY (id);


--
-- Name: webhook_endpoints webhook_endpoints_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.webhook_endpoints
    ADD CONSTRAINT webhook_endpoints_pkey PRIMARY KEY (id);


--
-- Name: webhook_receipts webhook_receipts_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.webhook_receipts
    ADD CONSTRAINT webhook_receipts_pkey PRIMARY KEY (id);


--
-- Name: workspace_execution_specs workspace_execution_specs_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_execution_specs
    ADD CONSTRAINT workspace_execution_specs_pkey PRIMARY KEY (id);


--
-- Name: workspace_imports workspace_imports_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_imports
    ADD CONSTRAINT workspace_imports_pkey PRIMARY KEY (id);


--
-- Name: workspace_job_history workspace_job_history_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_job_history
    ADD CONSTRAINT workspace_job_history_pkey PRIMARY KEY (id);


--
-- Name: workspace_jobs workspace_jobs_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_jobs
    ADD CONSTRAINT workspace_jobs_pkey PRIMARY KEY (id);


--
-- Name: workspace_lifecycle_operations workspace_lifecycle_operations_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_lifecycle_operations
    ADD CONSTRAINT workspace_lifecycle_operations_pkey PRIMARY KEY (id);


--
-- Name: workspace_mcp_disabled workspace_mcp_disabled_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_mcp_disabled
    ADD CONSTRAINT workspace_mcp_disabled_pkey PRIMARY KEY (id);


--
-- Name: workspace_member_permission_defaults workspace_member_permission_defaults_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_member_permission_defaults
    ADD CONSTRAINT workspace_member_permission_defaults_pkey PRIMARY KEY (id);


--
-- Name: workspace_roots workspace_roots_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_roots
    ADD CONSTRAINT workspace_roots_pkey PRIMARY KEY (id);


--
-- Name: workspace_tasks workspace_tasks_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_tasks
    ADD CONSTRAINT workspace_tasks_pkey PRIMARY KEY (id);


--
-- Name: workspaces workspaces_pkey; Type: CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspaces
    ADD CONSTRAINT workspaces_pkey PRIMARY KEY (id);


--
-- Name: document_chunks_embedding_hnsw_idx; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX document_chunks_embedding_hnsw_idx ON public.document_chunks USING hnsw (embedding public.vector_cosine_ops);


--
-- Name: document_chunks_partition_idx; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX document_chunks_partition_idx ON public.document_chunks USING btree (workspace_id, connection_owner_type, connection_owner_id, provider_connection_id, api_type_id, api_type_version, model_id, dimension, doc_id);


--
-- Name: idx_agent_graph_checkpoint_lineages_session; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_graph_checkpoint_lineages_session ON public.agent_graph_checkpoint_lineages USING btree (session_id, created_at);


--
-- Name: idx_agent_graph_checkpoint_writes_lineage; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_graph_checkpoint_writes_lineage ON public.agent_graph_checkpoint_writes USING btree (lineage_id, thread_id, checkpoint_ns, checkpoint_id);


--
-- Name: idx_agent_graph_checkpoints_lineage_order; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_graph_checkpoints_lineage_order ON public.agent_graph_checkpoints USING btree (lineage_id, checkpoint_ns, created_at, checkpoint_id);


--
-- Name: idx_agent_lineage_invocation_lineage_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_lineage_invocation_lineage_status ON public.agent_lineage_invocations USING btree (lineage_id, status, created_at);


--
-- Name: idx_agent_principals_agent_owner; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_principals_agent_owner ON public.agent_principals USING btree (agent_owner_user_id);


--
-- Name: idx_agent_principals_created_by_user; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_principals_created_by_user ON public.agent_principals USING btree (created_by_user_id);


--
-- Name: idx_agent_principals_preset; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_principals_preset ON public.agent_principals USING btree (preset_id) WHERE (preset_id IS NOT NULL);


--
-- Name: idx_agent_run_tokens_unrevoked_expiry; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_run_tokens_unrevoked_expiry ON public.agent_run_tokens USING btree (expires_at) WHERE (revoked_at IS NULL);


--
-- Name: idx_agent_templates_preset; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_templates_preset ON public.agent_templates USING btree (preset_id);


--
-- Name: idx_agent_templates_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_templates_scope ON public.agent_templates USING btree (scope, scope_id);


--
-- Name: idx_agent_templates_source_principal; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_templates_source_principal ON public.agent_templates USING btree (source_principal_id);


--
-- Name: idx_agent_user_data_consents_user_agent_granted; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_agent_user_data_consents_user_agent_granted ON public.agent_user_data_consents USING btree (target_user_id, agent_principal_id, granted_at DESC, id DESC);


--
-- Name: idx_announcement_reads_user; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_announcement_reads_user ON public.announcement_reads USING btree (user_id, read_at DESC);


--
-- Name: idx_announcements_feed; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_announcements_feed ON public.announcements USING btree (created_at DESC, id DESC);


--
-- Name: idx_announcements_mentions; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_announcements_mentions ON public.announcements USING gin (mentions);


--
-- Name: idx_announcements_refs; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_announcements_refs ON public.announcements USING gin (refs);


--
-- Name: idx_announcements_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_announcements_workspace ON public.announcements USING btree (workspace_id, created_at DESC) WHERE (workspace_id IS NOT NULL);


--
-- Name: idx_approval_history_run_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_approval_history_run_created ON public.approval_history USING btree (run_id, created_at);


--
-- Name: idx_approval_requests_audit_user_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_approval_requests_audit_user_created ON public.approval_requests USING btree (user_id, created_at DESC);


--
-- Name: idx_approval_requests_audit_workspace_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_approval_requests_audit_workspace_created ON public.approval_requests USING btree (workspace_id, created_at DESC);


--
-- Name: idx_approval_requests_grant_consumption; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_approval_requests_grant_consumption ON public.approval_requests USING btree (request_id, state, grant_consumed_at);


--
-- Name: idx_approval_requests_reuse_lookup; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_approval_requests_reuse_lookup ON public.approval_requests USING btree (session_id, tool, arguments_hash);


--
-- Name: idx_approval_requests_run_state; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_approval_requests_run_state ON public.approval_requests USING btree (run_id, state);


--
-- Name: idx_approval_requests_session_state; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_approval_requests_session_state ON public.approval_requests USING btree (session_id, user_id, workspace_id, state, created_at);


--
-- Name: idx_approval_requests_user_workspace_state; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_approval_requests_user_workspace_state ON public.approval_requests USING btree (user_id, workspace_id, state, created_at);


--
-- Name: idx_audit_logs_action; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_audit_logs_action ON public.audit_logs USING btree (action);


--
-- Name: idx_audit_logs_scope_created_at; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_audit_logs_scope_created_at ON public.audit_logs USING btree (audit_scope, created_at DESC);


--
-- Name: idx_audit_logs_user_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_audit_logs_user_id ON public.audit_logs USING btree (user_id);


--
-- Name: idx_audit_logs_workspace_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_audit_logs_workspace_id ON public.audit_logs USING btree (workspace_id);


--
-- Name: idx_blob_objects_root_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_blob_objects_root_status ON public.blob_objects USING btree (storage_root_id, status, created_at);


--
-- Name: idx_blob_objects_status_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_blob_objects_status_created ON public.blob_objects USING btree (status, created_at);


--
-- Name: idx_calendar_events_calendar_window; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_calendar_events_calendar_window ON public.calendar_events USING btree (calendar_id, starts_at, ends_at);


--
-- Name: idx_calendar_events_linked_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_calendar_events_linked_run ON public.calendar_events USING btree (linked_run_id) WHERE (linked_run_id IS NOT NULL);


--
-- Name: idx_calendar_events_owner_window; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_calendar_events_owner_window ON public.calendar_events USING btree (owner_user_id, starts_at, ends_at);


--
-- Name: idx_calendar_events_owner_workspace_window; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_calendar_events_owner_workspace_window ON public.calendar_events USING btree (owner_user_id, workspace_id, starts_at, ends_at) WHERE (workspace_id IS NOT NULL);


--
-- Name: idx_calendar_events_subject_occurrence; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_calendar_events_subject_occurrence ON public.calendar_events USING btree (subject_user_id, occurrence_key) WHERE (subject_user_id IS NOT NULL);


--
-- Name: idx_calendar_events_subject_window; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_calendar_events_subject_window ON public.calendar_events USING btree (subject_user_id, starts_at, ends_at) WHERE (subject_user_id IS NOT NULL);


--
-- Name: idx_calendar_events_workspace_busy; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_calendar_events_workspace_busy ON public.calendar_events USING btree (workspace_id, starts_at, ends_at) WHERE ((workspace_id IS NOT NULL) AND ((view_kind)::text = 'schedule'::text) AND ((status)::text = 'accepted'::text) AND ((availability)::text <> 'free'::text));


--
-- Name: idx_calendar_reminder_configs_event; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_calendar_reminder_configs_event ON public.calendar_reminder_configs USING btree (calendar_event_id, offset_sec);


--
-- Name: idx_calendar_reminder_configs_subscription; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_calendar_reminder_configs_subscription ON public.calendar_reminder_configs USING btree (subscription_id);


--
-- Name: idx_calendars_owner; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_calendars_owner ON public.calendars USING btree (owner_principal_kind, owner_principal_id, status);


--
-- Name: idx_calendars_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_calendars_workspace ON public.calendars USING btree (workspace_id, status) WHERE (workspace_id IS NOT NULL);


--
-- Name: idx_chat_run_child_joins_parent_state; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_run_child_joins_parent_state ON public.chat_run_child_joins USING btree (parent_run_id, state);


--
-- Name: idx_chat_run_child_joins_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_run_child_joins_workspace ON public.chat_run_child_joins USING btree (workspace_id, created_at DESC);


--
-- Name: idx_chat_run_grants_session; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_run_grants_session ON public.chat_run_grants USING btree (session_id);


--
-- Name: idx_chat_run_guidance_run_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_run_guidance_run_status ON public.chat_run_guidance USING btree (run_id, status);


--
-- Name: idx_chat_run_guidance_session; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_run_guidance_session ON public.chat_run_guidance USING btree (session_id);


--
-- Name: idx_chat_run_history_session_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_run_history_session_created ON public.chat_run_history USING btree (session_id, created_at);


--
-- Name: idx_chat_run_transport_attempts_running_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_run_transport_attempts_running_run ON public.chat_run_transport_attempts USING btree (run_id) WHERE ((status)::text = 'running'::text);


--
-- Name: idx_chat_run_transport_attempts_session_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_run_transport_attempts_session_id ON public.chat_run_transport_attempts USING btree (session_id);


--
-- Name: idx_chat_runs_active_lease; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_active_lease ON public.chat_runs USING btree (session_id, status, lease_expires_at);


--
-- Name: idx_chat_runs_agent_principal_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_agent_principal_id ON public.chat_runs USING btree (agent_principal_id) WHERE (agent_principal_id IS NOT NULL);


--
-- Name: idx_chat_runs_audit_user_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_audit_user_created ON public.chat_runs USING btree (user_id, created_at DESC);


--
-- Name: idx_chat_runs_audit_workspace_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_audit_workspace_created ON public.chat_runs USING btree (workspace_id, created_at DESC);


--
-- Name: idx_chat_runs_awaiting_child_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_awaiting_child_run ON public.chat_runs USING btree (awaiting_child_run_id) WHERE (awaiting_child_run_id IS NOT NULL);


--
-- Name: idx_chat_runs_continuation_source; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_continuation_source ON public.chat_runs USING btree (continuation_source_run_id) WHERE (continuation_source_run_id IS NOT NULL);


--
-- Name: idx_chat_runs_parent_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_parent_run ON public.chat_runs USING btree (parent_run_id) WHERE (parent_run_id IS NOT NULL);


--
-- Name: idx_chat_runs_provider_connection; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_provider_connection ON public.chat_runs USING btree (provider_connection_id, connection_revision);


--
-- Name: idx_chat_runs_session_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_session_created ON public.chat_runs USING btree (session_id, created_at);


--
-- Name: idx_chat_runs_waiting_on_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_waiting_on_run ON public.chat_runs USING btree (waiting_on_run_id) WHERE (waiting_on_run_id IS NOT NULL);


--
-- Name: idx_chat_runs_workspace_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_workspace_id ON public.chat_runs USING btree (workspace_id);


--
-- Name: idx_chat_runs_workspace_working_root_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_chat_runs_workspace_working_root_status ON public.chat_runs USING btree (workspace_id, working_root_id, status) WHERE (working_root_id IS NOT NULL);


--
-- Name: idx_collab_decisions_project; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_collab_decisions_project ON public.collab_decisions USING btree (workspace_id, project_key) WHERE (project_key IS NOT NULL);


--
-- Name: idx_collab_decisions_refs; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_collab_decisions_refs ON public.collab_decisions USING gin (refs);


--
-- Name: idx_collab_decisions_replaces; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_collab_decisions_replaces ON public.collab_decisions USING gin (replaces);


--
-- Name: idx_collab_decisions_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_collab_decisions_status ON public.collab_decisions USING btree (workspace_id, status);


--
-- Name: idx_collab_decisions_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_collab_decisions_workspace ON public.collab_decisions USING btree (workspace_id, created_at DESC, id DESC);


--
-- Name: idx_config_audit_config_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_config_audit_config_id ON public.config_audit USING btree (config_id);


--
-- Name: idx_config_layer_bounds_lookup; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_config_layer_bounds_lookup ON public.config_layer_bounds USING btree (config_key, layer, scope_id);


--
-- Name: idx_config_locks_domain; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_config_locks_domain ON public.config_locks USING btree (domain);


--
-- Name: idx_context_events_event_type; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_context_events_event_type ON public.context_events USING btree (event_type);


--
-- Name: idx_context_events_session_branch_sequence; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_context_events_session_branch_sequence ON public.context_events USING btree (session_id, branch_id, sequence);


--
-- Name: idx_context_events_session_correlation; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_context_events_session_correlation ON public.context_events USING btree (session_id, correlation_id, sequence);


--
-- Name: idx_context_events_workspace_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_context_events_workspace_id ON public.context_events USING btree (workspace_id);


--
-- Name: idx_context_projections_workspace_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_context_projections_workspace_id ON public.context_projections USING btree (workspace_id);


--
-- Name: idx_context_source_hashes_source_key; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_context_source_hashes_source_key ON public.context_source_hashes USING btree (source_key);


--
-- Name: idx_conversation_threads_scope_updated; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_conversation_threads_scope_updated ON public.conversation_threads USING btree (scope_type, scope_id, updated_at DESC, id);


--
-- Name: idx_credential_events_credential_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_credential_events_credential_created ON public.credential_events USING btree (credential_id, created_at DESC);


--
-- Name: idx_credential_leases_credential; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_credential_leases_credential ON public.credential_leases USING btree (credential_id);


--
-- Name: idx_credential_leases_expires; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_credential_leases_expires ON public.credential_leases USING btree (expires_at);


--
-- Name: idx_credentials_key_version; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_credentials_key_version ON public.credentials USING btree (key_version);


--
-- Name: idx_credentials_owner_active; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_credentials_owner_active ON public.credentials USING btree (owner_type, owner_id) WHERE (deleted_at IS NULL);


--
-- Name: idx_decision_guard_profiles_principal_enabled; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_decision_guard_profiles_principal_enabled ON public.decision_guard_profiles USING btree (principal_id, owner_user_id) WHERE enabled;


--
-- Name: idx_decision_records_on_behalf_user_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_decision_records_on_behalf_user_created ON public.decision_records USING btree (on_behalf_of_user_id, created_at DESC, id DESC);


--
-- Name: idx_decision_records_subject; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_decision_records_subject ON public.decision_records USING btree (subject_kind, subject_id, created_at DESC);


--
-- Name: idx_dsh_v4_edges_child; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_dsh_v4_edges_child ON public.harness_dsh_v4_session_edges USING btree (workspace_id, child_session_id);


--
-- Name: idx_dsh_v4_events_session_seq; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_dsh_v4_events_session_seq ON public.harness_dsh_v4_events USING btree (workspace_id, session_id, source_seq);


--
-- Name: idx_dsh_v4_events_type; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_dsh_v4_events_type ON public.harness_dsh_v4_events USING btree (workspace_id, event_type);


--
-- Name: idx_dsh_v4_sessions_parent; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_dsh_v4_sessions_parent ON public.harness_dsh_v4_sessions USING btree (workspace_id, parent_session_id);


--
-- Name: idx_dsh_v4_subagents_child; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_dsh_v4_subagents_child ON public.harness_dsh_v4_subagents USING btree (workspace_id, child_session_id);


--
-- Name: idx_dsh_v4_tasks_board; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_dsh_v4_tasks_board ON public.harness_dsh_v4_tasks USING btree (workspace_id, session_id, status, task_id);


--
-- Name: idx_files_blob_active; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_files_blob_active ON public.files USING btree (blob_id) WHERE ((status)::text = 'active'::text);


--
-- Name: idx_files_owner_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_files_owner_created ON public.files USING btree (owner_user_id, created_at DESC);


--
-- Name: idx_files_workspace_active; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_files_workspace_active ON public.files USING btree (workspace_id, created_at DESC) WHERE ((status)::text = 'active'::text);


--
-- Name: idx_grants_subject; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_grants_subject ON public.grants USING btree (subject_type, subject_id);


--
-- Name: idx_grants_subject_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_grants_subject_scope ON public.grants USING btree (subject_type, subject_id, scope_type, scope_id);


--
-- Name: idx_guard_surface_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_guard_surface_run ON public.guard_surface_applications USING btree (run_id, applied_at DESC, id DESC);


--
-- Name: idx_guard_surface_session_applied; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_guard_surface_session_applied ON public.guard_surface_applications USING btree (session_id, applied_at DESC) WHERE ((status)::text = 'applied'::text);


--
-- Name: idx_harness_attachment_links_event; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_attachment_links_event ON public.harness_attachment_links USING btree (harness_event_id);


--
-- Name: idx_harness_attachment_links_file; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_attachment_links_file ON public.harness_attachment_links USING btree (file_id);


--
-- Name: idx_harness_attachment_links_workspace_event; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_attachment_links_workspace_event ON public.harness_attachment_links USING btree (workspace_id, harness_event_id);


--
-- Name: idx_harness_event_chunks_search; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_event_chunks_search ON public.harness_event_chunks USING gin (to_tsvector('simple'::regconfig, chunk_text));


--
-- Name: idx_harness_events_raw_file; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_events_raw_file ON public.harness_events USING btree (raw_file_id) WHERE (raw_file_id IS NOT NULL);


--
-- Name: idx_harness_events_session_sequence; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_events_session_sequence ON public.harness_events USING btree (workspace_id, session_id, sequence);


--
-- Name: idx_harness_import_items_import_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_import_items_import_status ON public.harness_import_items USING btree (workspace_id, import_id, status);


--
-- Name: idx_harness_import_items_workspace_session; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_import_items_workspace_session ON public.harness_import_items USING btree (workspace_id, source_session_id, started_at DESC);


--
-- Name: idx_harness_imports_workspace_started; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_imports_workspace_started ON public.harness_imports USING btree (workspace_id, started_at DESC);


--
-- Name: idx_harness_imports_workspace_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_imports_workspace_status ON public.harness_imports USING btree (workspace_id, status, started_at DESC);


--
-- Name: idx_harness_sessions_workspace_import; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_sessions_workspace_import ON public.harness_sessions USING btree (workspace_id, last_imported_at DESC);


--
-- Name: idx_harness_sources_workspace_import; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_harness_sources_workspace_import ON public.harness_sources USING btree (workspace_id, last_import_at DESC);


--
-- Name: idx_human_notifications_recipient; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_human_notifications_recipient ON public.human_notifications USING btree (recipient_user_id, created_at DESC);


--
-- Name: idx_human_notifications_security_inbox; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_human_notifications_security_inbox ON public.human_notifications USING btree (recipient_user_id, accessed_at DESC, id DESC) WHERE (audit_log_id IS NOT NULL);


--
-- Name: idx_human_notifications_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_human_notifications_workspace ON public.human_notifications USING btree (workspace_id, created_at DESC);


--
-- Name: idx_inter_session_messages_root; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_inter_session_messages_root ON public.inter_session_messages USING btree (root_session_id, created_at DESC);


--
-- Name: idx_inter_session_messages_target; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_inter_session_messages_target ON public.inter_session_messages USING btree (to_session_id, created_at DESC);


--
-- Name: idx_judge_decisions_participant; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_judge_decisions_participant ON public.judge_decisions USING btree (participant_id);


--
-- Name: idx_judge_decisions_session_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_judge_decisions_session_created ON public.judge_decisions USING btree (session_id, created_at DESC);


--
-- Name: idx_mcp_attempts_invocation_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mcp_attempts_invocation_status ON public.mcp_attempts USING btree (invocation_id, status);


--
-- Name: idx_mcp_dispatch_history_invocation_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mcp_dispatch_history_invocation_created ON public.mcp_dispatch_history USING btree (invocation_id, created_at);


--
-- Name: idx_mcp_invocations_audit_workspace_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mcp_invocations_audit_workspace_created ON public.mcp_invocations USING btree (workspace_id, created_at DESC);


--
-- Name: idx_mcp_invocations_user; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mcp_invocations_user ON public.mcp_invocations USING btree (user_id, created_at);


--
-- Name: idx_mcp_invocations_workspace_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mcp_invocations_workspace_status ON public.mcp_invocations USING btree (workspace_id, status);


--
-- Name: idx_mcp_remote_servers_workspace_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mcp_remote_servers_workspace_id ON public.mcp_remote_servers USING btree (workspace_id);


--
-- Name: idx_mcp_stdio_servers_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mcp_stdio_servers_workspace ON public.mcp_stdio_servers USING btree (workspace_id);


--
-- Name: idx_mcp_tool_aliases_server; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_mcp_tool_aliases_server ON public.mcp_tool_aliases USING btree (workspace_id, server_id);


--
-- Name: idx_message_attachments_file; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_message_attachments_file ON public.message_attachments USING btree (file_id);


--
-- Name: idx_messages_run_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_messages_run_id ON public.messages USING btree (run_id);


--
-- Name: idx_messages_session_branch_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_messages_session_branch_run ON public.messages USING btree (session_id, branch_id, run_id);


--
-- Name: idx_messages_session_created_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_messages_session_created_id ON public.messages USING btree (session_id, created_at, id);


--
-- Name: idx_messages_session_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_messages_session_id ON public.messages USING btree (session_id);


--
-- Name: idx_oauth_credentials_server; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_oauth_credentials_server ON public.oauth_credentials USING btree (server_id);


--
-- Name: idx_oauth_credentials_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_oauth_credentials_workspace ON public.oauth_credentials USING btree (workspace_id);


--
-- Name: idx_org_unit_members_unit; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_org_unit_members_unit ON public.org_unit_members USING btree (org_unit_id);


--
-- Name: idx_org_unit_role_bindings_unit; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_org_unit_role_bindings_unit ON public.org_unit_preset_bindings USING btree (org_unit_id);


--
-- Name: idx_org_units_parent; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_org_units_parent ON public.org_units USING btree (parent_id);


--
-- Name: idx_org_units_path; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_org_units_path ON public.org_units USING gist (path);


--
-- Name: idx_plugin_bindings_plugin; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_plugin_bindings_plugin ON public.plugin_bindings USING btree (plugin_id, digest);


--
-- Name: idx_plugin_bindings_workspace_state; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_plugin_bindings_workspace_state ON public.plugin_bindings USING btree (workspace_id, state);


--
-- Name: idx_plugin_kv_expires_at; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_plugin_kv_expires_at ON public.plugin_kv USING btree (expires_at) WHERE (expires_at IS NOT NULL);


--
-- Name: idx_plugin_kv_orphaned_at; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_plugin_kv_orphaned_at ON public.plugin_kv USING btree (orphaned_at) WHERE (orphaned_at IS NOT NULL);


--
-- Name: idx_plugin_kv_prefix; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_plugin_kv_prefix ON public.plugin_kv USING btree (binding_id, namespace, key text_pattern_ops);


--
-- Name: idx_provider_connection_audit_connection; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_provider_connection_audit_connection ON public.provider_connection_audit USING btree (provider_connection_id, created_at);


--
-- Name: idx_provider_connection_audit_owner; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_provider_connection_audit_owner ON public.provider_connection_audit USING btree (owner_type, owner_id, created_at);


--
-- Name: idx_provider_connections_credential; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_provider_connections_credential ON public.provider_connections USING btree (credential_id);


--
-- Name: idx_provider_connections_owner; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_provider_connections_owner ON public.provider_connections USING btree (owner_type, owner_id, enabled);


--
-- Name: idx_provider_connections_provider_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_provider_connections_provider_status ON public.provider_connections USING btree (provider_id, status, enabled);


--
-- Name: idx_provider_credential_leases_binding; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_provider_credential_leases_binding ON public.provider_credential_leases USING btree (provider_connection_id, user_id, run_id);


--
-- Name: idx_provider_credential_leases_expiry; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_provider_credential_leases_expiry ON public.provider_credential_leases USING btree (expires_at);


--
-- Name: idx_raw_frames_snapshot; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_raw_frames_snapshot ON public.harness_raw_frames USING btree (workspace_id, snapshot_id, frame_no);


--
-- Name: idx_raw_snapshots_retention; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_raw_snapshots_retention ON public.harness_raw_snapshots USING btree (workspace_id, retain_until) WHERE ((deletion_state)::text = 'retained'::text);


--
-- Name: idx_raw_snapshots_workspace_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_raw_snapshots_workspace_created ON public.harness_raw_snapshots USING btree (workspace_id, created_at DESC);


--
-- Name: idx_role_bindings_role; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_role_bindings_role ON public.grant_preset_bindings USING btree (role_id);


--
-- Name: idx_role_bindings_subject; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_role_bindings_subject ON public.grant_preset_bindings USING btree (subject_type, subject_id);


--
-- Name: idx_run_checkpoints_workspace_state_captured; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_run_checkpoints_workspace_state_captured ON public.run_checkpoints USING btree (workspace_id, state, captured_at DESC);


--
-- Name: idx_scheduled_tasks_creator_principal; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_scheduled_tasks_creator_principal ON public.scheduled_tasks USING btree (agent_principal_id, created_at DESC) WHERE (agent_principal_id IS NOT NULL);


--
-- Name: idx_scheduled_tasks_due; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_scheduled_tasks_due ON public.scheduled_tasks USING btree (next_fire_at) WHERE ((status)::text = 'scheduled'::text);


--
-- Name: idx_scheduled_tasks_user_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_scheduled_tasks_user_status ON public.scheduled_tasks USING btree (user_id, status) WHERE ((status)::text = ANY ((ARRAY['scheduled'::character varying, 'firing'::character varying, 'missed'::character varying])::text[]));


--
-- Name: idx_scheduled_tasks_workspace_created_at; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_scheduled_tasks_workspace_created_at ON public.scheduled_tasks USING btree (workspace_id, created_at DESC);


--
-- Name: idx_scratchpad_notebook_container_active; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_scratchpad_notebook_container_active ON public.scratchpad_notebooks USING btree (container_id, updated_at DESC) WHERE (archived_at IS NULL);


--
-- Name: idx_scratchpad_notebook_expiry; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_scratchpad_notebook_expiry ON public.scratchpad_notebooks USING btree (expires_at) WHERE (archived_at IS NULL);


--
-- Name: idx_session_draft_files_file; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_session_draft_files_file ON public.session_draft_files USING btree (file_id);


--
-- Name: idx_session_follow_up_items_agent_steer; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_session_follow_up_items_agent_steer ON public.session_follow_up_items USING btree (from_session_id) WHERE ((source_kind)::text = 'agent_steer'::text);


--
-- Name: idx_session_follow_up_items_session_active_sequence; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_session_follow_up_items_session_active_sequence ON public.session_follow_up_items USING btree (session_id, queue_sequence) WHERE ((status)::text = ANY ((ARRAY['queued'::character varying, 'paused'::character varying, 'admitted'::character varying])::text[]));


--
-- Name: idx_session_fork_requests_recovery; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_session_fork_requests_recovery ON public.session_fork_requests USING btree (state, updated_at);


--
-- Name: idx_session_participants_principal; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_session_participants_principal ON public.session_participants USING btree (principal_kind, principal_id);


--
-- Name: idx_session_participants_session; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_session_participants_session ON public.session_participants USING btree (session_id, order_index);


--
-- Name: idx_session_plugin_bindings_active; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_session_plugin_bindings_active ON public.session_plugin_bindings USING btree (session_id) WHERE (detached_at IS NULL);


--
-- Name: idx_session_plugin_bindings_binding; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_session_plugin_bindings_binding ON public.session_plugin_bindings USING btree (binding_id);


--
-- Name: idx_sessions_conversation_thread; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_sessions_conversation_thread ON public.sessions USING btree (conversation_thread_id) WHERE (conversation_thread_id IS NOT NULL);


--
-- Name: idx_sessions_provider_connection; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_sessions_provider_connection ON public.sessions USING btree (provider_connection_id);


--
-- Name: idx_sessions_spawned_from_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_sessions_spawned_from_run ON public.sessions USING btree (spawned_from_run_id) WHERE (spawned_from_run_id IS NOT NULL);


--
-- Name: idx_sessions_spawned_from_session; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_sessions_spawned_from_session ON public.sessions USING btree (spawned_from_session_id) WHERE (spawned_from_session_id IS NOT NULL);


--
-- Name: idx_sessions_user_active_no_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_sessions_user_active_no_workspace ON public.sessions USING btree (user_id, archived, created_at DESC) WHERE (workspace_id IS NULL);


--
-- Name: idx_sessions_workspace_user_active; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_sessions_workspace_user_active ON public.sessions USING btree (workspace_id, user_id, archived, created_at DESC);


--
-- Name: idx_sessions_workspace_working_root; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_sessions_workspace_working_root ON public.sessions USING btree (workspace_id, working_root_id) WHERE (working_root_id IS NOT NULL);


--
-- Name: idx_skill_bindings_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_skill_bindings_scope ON public.skill_bindings USING btree (scope_type, scope_id);


--
-- Name: idx_skill_bindings_skill; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_skill_bindings_skill ON public.skill_bindings USING btree (skill_id);


--
-- Name: idx_skill_bindings_subject; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_skill_bindings_subject ON public.skill_bindings USING btree (subject_type, subject_id);


--
-- Name: idx_skills_definition_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_skills_definition_scope ON public.skills USING btree (definition_scope_type, definition_scope_id, name);


--
-- Name: idx_skills_definition_scope_user; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_skills_definition_scope_user ON public.skills USING btree (definition_scope_user_id, name) WHERE (definition_scope_user_id IS NOT NULL);


--
-- Name: idx_stg_live; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_stg_live ON public.session_temporary_grants USING btree (session_id, principal_id, expires_at) WHERE (revoked_at IS NULL);


--
-- Name: idx_stg_session; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_stg_session ON public.session_temporary_grants USING btree (session_id, granted_at DESC);


--
-- Name: idx_task_execution_links_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_task_execution_links_run ON public.task_execution_links USING btree (run_id, task_id) WHERE (retired_at IS NULL);


--
-- Name: idx_task_execution_links_session; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_task_execution_links_session ON public.task_execution_links USING btree (session_id, task_id) WHERE (retired_at IS NULL);


--
-- Name: idx_task_execution_links_task; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_task_execution_links_task ON public.task_execution_links USING btree (task_id, created_at);


--
-- Name: idx_task_items_plan; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_task_items_plan ON public.task_items USING btree (task_plan_id);


--
-- Name: idx_task_items_status; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_task_items_status ON public.task_items USING btree (status);


--
-- Name: idx_task_plans_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_task_plans_run ON public.task_plans USING btree (run_id);


--
-- Name: idx_task_plans_session; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_task_plans_session ON public.task_plans USING btree (session_id);


--
-- Name: idx_team_tasks_board; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_team_tasks_board ON public.team_tasks USING btree (team_root_session_id, created_at, task_no);


--
-- Name: idx_team_tasks_owner; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_team_tasks_owner ON public.team_tasks USING btree (owner_session_id) WHERE (owner_session_id IS NOT NULL);


--
-- Name: idx_terminal_sandboxes_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_terminal_sandboxes_run ON public.terminal_sandboxes USING btree (run_id, status) WHERE (run_id IS NOT NULL);


--
-- Name: idx_terminal_sandboxes_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_terminal_sandboxes_workspace ON public.terminal_sandboxes USING btree (workspace_id, status);


--
-- Name: idx_trigger_deliveries_dead_letter; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_trigger_deliveries_dead_letter ON public.trigger_deliveries USING btree (dead_letter_at DESC) WHERE ((status)::text = 'dead_letter'::text);


--
-- Name: idx_trigger_deliveries_due; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_trigger_deliveries_due ON public.trigger_deliveries USING btree (next_attempt_at, created_at) WHERE ((status)::text = ANY ((ARRAY['pending'::character varying, 'leased'::character varying])::text[]));


--
-- Name: idx_trigger_deliveries_lease; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_trigger_deliveries_lease ON public.trigger_deliveries USING btree (lease_expires_at) WHERE ((status)::text = 'leased'::text);


--
-- Name: idx_trigger_deliveries_subscription; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_trigger_deliveries_subscription ON public.trigger_deliveries USING btree (subscription_id, status);


--
-- Name: idx_trigger_events_correlation; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_trigger_events_correlation ON public.trigger_events USING btree (correlation_id) WHERE (correlation_id IS NOT NULL);


--
-- Name: idx_trigger_events_unfanned; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_trigger_events_unfanned ON public.trigger_events USING btree (recorded_at) WHERE (fanout_at IS NULL);


--
-- Name: idx_trigger_events_workspace_occurred; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_trigger_events_workspace_occurred ON public.trigger_events USING btree (workspace_id, occurred_at DESC);


--
-- Name: idx_trigger_schedule_occurrences_event; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_trigger_schedule_occurrences_event ON public.trigger_schedule_occurrences USING btree (event_id) WHERE (event_id IS NOT NULL);


--
-- Name: idx_trigger_schedule_occurrences_schedule; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_trigger_schedule_occurrences_schedule ON public.trigger_schedule_occurrences USING btree (schedule_id, scheduled_for);


--
-- Name: idx_trigger_subscriptions_match; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_trigger_subscriptions_match ON public.trigger_subscriptions USING btree (workspace_id, event_type, enabled, enabled_since);


--
-- Name: idx_trigger_subscriptions_owner; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_trigger_subscriptions_owner ON public.trigger_subscriptions USING btree (owner_principal_kind, owner_principal_id);


--
-- Name: idx_user_layout_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_user_layout_workspace ON public.user_layout_preferences USING btree (workspace_id) WHERE ((scope_kind)::text = 'workspace'::text);


--
-- Name: idx_user_questions_addressee_pending; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_user_questions_addressee_pending ON public.user_questions USING btree (addressee_user_id, created_at DESC) WHERE (state = 'pending'::text);


--
-- Name: idx_user_questions_session_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_user_questions_session_created ON public.user_questions USING btree (session_id, created_at);


--
-- Name: idx_webhook_endpoints_enabled; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_webhook_endpoints_enabled ON public.webhook_endpoints USING btree (enabled) WHERE enabled;


--
-- Name: idx_webhook_receipts_received; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_webhook_receipts_received ON public.webhook_receipts USING btree (received_at DESC);


--
-- Name: idx_workspace_agents_workspace_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_agents_workspace_id ON public.workspace_agents USING btree (workspace_id);


--
-- Name: idx_workspace_imports_active; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_imports_active ON public.workspace_imports USING btree (workspace_id, status) WHERE ((status)::text = ANY ((ARRAY['queued'::character varying, 'running'::character varying])::text[]));


--
-- Name: idx_workspace_imports_workspace_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_imports_workspace_created ON public.workspace_imports USING btree (workspace_id, created_at DESC);


--
-- Name: idx_workspace_job_history_job_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_job_history_job_created ON public.workspace_job_history USING btree (job_id, created_at);


--
-- Name: idx_workspace_jobs_audit_user_created; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_jobs_audit_user_created ON public.workspace_jobs USING btree (user_id, created_at DESC);


--
-- Name: idx_workspace_jobs_created_at; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_jobs_created_at ON public.workspace_jobs USING btree (created_at);


--
-- Name: idx_workspace_jobs_run_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_jobs_run_id ON public.workspace_jobs USING btree (run_id) WHERE (run_id IS NOT NULL);


--
-- Name: idx_workspace_jobs_session_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_jobs_session_id ON public.workspace_jobs USING btree (session_id) WHERE (session_id IS NOT NULL);


--
-- Name: idx_workspace_jobs_workspace_created_at; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_jobs_workspace_created_at ON public.workspace_jobs USING btree (workspace_id, created_at DESC);


--
-- Name: idx_workspace_lifecycle_operations_workspace_created_at; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_lifecycle_operations_workspace_created_at ON public.workspace_lifecycle_operations USING btree (workspace_id, created_at DESC);


--
-- Name: idx_workspace_member_permission_defaults_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_member_permission_defaults_workspace ON public.workspace_member_permission_defaults USING btree (workspace_id);


--
-- Name: idx_workspace_roots_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_roots_workspace ON public.workspace_roots USING btree (workspace_id) WHERE (deleted_at IS NULL);


--
-- Name: idx_workspace_tasks_board; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_tasks_board ON public.workspace_tasks USING btree (workspace_id, status, task_no);


--
-- Name: idx_workspace_tasks_owner; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspace_tasks_owner ON public.workspace_tasks USING btree (workspace_id, owner_principal_id) WHERE (owner_principal_id IS NOT NULL);


--
-- Name: idx_workspaces_default_working_root; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX idx_workspaces_default_working_root ON public.workspaces USING btree (default_working_root_id) WHERE (default_working_root_id IS NOT NULL);


--
-- Name: ix_mcp_budget_entries_path; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_mcp_budget_entries_path ON public.mcp_budget_entries USING btree (session_path text_pattern_ops);


--
-- Name: ix_mcp_budget_entries_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_mcp_budget_entries_workspace ON public.mcp_budget_entries USING btree (workspace_id, created_at);


--
-- Name: ix_mcp_instance_servers_enabled; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_mcp_instance_servers_enabled ON public.mcp_instance_servers USING btree (enabled) WHERE enabled;


--
-- Name: ix_mcp_packages_id_installed; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_mcp_packages_id_installed ON public.mcp_packages USING btree (package_id, installed_at DESC);


--
-- Name: ix_mcp_workspace_materializations_row; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_mcp_workspace_materializations_row ON public.mcp_workspace_materializations USING btree (workspace_id, row_id);


--
-- Name: ix_memories_agent_active_injection; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_memories_agent_active_injection ON public.memories USING btree (principal_id, pinned DESC, updated_at DESC) WHERE (((owner_kind)::text = 'agent'::text) AND (deleted_at IS NULL) AND ((lifecycle_state)::text = 'active'::text));


--
-- Name: ix_memories_agent_user_active_injection; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_memories_agent_user_active_injection ON public.memories USING btree (principal_id, subject_user_id, pinned DESC, updated_at DESC) WHERE (((owner_kind)::text = 'agent_user'::text) AND (deleted_at IS NULL) AND ((lifecycle_state)::text = 'active'::text));


--
-- Name: ix_memories_user_active; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_memories_user_active ON public.memories USING btree (user_id, pinned DESC, updated_at DESC) WHERE (((owner_kind)::text = 'user'::text) AND (deleted_at IS NULL) AND ((lifecycle_state)::text = 'active'::text));


--
-- Name: ix_memory_refs_memory_id; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_memory_refs_memory_id ON public.memory_refs USING btree (memory_id);


--
-- Name: ix_memory_refs_run; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_memory_refs_run ON public.memory_refs USING btree (run_id, created_at DESC) WHERE (run_id IS NOT NULL);


--
-- Name: ix_memory_refs_session; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_memory_refs_session ON public.memory_refs USING btree (session_id, created_at DESC) WHERE (session_id IS NOT NULL);


--
-- Name: ix_memory_refs_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_memory_refs_workspace ON public.memory_refs USING btree (workspace_id, created_at DESC) WHERE (workspace_id IS NOT NULL);


--
-- Name: ix_policy_rules_scope_lookup; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_policy_rules_scope_lookup ON public.policy_rules USING btree (layer, owner_id);


--
-- Name: ix_proxy_registry_exit_kind; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_proxy_registry_exit_kind ON public.proxy_registry USING btree (exit_kind, enabled);


--
-- Name: ix_tool_faces_scope_lookup; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_tool_faces_scope_lookup ON public.tool_faces USING btree (scope, owner_id);


--
-- Name: ix_tool_settings_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_tool_settings_scope ON public.tool_settings USING btree (layer, scope_id);


--
-- Name: ix_workspace_mcp_disabled_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE INDEX ix_workspace_mcp_disabled_workspace ON public.workspace_mcp_disabled USING btree (workspace_id);


--
-- Name: uq_agent_graph_checkpoint_lineage_probe; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_agent_graph_checkpoint_lineage_probe ON public.agent_graph_checkpoint_lineages USING btree (session_id, probe_id) WHERE (probe_id IS NOT NULL);


--
-- Name: uq_agent_graph_checkpoint_lineage_source_run; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_agent_graph_checkpoint_lineage_source_run ON public.agent_graph_checkpoint_lineages USING btree (session_id, source_run_id) WHERE (source_run_id IS NOT NULL);


--
-- Name: uq_agent_templates_one_active; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_agent_templates_one_active ON public.agent_templates USING btree (scope, COALESCE(scope_id, '00000000-0000-0000-0000-000000000000'::uuid), name) WHERE ((status)::text = 'active'::text);


--
-- Name: uq_agent_templates_scope_name_version; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_agent_templates_scope_name_version ON public.agent_templates USING btree (scope, COALESCE(scope_id, '00000000-0000-0000-0000-000000000000'::uuid), name, version);


--
-- Name: uq_agent_user_data_consents_active_resource; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_agent_user_data_consents_active_resource ON public.agent_user_data_consents USING btree (target_user_id, agent_principal_id, resource_type, resource_id) WHERE (revoked_at IS NULL);


--
-- Name: uq_approval_history_request_sequence; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_approval_history_request_sequence ON public.approval_history USING btree (request_id, sequence);


--
-- Name: uq_calendar_events_occurrence; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_calendar_events_occurrence ON public.calendar_events USING btree (calendar_id, COALESCE(subject_user_id, owner_user_id), occurrence_key);


--
-- Name: uq_calendars_default_owner; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_calendars_default_owner ON public.calendars USING btree (owner_principal_kind, owner_principal_id) WHERE is_default;


--
-- Name: uq_chat_run_history_run_sequence; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_chat_run_history_run_sequence ON public.chat_run_history USING btree (run_id, sequence);


--
-- Name: uq_chat_runs_spawn_event_idempotency; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_chat_runs_spawn_event_idempotency ON public.chat_runs USING btree (user_id, idempotency_key) WHERE ((origin)::text = 'spawn'::text);


--
-- Name: uq_config_instance_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_config_instance_scope ON public.config USING btree (domain, config_key) WHERE ((layer)::text = 'instance'::text);


--
-- Name: uq_config_user_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_config_user_scope ON public.config USING btree (user_id, domain, config_key) WHERE ((layer)::text = 'user'::text);


--
-- Name: uq_config_workspace_default_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_config_workspace_default_scope ON public.config USING btree (domain, config_key) WHERE ((layer)::text = 'workspace-default'::text);


--
-- Name: uq_config_workspace_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_config_workspace_scope ON public.config USING btree (workspace_id, domain, config_key) WHERE ((layer)::text = 'workspace'::text);


--
-- Name: uq_credential_leases_hash; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_credential_leases_hash ON public.credential_leases USING btree (lease_hash);


--
-- Name: uq_decision_guard_profiles_user_principal; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_decision_guard_profiles_user_principal ON public.decision_guard_profiles USING btree (owner_user_id, principal_id);


--
-- Name: uq_grants_agent_default_subject; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_grants_agent_default_subject ON public.grants USING btree (subject_type, subject_id) WHERE ((source)::text = 'agent_default'::text);


--
-- Name: uq_grants_credential_binding_subject; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_grants_credential_binding_subject ON public.grants USING btree (subject_type, subject_id) WHERE ((source)::text = 'credential_binding'::text);


--
-- Name: uq_grants_role_atom; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_grants_role_atom ON public.grants USING btree (subject_type, subject_id, scope_type, scope_id, origin_preset_id, (((permissions -> 0) ->> 'actionClass'::text)), COALESCE(((permissions -> 0) ->> 'resource'::text), '*'::text)) NULLS NOT DISTINCT WHERE ((source)::text = 'assigned'::text);


--
-- Name: uq_human_notifications_audit_recipient; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_human_notifications_audit_recipient ON public.human_notifications USING btree (audit_log_id, recipient_user_id) WHERE (audit_log_id IS NOT NULL);


--
-- Name: uq_mcp_attempts_invocation_stage_request; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_mcp_attempts_invocation_stage_request ON public.mcp_attempts USING btree (invocation_id, stage, request_id) WHERE (request_id IS NOT NULL);


--
-- Name: uq_mcp_dispatch_history_invocation_sequence; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_mcp_dispatch_history_invocation_sequence ON public.mcp_dispatch_history USING btree (invocation_id, sequence);


--
-- Name: uq_mcp_invocations_run_tool_call; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_mcp_invocations_run_tool_call ON public.mcp_invocations USING btree (run_id, tool_call_id) WHERE (run_id IS NOT NULL);


--
-- Name: uq_memories_agent_dedupe; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_memories_agent_dedupe ON public.memories USING btree (principal_id, content_sha256) WHERE (((owner_kind)::text = 'agent'::text) AND (deleted_at IS NULL) AND ((lifecycle_state)::text <> ALL ((ARRAY['invalidated'::character varying, 'superseded'::character varying])::text[])));


--
-- Name: uq_memories_agent_slot; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_memories_agent_slot ON public.memories USING btree (principal_id, slot_key) WHERE (((owner_kind)::text = 'agent'::text) AND (deleted_at IS NULL) AND ((lifecycle_state)::text <> ALL ((ARRAY['invalidated'::character varying, 'superseded'::character varying])::text[])) AND (slot_key IS NOT NULL) AND (conflict_group_id IS NULL));


--
-- Name: uq_memories_agent_user_dedupe; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_memories_agent_user_dedupe ON public.memories USING btree (principal_id, subject_user_id, content_sha256) WHERE (((owner_kind)::text = 'agent_user'::text) AND (deleted_at IS NULL) AND ((lifecycle_state)::text <> ALL ((ARRAY['invalidated'::character varying, 'superseded'::character varying])::text[])));


--
-- Name: uq_memories_agent_user_slot; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_memories_agent_user_slot ON public.memories USING btree (principal_id, subject_user_id, slot_key) WHERE (((owner_kind)::text = 'agent_user'::text) AND (deleted_at IS NULL) AND ((lifecycle_state)::text <> ALL ((ARRAY['invalidated'::character varying, 'superseded'::character varying])::text[])) AND (slot_key IS NOT NULL) AND (conflict_group_id IS NULL));


--
-- Name: uq_memories_user_dedupe; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_memories_user_dedupe ON public.memories USING btree (user_id, content_sha256) WHERE (((owner_kind)::text = 'user'::text) AND (deleted_at IS NULL) AND ((lifecycle_state)::text <> ALL ((ARRAY['invalidated'::character varying, 'superseded'::character varying])::text[])));


--
-- Name: uq_memories_user_slot; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_memories_user_slot ON public.memories USING btree (user_id, slot_key) WHERE (((owner_kind)::text = 'user'::text) AND (deleted_at IS NULL) AND ((lifecycle_state)::text <> ALL ((ARRAY['invalidated'::character varying, 'superseded'::character varying])::text[])) AND (slot_key IS NOT NULL) AND (conflict_group_id IS NULL));


--
-- Name: uq_org_units_single_central; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_org_units_single_central ON public.org_units USING btree (kind) WHERE (kind = 'central'::text);


--
-- Name: uq_policy_rules_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_policy_rules_scope ON public.policy_rules USING btree (layer, COALESCE(owner_id, '-'::character varying), action_class, resource);


--
-- Name: uq_provider_connections_owner_label; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_provider_connections_owner_label ON public.provider_connections USING btree (owner_type, owner_id, lower(btrim((label)::text)));


--
-- Name: uq_provider_connections_owner_provider_label; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_provider_connections_owner_provider_label ON public.provider_connections USING btree (owner_type, owner_id, provider_id, lower(btrim((label)::text)));


--
-- Name: uq_session_branches_request_idempotency; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_session_branches_request_idempotency ON public.session_branches USING btree (session_id, idempotency_key) WHERE (idempotency_key IS NOT NULL);


--
-- Name: uq_session_branches_root; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_session_branches_root ON public.session_branches USING btree (session_id) WHERE (parent_branch_id IS NULL);


--
-- Name: uq_session_follow_up_items_child_run_id; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_session_follow_up_items_child_run_id ON public.session_follow_up_items USING btree (child_run_id) WHERE (child_run_id IS NOT NULL);


--
-- Name: uq_session_participants_order; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_session_participants_order ON public.session_participants USING btree (session_id, order_index);


--
-- Name: uq_session_participants_principal; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_session_participants_principal ON public.session_participants USING btree (session_id, principal_kind, principal_id);


--
-- Name: uq_task_execution_links_active; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_task_execution_links_active ON public.task_execution_links USING btree (task_id, COALESCE(session_id, '00000000-0000-0000-0000-000000000000'::uuid), COALESCE(run_id, '00000000-0000-0000-0000-000000000000'::uuid), COALESCE(agent_principal_id, '00000000-0000-0000-0000-000000000000'::uuid)) WHERE (retired_at IS NULL);


--
-- Name: uq_tool_faces_scope; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_tool_faces_scope ON public.tool_faces USING btree (scope, COALESCE(owner_id, '-'::character varying), tool);


--
-- Name: uq_trigger_subscriptions_advice_owner_kind; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_trigger_subscriptions_advice_owner_kind ON public.trigger_subscriptions USING btree (workspace_id, owner_principal_kind, owner_principal_id, event_type, COALESCE((action_spec ->> 'advisorKind'::text), ''::text)) WHERE (((handler_kind)::text = 'advice'::text) AND ((action_kind)::text = 'advise'::text));


--
-- Name: INDEX uq_trigger_subscriptions_advice_owner_kind; Type: COMMENT; Schema: public; Owner: -
--

COMMENT ON INDEX public.uq_trigger_subscriptions_advice_owner_kind IS 'task-1709: hooks project idempotently to one advice subscription per workspace/owner/kind';


--
-- Name: uq_user_layout_global; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_user_layout_global ON public.user_layout_preferences USING btree (user_id) WHERE ((scope_kind)::text = 'global'::text);


--
-- Name: uq_user_layout_workspace; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_user_layout_workspace ON public.user_layout_preferences USING btree (user_id, workspace_id) WHERE ((scope_kind)::text = 'workspace'::text);


--
-- Name: uq_user_questions_run_pending; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_user_questions_run_pending ON public.user_questions USING btree (run_id) WHERE (state = 'pending'::text);


--
-- Name: uq_users_username; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_users_username ON public.users USING btree (username);


--
-- Name: uq_workspace_job_history_job_sequence; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_workspace_job_history_job_sequence ON public.workspace_job_history USING btree (job_id, sequence);


--
-- Name: uq_workspace_jobs_session_idempotency; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_workspace_jobs_session_idempotency ON public.workspace_jobs USING btree (user_id, session_id, idempotency_key) WHERE ((session_id IS NOT NULL) AND (idempotency_key IS NOT NULL));


--
-- Name: uq_workspace_jobs_workspace_idempotency; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_workspace_jobs_workspace_idempotency ON public.workspace_jobs USING btree (user_id, workspace_id, idempotency_key) WHERE ((session_id IS NULL) AND (idempotency_key IS NOT NULL));


--
-- Name: uq_workspace_lifecycle_operations_active; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_workspace_lifecycle_operations_active ON public.workspace_lifecycle_operations USING btree (workspace_id) WHERE ((status)::text = ANY ((ARRAY['accepted'::character varying, 'running'::character varying])::text[]));


--
-- Name: uq_workspace_lifecycle_operations_idempotency; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_workspace_lifecycle_operations_idempotency ON public.workspace_lifecycle_operations USING btree (user_id, workspace_id, idempotency_key) WHERE (idempotency_key IS NOT NULL);


--
-- Name: uq_workspace_roots_active_lexical; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_workspace_roots_active_lexical ON public.workspace_roots USING btree (workspace_id, lower(replace(host_path, '\'::text, '/'::text))) WHERE (deleted_at IS NULL);


--
-- Name: uq_workspace_roots_active_path; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_workspace_roots_active_path ON public.workspace_roots USING btree (workspace_id, lower(host_path)) WHERE (deleted_at IS NULL);


--
-- Name: uq_workspace_roots_active_position; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_workspace_roots_active_position ON public.workspace_roots USING btree (workspace_id, "position") WHERE (deleted_at IS NULL);


--
-- Name: uq_workspaces_create_idempotency; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX uq_workspaces_create_idempotency ON public.workspaces USING btree (create_idempotency_key) WHERE ((deleted_at IS NULL) AND (create_idempotency_key IS NOT NULL));


--
-- Name: ux_plugins_current; Type: INDEX; Schema: public; Owner: -
--

CREATE UNIQUE INDEX ux_plugins_current ON public.plugins USING btree (id) WHERE is_current;


--
-- Name: agent_principals trg_agent_principals_owner_active; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_agent_principals_owner_active BEFORE INSERT OR UPDATE OF agent_owner_user_id ON public.agent_principals FOR EACH ROW EXECUTE FUNCTION public.xihe_agent_owner_must_be_active_human();


--
-- Name: agent_run_tokens trg_agent_run_tokens_matches_run; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_agent_run_tokens_matches_run BEFORE INSERT OR UPDATE OF session_id, workspace_id, agent_principal_id ON public.agent_run_tokens FOR EACH ROW EXECUTE FUNCTION public.agent_run_tokens_matches_run();


--
-- Name: calendar_events trg_calendar_event_owner_matches_calendar; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_calendar_event_owner_matches_calendar BEFORE INSERT OR UPDATE OF calendar_id, owner_user_id, workspace_id ON public.calendar_events FOR EACH ROW EXECUTE FUNCTION public.xihe_calendar_event_owner_matches_calendar();


--
-- Name: calendars trg_calendars_owner_must_exist; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_calendars_owner_must_exist BEFORE INSERT OR UPDATE OF owner_principal_kind, owner_principal_id ON public.calendars FOR EACH ROW EXECUTE FUNCTION public.xihe_calendars_owner_must_exist();


--
-- Name: chat_runs trg_chat_runs_invalidate_memory_refs; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_chat_runs_invalidate_memory_refs BEFORE DELETE ON public.chat_runs FOR EACH ROW EXECUTE FUNCTION public.xihe_chat_runs_invalidate_memory_refs();


--
-- Name: memory_refs trg_memory_refs_invalidate_memory; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_memory_refs_invalidate_memory BEFORE DELETE ON public.memory_refs FOR EACH ROW EXECUTE FUNCTION public.xihe_memory_refs_invalidate_memory_on_ref_delete();


--
-- Name: org_units trg_org_units_derive_kind; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_org_units_derive_kind BEFORE INSERT OR UPDATE OF parent_id, kind ON public.org_units FOR EACH ROW EXECUTE FUNCTION public.org_units_derive_kind();


--
-- Name: org_units trg_org_units_reject_cycle; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_org_units_reject_cycle BEFORE UPDATE OF parent_id ON public.org_units FOR EACH ROW EXECUTE FUNCTION public.org_units_reject_cycle();


--
-- Name: sessions trg_sessions_invalidate_memory_refs; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_sessions_invalidate_memory_refs BEFORE DELETE ON public.sessions FOR EACH ROW EXECUTE FUNCTION public.xihe_sessions_invalidate_memory_refs();


--
-- Name: trigger_events trg_trigger_events_fact_immutable; Type: TRIGGER; Schema: public; Owner: -
--

CREATE TRIGGER trg_trigger_events_fact_immutable BEFORE UPDATE ON public.trigger_events FOR EACH ROW EXECUTE FUNCTION public.trigger_events_reject_fact_mutation();


--
-- Name: agent_run_tokens agent_run_tokens_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_run_tokens
    ADD CONSTRAINT agent_run_tokens_run_id_fkey FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: announcement_reads announcement_reads_announcement_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.announcement_reads
    ADD CONSTRAINT announcement_reads_announcement_id_fkey FOREIGN KEY (announcement_id) REFERENCES public.announcements(id) ON DELETE CASCADE;


--
-- Name: announcement_reads announcement_reads_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.announcement_reads
    ADD CONSTRAINT announcement_reads_user_id_fkey FOREIGN KEY (user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: announcement_subscriptions announcement_subscriptions_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.announcement_subscriptions
    ADD CONSTRAINT announcement_subscriptions_user_id_fkey FOREIGN KEY (user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: announcements announcements_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.announcements
    ADD CONSTRAINT announcements_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: approval_history approval_history_request_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.approval_history
    ADD CONSTRAINT approval_history_request_id_fkey FOREIGN KEY (request_id) REFERENCES public.approval_requests(request_id) ON DELETE CASCADE;


--
-- Name: calendar_events calendar_events_confirmed_by_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_events
    ADD CONSTRAINT calendar_events_confirmed_by_user_id_fkey FOREIGN KEY (confirmed_by_user_id) REFERENCES public.users(id) ON DELETE SET NULL;


--
-- Name: calendar_events calendar_events_created_by_agent_principal_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_events
    ADD CONSTRAINT calendar_events_created_by_agent_principal_id_fkey FOREIGN KEY (created_by_agent_principal_id) REFERENCES public.agent_principals(id) ON DELETE SET NULL;


--
-- Name: calendar_events calendar_events_created_by_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_events
    ADD CONSTRAINT calendar_events_created_by_user_id_fkey FOREIGN KEY (created_by_user_id) REFERENCES public.users(id) ON DELETE SET NULL;


--
-- Name: calendar_events calendar_events_linked_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_events
    ADD CONSTRAINT calendar_events_linked_run_id_fkey FOREIGN KEY (linked_run_id) REFERENCES public.chat_runs(id) ON DELETE SET NULL;


--
-- Name: calendar_events calendar_events_owner_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_events
    ADD CONSTRAINT calendar_events_owner_user_id_fkey FOREIGN KEY (owner_user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: calendar_events calendar_events_scheduled_task_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_events
    ADD CONSTRAINT calendar_events_scheduled_task_id_fkey FOREIGN KEY (scheduled_task_id) REFERENCES public.scheduled_tasks(id) ON DELETE SET NULL;


--
-- Name: calendar_events calendar_events_subject_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_events
    ADD CONSTRAINT calendar_events_subject_user_id_fkey FOREIGN KEY (subject_user_id) REFERENCES public.users(id) ON DELETE SET NULL;


--
-- Name: calendar_events calendar_events_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_events
    ADD CONSTRAINT calendar_events_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: calendar_reminder_configs calendar_reminder_configs_calendar_event_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_reminder_configs
    ADD CONSTRAINT calendar_reminder_configs_calendar_event_id_fkey FOREIGN KEY (calendar_event_id) REFERENCES public.calendar_events(id) ON DELETE CASCADE;


--
-- Name: calendar_reminder_configs calendar_reminder_configs_scheduled_task_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_reminder_configs
    ADD CONSTRAINT calendar_reminder_configs_scheduled_task_id_fkey FOREIGN KEY (scheduled_task_id) REFERENCES public.scheduled_tasks(id) ON DELETE CASCADE;


--
-- Name: calendar_reminder_configs calendar_reminder_configs_subscription_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_reminder_configs
    ADD CONSTRAINT calendar_reminder_configs_subscription_id_fkey FOREIGN KEY (subscription_id) REFERENCES public.trigger_subscriptions(id) ON DELETE CASCADE;


--
-- Name: calendar_reminder_configs calendar_reminder_configs_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_reminder_configs
    ADD CONSTRAINT calendar_reminder_configs_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: calendars calendars_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendars
    ADD CONSTRAINT calendars_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE SET NULL;


--
-- Name: chat_run_child_joins chat_run_child_joins_child_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_child_joins
    ADD CONSTRAINT chat_run_child_joins_child_run_id_fkey FOREIGN KEY (child_run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: chat_run_child_joins chat_run_child_joins_parent_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_child_joins
    ADD CONSTRAINT chat_run_child_joins_parent_run_id_fkey FOREIGN KEY (parent_run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: chat_run_child_joins chat_run_child_joins_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_child_joins
    ADD CONSTRAINT chat_run_child_joins_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: chat_run_history chat_run_history_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_history
    ADD CONSTRAINT chat_run_history_run_id_fkey FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: chat_run_provider_requests chat_run_provider_requests_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_provider_requests
    ADD CONSTRAINT chat_run_provider_requests_run_id_fkey FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: chat_run_transport_attempts chat_run_transport_attempts_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_transport_attempts
    ADD CONSTRAINT chat_run_transport_attempts_run_id_fkey FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: collab_decisions collab_decisions_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.collab_decisions
    ADD CONSTRAINT collab_decisions_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: credential_events credential_events_credential_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.credential_events
    ADD CONSTRAINT credential_events_credential_id_fkey FOREIGN KEY (credential_id) REFERENCES public.credentials(id) ON DELETE CASCADE;


--
-- Name: credential_leases credential_leases_credential_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.credential_leases
    ADD CONSTRAINT credential_leases_credential_id_fkey FOREIGN KEY (credential_id) REFERENCES public.credentials(id) ON DELETE CASCADE;


--
-- Name: agent_graph_checkpoints fk_agent_graph_checkpoint_lineage; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoints
    ADD CONSTRAINT fk_agent_graph_checkpoint_lineage FOREIGN KEY (lineage_id, thread_id) REFERENCES public.agent_graph_checkpoint_lineages(lineage_id, thread_id) ON DELETE CASCADE;


--
-- Name: agent_graph_checkpoint_lineages fk_agent_graph_checkpoint_lineage_branch; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoint_lineages
    ADD CONSTRAINT fk_agent_graph_checkpoint_lineage_branch FOREIGN KEY (session_id, branch_id) REFERENCES public.session_branches(session_id, id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: agent_graph_checkpoint_lineages fk_agent_graph_checkpoint_lineage_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoint_lineages
    ADD CONSTRAINT fk_agent_graph_checkpoint_lineage_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: agent_graph_checkpoints fk_agent_graph_checkpoint_parent; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoints
    ADD CONSTRAINT fk_agent_graph_checkpoint_parent FOREIGN KEY (thread_id, checkpoint_ns, parent_checkpoint_id) REFERENCES public.agent_graph_checkpoints(thread_id, checkpoint_ns, checkpoint_id) DEFERRABLE INITIALLY DEFERRED;


--
-- Name: agent_graph_checkpoint_writes fk_agent_graph_checkpoint_write_checkpoint; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_graph_checkpoint_writes
    ADD CONSTRAINT fk_agent_graph_checkpoint_write_checkpoint FOREIGN KEY (lineage_id, thread_id, checkpoint_ns, checkpoint_id) REFERENCES public.agent_graph_checkpoints(lineage_id, thread_id, checkpoint_ns, checkpoint_id) ON DELETE CASCADE;


--
-- Name: agent_lineage_invocations fk_agent_lineage_invocation_lineage; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_lineage_invocations
    ADD CONSTRAINT fk_agent_lineage_invocation_lineage FOREIGN KEY (lineage_id) REFERENCES public.agent_graph_checkpoint_lineages(lineage_id) ON DELETE CASCADE;


--
-- Name: agent_lineage_invocations fk_agent_lineage_invocation_mcp; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_lineage_invocations
    ADD CONSTRAINT fk_agent_lineage_invocation_mcp FOREIGN KEY (mcp_invocation_id) REFERENCES public.mcp_invocations(id) ON DELETE SET NULL;


--
-- Name: agent_principals fk_agent_principals_agent_owner; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_principals
    ADD CONSTRAINT fk_agent_principals_agent_owner FOREIGN KEY (agent_owner_user_id) REFERENCES public.users(id) ON DELETE RESTRICT;


--
-- Name: agent_principals fk_agent_principals_created_by_user; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_principals
    ADD CONSTRAINT fk_agent_principals_created_by_user FOREIGN KEY (created_by_user_id) REFERENCES public.users(id) ON DELETE RESTRICT;


--
-- Name: agent_user_data_consents fk_agent_user_data_consents_agent; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_user_data_consents
    ADD CONSTRAINT fk_agent_user_data_consents_agent FOREIGN KEY (agent_principal_id) REFERENCES public.agent_principals(id) ON DELETE CASCADE;


--
-- Name: agent_user_data_consents fk_agent_user_data_consents_target; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.agent_user_data_consents
    ADD CONSTRAINT fk_agent_user_data_consents_target FOREIGN KEY (target_user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: approval_requests fk_approval_requests_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.approval_requests
    ADD CONSTRAINT fk_approval_requests_run FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: approval_requests fk_approval_requests_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.approval_requests
    ADD CONSTRAINT fk_approval_requests_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: approval_requests fk_approval_requests_user; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.approval_requests
    ADD CONSTRAINT fk_approval_requests_user FOREIGN KEY (user_id) REFERENCES public.users(id);


--
-- Name: approval_requests fk_approval_requests_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.approval_requests
    ADD CONSTRAINT fk_approval_requests_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: audit_logs fk_audit_logs_user; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.audit_logs
    ADD CONSTRAINT fk_audit_logs_user FOREIGN KEY (user_id) REFERENCES public.users(id) ON DELETE SET NULL;


--
-- Name: audit_logs fk_audit_logs_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.audit_logs
    ADD CONSTRAINT fk_audit_logs_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE SET NULL;


--
-- Name: calendar_events fk_calendar_events_calendar; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.calendar_events
    ADD CONSTRAINT fk_calendar_events_calendar FOREIGN KEY (calendar_id) REFERENCES public.calendars(id) ON DELETE RESTRICT;


--
-- Name: chat_run_grants fk_chat_run_grants_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_grants
    ADD CONSTRAINT fk_chat_run_grants_run FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: chat_run_grants fk_chat_run_grants_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_grants
    ADD CONSTRAINT fk_chat_run_grants_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: chat_run_guidance fk_chat_run_guidance_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_run_guidance
    ADD CONSTRAINT fk_chat_run_guidance_run FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: chat_runs fk_chat_runs_agent_principal; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_runs
    ADD CONSTRAINT fk_chat_runs_agent_principal FOREIGN KEY (agent_principal_id) REFERENCES public.agent_principals(id) ON DELETE RESTRICT;


--
-- Name: chat_runs fk_chat_runs_continuation_lineage; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_runs
    ADD CONSTRAINT fk_chat_runs_continuation_lineage FOREIGN KEY (continuation_lineage_id, continuation_thread_id) REFERENCES public.agent_graph_checkpoint_lineages(lineage_id, thread_id) ON DELETE CASCADE;


--
-- Name: chat_runs fk_chat_runs_continuation_source; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_runs
    ADD CONSTRAINT fk_chat_runs_continuation_source FOREIGN KEY (session_id, continuation_source_run_id, branch_id) REFERENCES public.chat_runs(session_id, id, branch_id) ON DELETE CASCADE;


--
-- Name: chat_runs fk_chat_runs_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_runs
    ADD CONSTRAINT fk_chat_runs_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: chat_runs fk_chat_runs_session_branch; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_runs
    ADD CONSTRAINT fk_chat_runs_session_branch FOREIGN KEY (session_id, branch_id) REFERENCES public.session_branches(session_id, id) ON DELETE CASCADE;


--
-- Name: chat_runs fk_chat_runs_user; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_runs
    ADD CONSTRAINT fk_chat_runs_user FOREIGN KEY (user_id) REFERENCES public.users(id);


--
-- Name: chat_runs fk_chat_runs_working_root; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_runs
    ADD CONSTRAINT fk_chat_runs_working_root FOREIGN KEY (working_root_id) REFERENCES public.workspace_roots(id);


--
-- Name: chat_runs fk_chat_runs_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.chat_runs
    ADD CONSTRAINT fk_chat_runs_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: config_audit fk_config_audit_config; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.config_audit
    ADD CONSTRAINT fk_config_audit_config FOREIGN KEY (config_id) REFERENCES public.config(id) ON DELETE SET NULL;


--
-- Name: config_layer_bounds fk_config_layer_bounds_key; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.config_layer_bounds
    ADD CONSTRAINT fk_config_layer_bounds_key FOREIGN KEY (config_key) REFERENCES public.config_keys(key) ON DELETE CASCADE;


--
-- Name: config fk_config_user; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.config
    ADD CONSTRAINT fk_config_user FOREIGN KEY (user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: config fk_config_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.config
    ADD CONSTRAINT fk_config_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: context_events fk_context_events_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_events
    ADD CONSTRAINT fk_context_events_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: context_events fk_context_events_session_branch; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_events
    ADD CONSTRAINT fk_context_events_session_branch FOREIGN KEY (session_id, branch_id) REFERENCES public.session_branches(session_id, id) ON DELETE CASCADE;


--
-- Name: context_events fk_context_events_user; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_events
    ADD CONSTRAINT fk_context_events_user FOREIGN KEY (user_id) REFERENCES public.users(id);


--
-- Name: context_events fk_context_events_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_events
    ADD CONSTRAINT fk_context_events_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: context_projections fk_context_projections_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_projections
    ADD CONSTRAINT fk_context_projections_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: context_projections fk_context_projections_session_branch; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_projections
    ADD CONSTRAINT fk_context_projections_session_branch FOREIGN KEY (session_id, branch_id) REFERENCES public.session_branches(session_id, id) ON DELETE CASCADE;


--
-- Name: context_projections fk_context_projections_user; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_projections
    ADD CONSTRAINT fk_context_projections_user FOREIGN KEY (user_id) REFERENCES public.users(id);


--
-- Name: context_projections fk_context_projections_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_projections
    ADD CONSTRAINT fk_context_projections_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: context_source_hashes fk_context_source_hashes_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.context_source_hashes
    ADD CONSTRAINT fk_context_source_hashes_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: conversation_threads fk_conversation_threads_created_by; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.conversation_threads
    ADD CONSTRAINT fk_conversation_threads_created_by FOREIGN KEY (created_by_user_id) REFERENCES public.users(id) ON DELETE RESTRICT;


--
-- Name: decision_guard_profiles fk_decision_guard_profiles_owner; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.decision_guard_profiles
    ADD CONSTRAINT fk_decision_guard_profiles_owner FOREIGN KEY (owner_user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: decision_guard_profiles fk_decision_guard_profiles_principal; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.decision_guard_profiles
    ADD CONSTRAINT fk_decision_guard_profiles_principal FOREIGN KEY (principal_id) REFERENCES public.agent_principals(id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_attachments fk_dsh_v4_attachments_file; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_attachments
    ADD CONSTRAINT fk_dsh_v4_attachments_file FOREIGN KEY (file_id) REFERENCES public.files(id) ON DELETE SET NULL;


--
-- Name: harness_dsh_v4_attachments fk_dsh_v4_attachments_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_attachments
    ADD CONSTRAINT fk_dsh_v4_attachments_session FOREIGN KEY (workspace_id, session_id) REFERENCES public.harness_dsh_v4_sessions(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_attachments fk_dsh_v4_attachments_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_attachments
    ADD CONSTRAINT fk_dsh_v4_attachments_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_session_edges fk_dsh_v4_edges_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_session_edges
    ADD CONSTRAINT fk_dsh_v4_edges_session FOREIGN KEY (workspace_id, session_id) REFERENCES public.harness_dsh_v4_sessions(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_session_edges fk_dsh_v4_edges_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_session_edges
    ADD CONSTRAINT fk_dsh_v4_edges_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_events fk_dsh_v4_events_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_events
    ADD CONSTRAINT fk_dsh_v4_events_session FOREIGN KEY (workspace_id, session_id) REFERENCES public.harness_dsh_v4_sessions(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_events fk_dsh_v4_events_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_events
    ADD CONSTRAINT fk_dsh_v4_events_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_sessions fk_dsh_v4_sessions_source; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_sessions
    ADD CONSTRAINT fk_dsh_v4_sessions_source FOREIGN KEY (workspace_id, source_id) REFERENCES public.harness_sources(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_sessions fk_dsh_v4_sessions_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_sessions
    ADD CONSTRAINT fk_dsh_v4_sessions_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_subagents fk_dsh_v4_subagents_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_subagents
    ADD CONSTRAINT fk_dsh_v4_subagents_session FOREIGN KEY (workspace_id, session_id) REFERENCES public.harness_dsh_v4_sessions(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_subagents fk_dsh_v4_subagents_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_subagents
    ADD CONSTRAINT fk_dsh_v4_subagents_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_tasks fk_dsh_v4_tasks_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_tasks
    ADD CONSTRAINT fk_dsh_v4_tasks_session FOREIGN KEY (workspace_id, session_id) REFERENCES public.harness_dsh_v4_sessions(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_tasks fk_dsh_v4_tasks_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_tasks
    ADD CONSTRAINT fk_dsh_v4_tasks_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_todos fk_dsh_v4_todos_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_todos
    ADD CONSTRAINT fk_dsh_v4_todos_session FOREIGN KEY (workspace_id, session_id) REFERENCES public.harness_dsh_v4_sessions(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_dsh_v4_todos fk_dsh_v4_todos_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_dsh_v4_todos
    ADD CONSTRAINT fk_dsh_v4_todos_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: files fk_files_blob; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.files
    ADD CONSTRAINT fk_files_blob FOREIGN KEY (blob_id) REFERENCES public.blob_objects(id) ON DELETE RESTRICT;


--
-- Name: files fk_files_owner; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.files
    ADD CONSTRAINT fk_files_owner FOREIGN KEY (owner_user_id) REFERENCES public.users(id) ON DELETE RESTRICT;


--
-- Name: files fk_files_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.files
    ADD CONSTRAINT fk_files_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE SET NULL;


--
-- Name: grants fk_grants_scope_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.grants
    ADD CONSTRAINT fk_grants_scope_workspace FOREIGN KEY (scope_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: guard_surface_applications fk_guard_surface_delivery; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.guard_surface_applications
    ADD CONSTRAINT fk_guard_surface_delivery FOREIGN KEY (delivery_id) REFERENCES public.trigger_deliveries(id) ON DELETE CASCADE;


--
-- Name: guard_surface_applications fk_guard_surface_principal; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.guard_surface_applications
    ADD CONSTRAINT fk_guard_surface_principal FOREIGN KEY (guard_principal_id) REFERENCES public.agent_principals(id) ON DELETE CASCADE;


--
-- Name: guard_surface_applications fk_guard_surface_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.guard_surface_applications
    ADD CONSTRAINT fk_guard_surface_run FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: guard_surface_applications fk_guard_surface_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.guard_surface_applications
    ADD CONSTRAINT fk_guard_surface_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: guard_surface_applications fk_guard_surface_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.guard_surface_applications
    ADD CONSTRAINT fk_guard_surface_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_attachment_links fk_harness_attachment_links_event; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_attachment_links
    ADD CONSTRAINT fk_harness_attachment_links_event FOREIGN KEY (workspace_id, harness_event_id) REFERENCES public.harness_events(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_attachment_links fk_harness_attachment_links_file; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_attachment_links
    ADD CONSTRAINT fk_harness_attachment_links_file FOREIGN KEY (file_id) REFERENCES public.files(id) ON DELETE CASCADE;


--
-- Name: harness_attachment_links fk_harness_attachment_links_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_attachment_links
    ADD CONSTRAINT fk_harness_attachment_links_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_event_chunks fk_harness_event_chunks_event; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_event_chunks
    ADD CONSTRAINT fk_harness_event_chunks_event FOREIGN KEY (workspace_id, event_id) REFERENCES public.harness_events(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_event_chunks fk_harness_event_chunks_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_event_chunks
    ADD CONSTRAINT fk_harness_event_chunks_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_events fk_harness_events_raw_file; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_events
    ADD CONSTRAINT fk_harness_events_raw_file FOREIGN KEY (raw_file_id) REFERENCES public.files(id) ON DELETE SET NULL;


--
-- Name: harness_events fk_harness_events_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_events
    ADD CONSTRAINT fk_harness_events_session FOREIGN KEY (workspace_id, session_id) REFERENCES public.harness_sessions(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_events fk_harness_events_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_events
    ADD CONSTRAINT fk_harness_events_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_import_items fk_harness_import_items_import; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_import_items
    ADD CONSTRAINT fk_harness_import_items_import FOREIGN KEY (workspace_id, import_id) REFERENCES public.harness_imports(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_import_items fk_harness_import_items_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_import_items
    ADD CONSTRAINT fk_harness_import_items_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_imports fk_harness_imports_owner; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_imports
    ADD CONSTRAINT fk_harness_imports_owner FOREIGN KEY (owner_user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: harness_imports fk_harness_imports_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_imports
    ADD CONSTRAINT fk_harness_imports_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_sessions fk_harness_sessions_owner; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_sessions
    ADD CONSTRAINT fk_harness_sessions_owner FOREIGN KEY (owner_user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: harness_sessions fk_harness_sessions_source; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_sessions
    ADD CONSTRAINT fk_harness_sessions_source FOREIGN KEY (workspace_id, source_id) REFERENCES public.harness_sources(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_sessions fk_harness_sessions_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_sessions
    ADD CONSTRAINT fk_harness_sessions_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_sources fk_harness_sources_owner; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_sources
    ADD CONSTRAINT fk_harness_sources_owner FOREIGN KEY (owner_user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: harness_sources fk_harness_sources_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_sources
    ADD CONSTRAINT fk_harness_sources_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: human_notifications fk_human_notifications_audit; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.human_notifications
    ADD CONSTRAINT fk_human_notifications_audit FOREIGN KEY (audit_log_id) REFERENCES public.audit_logs(id) ON DELETE CASCADE;


--
-- Name: human_notifications fk_human_notifications_delivery; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.human_notifications
    ADD CONSTRAINT fk_human_notifications_delivery FOREIGN KEY (delivery_id) REFERENCES public.trigger_deliveries(id) ON DELETE CASCADE;


--
-- Name: human_notifications fk_human_notifications_event; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.human_notifications
    ADD CONSTRAINT fk_human_notifications_event FOREIGN KEY (source_event_id) REFERENCES public.trigger_events(id) ON DELETE CASCADE;


--
-- Name: human_notifications fk_human_notifications_recipient; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.human_notifications
    ADD CONSTRAINT fk_human_notifications_recipient FOREIGN KEY (recipient_user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: human_notifications fk_human_notifications_security_actor; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.human_notifications
    ADD CONSTRAINT fk_human_notifications_security_actor FOREIGN KEY (actor_user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: human_notifications fk_human_notifications_security_agent; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.human_notifications
    ADD CONSTRAINT fk_human_notifications_security_agent FOREIGN KEY (agent_principal_id) REFERENCES public.agent_principals(id) ON DELETE SET NULL;


--
-- Name: human_notifications fk_human_notifications_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.human_notifications
    ADD CONSTRAINT fk_human_notifications_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: inbox fk_inbox_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.inbox
    ADD CONSTRAINT fk_inbox_session FOREIGN KEY (to_session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: instance_owner fk_instance_owner_assigned_by; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.instance_owner
    ADD CONSTRAINT fk_instance_owner_assigned_by FOREIGN KEY (assigned_by) REFERENCES public.users(id) ON DELETE SET NULL;


--
-- Name: instance_owner fk_instance_owner_user; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.instance_owner
    ADD CONSTRAINT fk_instance_owner_user FOREIGN KEY (owner_user_id) REFERENCES public.users(id) ON DELETE RESTRICT;


--
-- Name: judge_decisions fk_judge_decisions_participant; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.judge_decisions
    ADD CONSTRAINT fk_judge_decisions_participant FOREIGN KEY (participant_id) REFERENCES public.session_participants(id) ON DELETE RESTRICT;


--
-- Name: judge_decisions fk_judge_decisions_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.judge_decisions
    ADD CONSTRAINT fk_judge_decisions_run FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE SET NULL;


--
-- Name: judge_decisions fk_judge_decisions_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.judge_decisions
    ADD CONSTRAINT fk_judge_decisions_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: mcp_instance_servers fk_mcp_instance_servers_credential; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_instance_servers
    ADD CONSTRAINT fk_mcp_instance_servers_credential FOREIGN KEY (credential_id) REFERENCES public.credentials(id) ON DELETE RESTRICT;


--
-- Name: mcp_instance_servers fk_mcp_instance_servers_package; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_instance_servers
    ADD CONSTRAINT fk_mcp_instance_servers_package FOREIGN KEY (package_id, package_version) REFERENCES public.mcp_packages(package_id, version) ON DELETE RESTRICT;


--
-- Name: mcp_invocations fk_mcp_invocations_approval_request; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_invocations
    ADD CONSTRAINT fk_mcp_invocations_approval_request FOREIGN KEY (approval_request_id) REFERENCES public.approval_requests(request_id) ON DELETE SET NULL;


--
-- Name: mcp_remote_servers fk_mcp_remote_servers_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_remote_servers
    ADD CONSTRAINT fk_mcp_remote_servers_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: mcp_stdio_servers fk_mcp_stdio_servers_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_stdio_servers
    ADD CONSTRAINT fk_mcp_stdio_servers_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: mcp_tool_aliases fk_mcp_tool_aliases_server; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_tool_aliases
    ADD CONSTRAINT fk_mcp_tool_aliases_server FOREIGN KEY (server_id) REFERENCES public.mcp_remote_servers(id) ON DELETE CASCADE;


--
-- Name: mcp_tool_aliases fk_mcp_tool_aliases_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_tool_aliases
    ADD CONSTRAINT fk_mcp_tool_aliases_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: message_attachments fk_message_attachments_file; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.message_attachments
    ADD CONSTRAINT fk_message_attachments_file FOREIGN KEY (file_id) REFERENCES public.files(id) ON DELETE CASCADE;


--
-- Name: message_attachments fk_message_attachments_message; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.message_attachments
    ADD CONSTRAINT fk_message_attachments_message FOREIGN KEY (message_id) REFERENCES public.messages(id) ON DELETE CASCADE;


--
-- Name: messages fk_messages_participant; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.messages
    ADD CONSTRAINT fk_messages_participant FOREIGN KEY (participant_id) REFERENCES public.session_participants(id) ON DELETE SET NULL;


--
-- Name: messages fk_messages_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.messages
    ADD CONSTRAINT fk_messages_run FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE SET NULL;


--
-- Name: messages fk_messages_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.messages
    ADD CONSTRAINT fk_messages_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: messages fk_messages_session_branch; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.messages
    ADD CONSTRAINT fk_messages_session_branch FOREIGN KEY (session_id, branch_id) REFERENCES public.session_branches(session_id, id) ON DELETE CASCADE;


--
-- Name: oauth_credentials fk_oauth_credentials_server; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.oauth_credentials
    ADD CONSTRAINT fk_oauth_credentials_server FOREIGN KEY (server_id) REFERENCES public.mcp_remote_servers(id) ON DELETE CASCADE;


--
-- Name: oauth_credentials fk_oauth_credentials_user; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.oauth_credentials
    ADD CONSTRAINT fk_oauth_credentials_user FOREIGN KEY (user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: oauth_credentials fk_oauth_credentials_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.oauth_credentials
    ADD CONSTRAINT fk_oauth_credentials_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: plugin_bindings fk_plugin_bindings_plugin; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.plugin_bindings
    ADD CONSTRAINT fk_plugin_bindings_plugin FOREIGN KEY (plugin_id, digest) REFERENCES public.plugins(id, digest) ON DELETE RESTRICT;


--
-- Name: plugin_bindings fk_plugin_bindings_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.plugin_bindings
    ADD CONSTRAINT fk_plugin_bindings_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: provider_connection_profiles fk_provider_connection_profiles_connection; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_connection_profiles
    ADD CONSTRAINT fk_provider_connection_profiles_connection FOREIGN KEY (connection_id) REFERENCES public.provider_connections(id) ON DELETE CASCADE;


--
-- Name: provider_connections fk_provider_connections_credential; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_connections
    ADD CONSTRAINT fk_provider_connections_credential FOREIGN KEY (credential_id) REFERENCES public.credentials(id) ON DELETE RESTRICT;


--
-- Name: provider_credential_leases fk_provider_credential_leases_connection; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_credential_leases
    ADD CONSTRAINT fk_provider_credential_leases_connection FOREIGN KEY (provider_connection_id) REFERENCES public.provider_connections(id) ON DELETE CASCADE;


--
-- Name: provider_credential_leases fk_provider_credential_leases_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_credential_leases
    ADD CONSTRAINT fk_provider_credential_leases_run FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: provider_credential_leases fk_provider_credential_leases_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_credential_leases
    ADD CONSTRAINT fk_provider_credential_leases_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: provider_credential_leases fk_provider_credential_leases_user; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_credential_leases
    ADD CONSTRAINT fk_provider_credential_leases_user FOREIGN KEY (user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: provider_credential_leases fk_provider_credential_leases_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_credential_leases
    ADD CONSTRAINT fk_provider_credential_leases_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: proxy_registry fk_proxy_registry_credential; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.proxy_registry
    ADD CONSTRAINT fk_proxy_registry_credential FOREIGN KEY (credential_id) REFERENCES public.credentials(id) ON DELETE RESTRICT;


--
-- Name: proxy_run_freeze fk_proxy_run_freeze_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.proxy_run_freeze
    ADD CONSTRAINT fk_proxy_run_freeze_run FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: proxy_session_selection fk_proxy_session_selection_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.proxy_session_selection
    ADD CONSTRAINT fk_proxy_session_selection_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: proxy_workspace_policy fk_proxy_workspace_policy_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.proxy_workspace_policy
    ADD CONSTRAINT fk_proxy_workspace_policy_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_raw_frames fk_raw_frames_snapshot; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_raw_frames
    ADD CONSTRAINT fk_raw_frames_snapshot FOREIGN KEY (workspace_id, snapshot_id) REFERENCES public.harness_raw_snapshots(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_raw_frames fk_raw_frames_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_raw_frames
    ADD CONSTRAINT fk_raw_frames_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: harness_raw_snapshots fk_raw_snapshots_file; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_raw_snapshots
    ADD CONSTRAINT fk_raw_snapshots_file FOREIGN KEY (storage_file_id) REFERENCES public.files(id) ON DELETE SET NULL;


--
-- Name: harness_raw_snapshots fk_raw_snapshots_owner; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_raw_snapshots
    ADD CONSTRAINT fk_raw_snapshots_owner FOREIGN KEY (owner_user_id) REFERENCES public.users(id) ON DELETE SET NULL;


--
-- Name: harness_raw_snapshots fk_raw_snapshots_source; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_raw_snapshots
    ADD CONSTRAINT fk_raw_snapshots_source FOREIGN KEY (workspace_id, source_id) REFERENCES public.harness_sources(workspace_id, id) ON DELETE CASCADE;


--
-- Name: harness_raw_snapshots fk_raw_snapshots_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.harness_raw_snapshots
    ADD CONSTRAINT fk_raw_snapshots_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: run_checkpoints fk_run_checkpoints_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.run_checkpoints
    ADD CONSTRAINT fk_run_checkpoints_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: session_branches fk_session_branches_anchor_message; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_branches
    ADD CONSTRAINT fk_session_branches_anchor_message FOREIGN KEY (session_id, fork_point_message_id, parent_branch_id, fork_point_run_id) REFERENCES public.messages(session_id, id, branch_id, run_id) ON DELETE RESTRICT;


--
-- Name: session_branches fk_session_branches_anchor_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_branches
    ADD CONSTRAINT fk_session_branches_anchor_run FOREIGN KEY (session_id, fork_point_run_id, parent_branch_id) REFERENCES public.chat_runs(session_id, id, branch_id) ON DELETE RESTRICT;


--
-- Name: session_branches fk_session_branches_parent; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_branches
    ADD CONSTRAINT fk_session_branches_parent FOREIGN KEY (session_id, parent_branch_id) REFERENCES public.session_branches(session_id, id) ON DELETE CASCADE;


--
-- Name: session_branches fk_session_branches_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_branches
    ADD CONSTRAINT fk_session_branches_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE DEFERRABLE INITIALLY DEFERRED;


--
-- Name: session_config_overrides fk_session_config_overrides_key; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_config_overrides
    ADD CONSTRAINT fk_session_config_overrides_key FOREIGN KEY (config_key) REFERENCES public.config_keys(key) ON DELETE CASCADE;


--
-- Name: session_config_overrides fk_session_config_overrides_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_config_overrides
    ADD CONSTRAINT fk_session_config_overrides_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: session_draft_files fk_session_draft_files_file; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_draft_files
    ADD CONSTRAINT fk_session_draft_files_file FOREIGN KEY (file_id) REFERENCES public.files(id) ON DELETE CASCADE;


--
-- Name: session_draft_files fk_session_draft_files_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_draft_files
    ADD CONSTRAINT fk_session_draft_files_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: session_follow_up_items fk_session_follow_up_items_anchor_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_follow_up_items
    ADD CONSTRAINT fk_session_follow_up_items_anchor_run FOREIGN KEY (anchor_run_id) REFERENCES public.chat_runs(id) ON DELETE SET NULL;


--
-- Name: session_follow_up_items fk_session_follow_up_items_child_message; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_follow_up_items
    ADD CONSTRAINT fk_session_follow_up_items_child_message FOREIGN KEY (child_message_id) REFERENCES public.messages(id) ON DELETE SET NULL;


--
-- Name: session_follow_up_items fk_session_follow_up_items_child_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_follow_up_items
    ADD CONSTRAINT fk_session_follow_up_items_child_run FOREIGN KEY (child_run_id) REFERENCES public.chat_runs(id) ON DELETE SET NULL;


--
-- Name: session_follow_up_items fk_session_follow_up_items_pause_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_follow_up_items
    ADD CONSTRAINT fk_session_follow_up_items_pause_run FOREIGN KEY (pause_run_id) REFERENCES public.chat_runs(id) ON DELETE SET NULL;


--
-- Name: session_follow_up_items fk_session_follow_up_items_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_follow_up_items
    ADD CONSTRAINT fk_session_follow_up_items_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: session_grants fk_session_grants_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_grants
    ADD CONSTRAINT fk_session_grants_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: session_participant_cursors fk_session_participant_cursors_participant; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_participant_cursors
    ADD CONSTRAINT fk_session_participant_cursors_participant FOREIGN KEY (participant_id) REFERENCES public.session_participants(id) ON DELETE CASCADE;


--
-- Name: session_participants fk_session_participants_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_participants
    ADD CONSTRAINT fk_session_participants_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: session_plugin_bindings fk_session_plugin_bindings_binding; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_plugin_bindings
    ADD CONSTRAINT fk_session_plugin_bindings_binding FOREIGN KEY (binding_id) REFERENCES public.plugin_bindings(id) ON DELETE CASCADE;


--
-- Name: session_plugin_bindings fk_session_plugin_bindings_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_plugin_bindings
    ADD CONSTRAINT fk_session_plugin_bindings_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: sessions fk_sessions_conversation_thread; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.sessions
    ADD CONSTRAINT fk_sessions_conversation_thread FOREIGN KEY (conversation_thread_id) REFERENCES public.conversation_threads(id) ON DELETE SET NULL;


--
-- Name: sessions fk_sessions_user; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.sessions
    ADD CONSTRAINT fk_sessions_user FOREIGN KEY (user_id) REFERENCES public.users(id);


--
-- Name: sessions fk_sessions_working_root; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.sessions
    ADD CONSTRAINT fk_sessions_working_root FOREIGN KEY (working_root_id) REFERENCES public.workspace_roots(id);


--
-- Name: sessions fk_sessions_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.sessions
    ADD CONSTRAINT fk_sessions_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: session_temporary_grants fk_stg_granted_by; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_temporary_grants
    ADD CONSTRAINT fk_stg_granted_by FOREIGN KEY (granted_by_user_id) REFERENCES public.users(id);


--
-- Name: session_temporary_grants fk_stg_principal; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_temporary_grants
    ADD CONSTRAINT fk_stg_principal FOREIGN KEY (principal_id) REFERENCES public.agent_principals(id) ON DELETE CASCADE;


--
-- Name: session_temporary_grants fk_stg_revoked_by; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_temporary_grants
    ADD CONSTRAINT fk_stg_revoked_by FOREIGN KEY (revoked_by_user_id) REFERENCES public.users(id);


--
-- Name: session_temporary_grants fk_stg_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_temporary_grants
    ADD CONSTRAINT fk_stg_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: session_temporary_grants fk_stg_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_temporary_grants
    ADD CONSTRAINT fk_stg_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: task_items fk_task_items_plan; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.task_items
    ADD CONSTRAINT fk_task_items_plan FOREIGN KEY (task_plan_id) REFERENCES public.task_plans(id) ON DELETE CASCADE;


--
-- Name: task_plans fk_task_plans_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.task_plans
    ADD CONSTRAINT fk_task_plans_run FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: task_plans fk_task_plans_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.task_plans
    ADD CONSTRAINT fk_task_plans_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: tool_settings fk_tool_settings_descriptor; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.tool_settings
    ADD CONSTRAINT fk_tool_settings_descriptor FOREIGN KEY (tool_id) REFERENCES public.tool_descriptors(id) ON DELETE CASCADE;


--
-- Name: trigger_deliveries fk_trigger_deliveries_event; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_deliveries
    ADD CONSTRAINT fk_trigger_deliveries_event FOREIGN KEY (event_id) REFERENCES public.trigger_events(id) ON DELETE CASCADE;


--
-- Name: trigger_deliveries fk_trigger_deliveries_subscription; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_deliveries
    ADD CONSTRAINT fk_trigger_deliveries_subscription FOREIGN KEY (subscription_id) REFERENCES public.trigger_subscriptions(id) ON DELETE RESTRICT;


--
-- Name: trigger_events fk_trigger_events_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_events
    ADD CONSTRAINT fk_trigger_events_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: trigger_schedule_occurrences fk_trigger_schedule_occurrences_event; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_schedule_occurrences
    ADD CONSTRAINT fk_trigger_schedule_occurrences_event FOREIGN KEY (event_id) REFERENCES public.trigger_events(id) ON DELETE SET NULL;


--
-- Name: trigger_schedule_occurrences fk_trigger_schedule_occurrences_schedule; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_schedule_occurrences
    ADD CONSTRAINT fk_trigger_schedule_occurrences_schedule FOREIGN KEY (schedule_id) REFERENCES public.scheduled_tasks(id) ON DELETE CASCADE;


--
-- Name: trigger_subscriptions fk_trigger_subscriptions_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.trigger_subscriptions
    ADD CONSTRAINT fk_trigger_subscriptions_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: user_questions fk_user_questions_addressee; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.user_questions
    ADD CONSTRAINT fk_user_questions_addressee FOREIGN KEY (addressee_user_id) REFERENCES public.users(id);


--
-- Name: user_questions fk_user_questions_asked_by_participant; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.user_questions
    ADD CONSTRAINT fk_user_questions_asked_by_participant FOREIGN KEY (asked_by_participant_id) REFERENCES public.session_participants(id) ON DELETE SET NULL;


--
-- Name: user_questions fk_user_questions_run; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.user_questions
    ADD CONSTRAINT fk_user_questions_run FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: user_questions fk_user_questions_session; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.user_questions
    ADD CONSTRAINT fk_user_questions_session FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: webhook_endpoints fk_webhook_endpoints_created_by; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.webhook_endpoints
    ADD CONSTRAINT fk_webhook_endpoints_created_by FOREIGN KEY (created_by) REFERENCES public.users(id) ON DELETE RESTRICT;


--
-- Name: webhook_endpoints fk_webhook_endpoints_subscription; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.webhook_endpoints
    ADD CONSTRAINT fk_webhook_endpoints_subscription FOREIGN KEY (subscription_id) REFERENCES public.trigger_subscriptions(id) ON DELETE CASCADE;


--
-- Name: webhook_receipts fk_webhook_receipts_endpoint; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.webhook_receipts
    ADD CONSTRAINT fk_webhook_receipts_endpoint FOREIGN KEY (endpoint_id) REFERENCES public.webhook_endpoints(id) ON DELETE CASCADE;


--
-- Name: webhook_receipts fk_webhook_receipts_event; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.webhook_receipts
    ADD CONSTRAINT fk_webhook_receipts_event FOREIGN KEY (event_id) REFERENCES public.trigger_events(id) ON DELETE CASCADE;


--
-- Name: workspace_agents fk_workspace_agents_principal; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_agents
    ADD CONSTRAINT fk_workspace_agents_principal FOREIGN KEY (principal_id) REFERENCES public.agent_principals(id) ON DELETE RESTRICT;


--
-- Name: workspace_agents fk_workspace_agents_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_agents
    ADD CONSTRAINT fk_workspace_agents_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE RESTRICT;


--
-- Name: workspace_execution_specs fk_workspace_execution_specs_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_execution_specs
    ADD CONSTRAINT fk_workspace_execution_specs_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: workspace_mcp_disabled fk_workspace_mcp_disabled_server; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_mcp_disabled
    ADD CONSTRAINT fk_workspace_mcp_disabled_server FOREIGN KEY (server_name) REFERENCES public.mcp_instance_servers(name) ON UPDATE CASCADE ON DELETE CASCADE;


--
-- Name: workspace_mcp_disabled fk_workspace_mcp_disabled_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_mcp_disabled
    ADD CONSTRAINT fk_workspace_mcp_disabled_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: workspace_member_permission_defaults fk_workspace_member_permission_defaults_workspace; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_member_permission_defaults
    ADD CONSTRAINT fk_workspace_member_permission_defaults_workspace FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: workspaces fk_workspaces_default_working_root; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspaces
    ADD CONSTRAINT fk_workspaces_default_working_root FOREIGN KEY (default_working_root_id, id) REFERENCES public.workspace_roots(id, workspace_id);


--
-- Name: inter_session_messages inter_session_messages_from_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.inter_session_messages
    ADD CONSTRAINT inter_session_messages_from_run_id_fkey FOREIGN KEY (from_run_id) REFERENCES public.chat_runs(id) ON DELETE SET NULL;


--
-- Name: inter_session_messages inter_session_messages_from_session_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.inter_session_messages
    ADD CONSTRAINT inter_session_messages_from_session_id_fkey FOREIGN KEY (from_session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: inter_session_messages inter_session_messages_injected_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.inter_session_messages
    ADD CONSTRAINT inter_session_messages_injected_run_id_fkey FOREIGN KEY (injected_run_id) REFERENCES public.chat_runs(id) ON DELETE SET NULL;


--
-- Name: inter_session_messages inter_session_messages_root_session_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.inter_session_messages
    ADD CONSTRAINT inter_session_messages_root_session_id_fkey FOREIGN KEY (root_session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: inter_session_messages inter_session_messages_to_session_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.inter_session_messages
    ADD CONSTRAINT inter_session_messages_to_session_id_fkey FOREIGN KEY (to_session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: inter_session_messages inter_session_messages_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.inter_session_messages
    ADD CONSTRAINT inter_session_messages_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: mcp_attempts mcp_attempts_invocation_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_attempts
    ADD CONSTRAINT mcp_attempts_invocation_id_fkey FOREIGN KEY (invocation_id) REFERENCES public.mcp_invocations(id);


--
-- Name: mcp_dispatch_history mcp_dispatch_history_attempt_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_dispatch_history
    ADD CONSTRAINT mcp_dispatch_history_attempt_id_fkey FOREIGN KEY (attempt_id) REFERENCES public.mcp_attempts(id);


--
-- Name: mcp_dispatch_history mcp_dispatch_history_invocation_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.mcp_dispatch_history
    ADD CONSTRAINT mcp_dispatch_history_invocation_id_fkey FOREIGN KEY (invocation_id) REFERENCES public.mcp_invocations(id);


--
-- Name: memories memories_principal_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memories
    ADD CONSTRAINT memories_principal_id_fkey FOREIGN KEY (principal_id) REFERENCES public.agent_principals(id) ON DELETE CASCADE;


--
-- Name: memories memories_subject_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memories
    ADD CONSTRAINT memories_subject_user_id_fkey FOREIGN KEY (subject_user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: memories memories_supersedes_memory_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memories
    ADD CONSTRAINT memories_supersedes_memory_id_fkey FOREIGN KEY (supersedes_memory_id) REFERENCES public.memories(id) ON DELETE SET NULL;


--
-- Name: memories memories_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memories
    ADD CONSTRAINT memories_user_id_fkey FOREIGN KEY (user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: memory_refs memory_refs_memory_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memory_refs
    ADD CONSTRAINT memory_refs_memory_id_fkey FOREIGN KEY (memory_id) REFERENCES public.memories(id) ON DELETE CASCADE;


--
-- Name: memory_refs memory_refs_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memory_refs
    ADD CONSTRAINT memory_refs_run_id_fkey FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE SET NULL;


--
-- Name: memory_refs memory_refs_session_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memory_refs
    ADD CONSTRAINT memory_refs_session_id_fkey FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE SET NULL;


--
-- Name: memory_refs memory_refs_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.memory_refs
    ADD CONSTRAINT memory_refs_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE SET NULL;


--
-- Name: org_unit_members org_unit_members_org_unit_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.org_unit_members
    ADD CONSTRAINT org_unit_members_org_unit_id_fkey FOREIGN KEY (org_unit_id) REFERENCES public.org_units(id) ON DELETE RESTRICT;


--
-- Name: org_unit_preset_bindings org_unit_role_bindings_granted_by_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.org_unit_preset_bindings
    ADD CONSTRAINT org_unit_role_bindings_granted_by_fkey FOREIGN KEY (granted_by) REFERENCES public.users(id) ON DELETE SET NULL;


--
-- Name: org_unit_preset_bindings org_unit_role_bindings_org_unit_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.org_unit_preset_bindings
    ADD CONSTRAINT org_unit_role_bindings_org_unit_id_fkey FOREIGN KEY (org_unit_id) REFERENCES public.org_units(id) ON DELETE CASCADE;


--
-- Name: org_unit_preset_bindings org_unit_role_bindings_role_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.org_unit_preset_bindings
    ADD CONSTRAINT org_unit_role_bindings_role_id_fkey FOREIGN KEY (role_id) REFERENCES public.grant_presets(id) ON DELETE RESTRICT;


--
-- Name: org_units org_units_parent_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.org_units
    ADD CONSTRAINT org_units_parent_id_fkey FOREIGN KEY (parent_id) REFERENCES public.org_units(id) ON DELETE RESTRICT;


--
-- Name: provider_connection_model_limits provider_connection_model_limits_connection_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.provider_connection_model_limits
    ADD CONSTRAINT provider_connection_model_limits_connection_id_fkey FOREIGN KEY (connection_id) REFERENCES public.provider_connections(id) ON DELETE CASCADE;


--
-- Name: grant_preset_bindings role_bindings_granted_by_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.grant_preset_bindings
    ADD CONSTRAINT role_bindings_granted_by_fkey FOREIGN KEY (granted_by) REFERENCES public.users(id) ON DELETE SET NULL;


--
-- Name: grant_preset_bindings role_bindings_role_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.grant_preset_bindings
    ADD CONSTRAINT role_bindings_role_id_fkey FOREIGN KEY (role_id) REFERENCES public.grant_presets(id) ON DELETE RESTRICT;


--
-- Name: grant_preset_bindings role_bindings_scope_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.grant_preset_bindings
    ADD CONSTRAINT role_bindings_scope_id_fkey FOREIGN KEY (scope_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: grant_preset_atoms role_permissions_role_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.grant_preset_atoms
    ADD CONSTRAINT role_permissions_role_id_fkey FOREIGN KEY (role_id) REFERENCES public.grant_presets(id) ON DELETE CASCADE;


--
-- Name: scheduled_tasks scheduled_tasks_agent_principal_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.scheduled_tasks
    ADD CONSTRAINT scheduled_tasks_agent_principal_id_fkey FOREIGN KEY (agent_principal_id) REFERENCES public.agent_principals(id) ON DELETE SET NULL;


--
-- Name: scheduled_tasks scheduled_tasks_target_session_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.scheduled_tasks
    ADD CONSTRAINT scheduled_tasks_target_session_id_fkey FOREIGN KEY (target_session_id) REFERENCES public.sessions(id) ON DELETE SET NULL;


--
-- Name: scheduled_tasks scheduled_tasks_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.scheduled_tasks
    ADD CONSTRAINT scheduled_tasks_user_id_fkey FOREIGN KEY (user_id) REFERENCES public.users(id);


--
-- Name: scheduled_tasks scheduled_tasks_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.scheduled_tasks
    ADD CONSTRAINT scheduled_tasks_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: scratchpad_notebooks scratchpad_notebooks_container_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.scratchpad_notebooks
    ADD CONSTRAINT scratchpad_notebooks_container_id_fkey FOREIGN KEY (container_id) REFERENCES public.scratchpad_containers(id) ON DELETE CASCADE;


--
-- Name: session_allowed_config session_allowed_config_session_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.session_allowed_config
    ADD CONSTRAINT session_allowed_config_session_id_fkey FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: skill_bindings skill_bindings_created_by_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.skill_bindings
    ADD CONSTRAINT skill_bindings_created_by_user_id_fkey FOREIGN KEY (created_by_user_id) REFERENCES public.users(id) ON DELETE RESTRICT;


--
-- Name: skill_bindings skill_bindings_scope_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.skill_bindings
    ADD CONSTRAINT skill_bindings_scope_id_fkey FOREIGN KEY (scope_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: skill_bindings skill_bindings_skill_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.skill_bindings
    ADD CONSTRAINT skill_bindings_skill_id_fkey FOREIGN KEY (skill_id) REFERENCES public.skills(id) ON DELETE CASCADE;


--
-- Name: skills skills_created_by_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.skills
    ADD CONSTRAINT skills_created_by_user_id_fkey FOREIGN KEY (created_by_user_id) REFERENCES public.users(id) ON DELETE RESTRICT;


--
-- Name: skills skills_definition_scope_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.skills
    ADD CONSTRAINT skills_definition_scope_id_fkey FOREIGN KEY (definition_scope_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: skills skills_definition_scope_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.skills
    ADD CONSTRAINT skills_definition_scope_user_id_fkey FOREIGN KEY (definition_scope_user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: task_execution_links task_execution_links_agent_principal_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.task_execution_links
    ADD CONSTRAINT task_execution_links_agent_principal_id_fkey FOREIGN KEY (agent_principal_id) REFERENCES public.agent_principals(id) ON DELETE SET NULL;


--
-- Name: task_execution_links task_execution_links_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.task_execution_links
    ADD CONSTRAINT task_execution_links_run_id_fkey FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE CASCADE;


--
-- Name: task_execution_links task_execution_links_session_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.task_execution_links
    ADD CONSTRAINT task_execution_links_session_id_fkey FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: task_execution_links task_execution_links_task_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.task_execution_links
    ADD CONSTRAINT task_execution_links_task_id_fkey FOREIGN KEY (task_id) REFERENCES public.workspace_tasks(id) ON DELETE CASCADE;


--
-- Name: task_execution_links task_execution_links_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.task_execution_links
    ADD CONSTRAINT task_execution_links_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: user_layout_preferences user_layout_preferences_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.user_layout_preferences
    ADD CONSTRAINT user_layout_preferences_user_id_fkey FOREIGN KEY (user_id) REFERENCES public.users(id) ON DELETE CASCADE;


--
-- Name: user_layout_preferences user_layout_preferences_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.user_layout_preferences
    ADD CONSTRAINT user_layout_preferences_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: workspace_imports workspace_imports_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_imports
    ADD CONSTRAINT workspace_imports_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: workspace_job_history workspace_job_history_job_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_job_history
    ADD CONSTRAINT workspace_job_history_job_id_fkey FOREIGN KEY (job_id) REFERENCES public.workspace_jobs(id) ON DELETE CASCADE;


--
-- Name: workspace_jobs workspace_jobs_run_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_jobs
    ADD CONSTRAINT workspace_jobs_run_id_fkey FOREIGN KEY (run_id) REFERENCES public.chat_runs(id) ON DELETE SET NULL;


--
-- Name: workspace_jobs workspace_jobs_session_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_jobs
    ADD CONSTRAINT workspace_jobs_session_id_fkey FOREIGN KEY (session_id) REFERENCES public.sessions(id) ON DELETE CASCADE;


--
-- Name: workspace_jobs workspace_jobs_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_jobs
    ADD CONSTRAINT workspace_jobs_user_id_fkey FOREIGN KEY (user_id) REFERENCES public.users(id);


--
-- Name: workspace_jobs workspace_jobs_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_jobs
    ADD CONSTRAINT workspace_jobs_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: workspace_lifecycle_operations workspace_lifecycle_operations_user_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_lifecycle_operations
    ADD CONSTRAINT workspace_lifecycle_operations_user_id_fkey FOREIGN KEY (user_id) REFERENCES public.users(id);


--
-- Name: workspace_lifecycle_operations workspace_lifecycle_operations_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_lifecycle_operations
    ADD CONSTRAINT workspace_lifecycle_operations_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: workspace_roots workspace_roots_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_roots
    ADD CONSTRAINT workspace_roots_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE RESTRICT;


--
-- Name: workspace_tasks workspace_tasks_workspace_id_fkey; Type: FK CONSTRAINT; Schema: public; Owner: -
--

ALTER TABLE ONLY public.workspace_tasks
    ADD CONSTRAINT workspace_tasks_workspace_id_fkey FOREIGN KEY (workspace_id) REFERENCES public.workspaces(id) ON DELETE CASCADE;


--
-- Name: document_chunks; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.document_chunks ENABLE ROW LEVEL SECURITY;

--
-- Name: document_chunks document_chunks_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY document_chunks_workspace_isolation ON public.document_chunks USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_attachment_links; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_attachment_links ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_attachment_links harness_attachment_links_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_attachment_links_workspace_isolation ON public.harness_attachment_links USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_dsh_v4_attachments; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_dsh_v4_attachments ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_dsh_v4_attachments harness_dsh_v4_attachments_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_dsh_v4_attachments_workspace_isolation ON public.harness_dsh_v4_attachments USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_dsh_v4_events; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_dsh_v4_events ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_dsh_v4_events harness_dsh_v4_events_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_dsh_v4_events_workspace_isolation ON public.harness_dsh_v4_events USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_dsh_v4_session_edges; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_dsh_v4_session_edges ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_dsh_v4_session_edges harness_dsh_v4_session_edges_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_dsh_v4_session_edges_workspace_isolation ON public.harness_dsh_v4_session_edges USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_dsh_v4_sessions; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_dsh_v4_sessions ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_dsh_v4_sessions harness_dsh_v4_sessions_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_dsh_v4_sessions_workspace_isolation ON public.harness_dsh_v4_sessions USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_dsh_v4_subagents; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_dsh_v4_subagents ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_dsh_v4_subagents harness_dsh_v4_subagents_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_dsh_v4_subagents_workspace_isolation ON public.harness_dsh_v4_subagents USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_dsh_v4_tasks; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_dsh_v4_tasks ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_dsh_v4_tasks harness_dsh_v4_tasks_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_dsh_v4_tasks_workspace_isolation ON public.harness_dsh_v4_tasks USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_dsh_v4_todos; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_dsh_v4_todos ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_dsh_v4_todos harness_dsh_v4_todos_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_dsh_v4_todos_workspace_isolation ON public.harness_dsh_v4_todos USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_event_chunks; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_event_chunks ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_event_chunks harness_event_chunks_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_event_chunks_workspace_isolation ON public.harness_event_chunks USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_events; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_events ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_events harness_events_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_events_workspace_isolation ON public.harness_events USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_import_items; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_import_items ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_import_items harness_import_items_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_import_items_workspace_isolation ON public.harness_import_items USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_imports; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_imports ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_imports harness_imports_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_imports_workspace_isolation ON public.harness_imports USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_raw_frames; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_raw_frames ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_raw_frames harness_raw_frames_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_raw_frames_workspace_isolation ON public.harness_raw_frames USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_raw_snapshots; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_raw_snapshots ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_raw_snapshots harness_raw_snapshots_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_raw_snapshots_workspace_isolation ON public.harness_raw_snapshots USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_sessions; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_sessions ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_sessions harness_sessions_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_sessions_workspace_isolation ON public.harness_sessions USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: harness_sources; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.harness_sources ENABLE ROW LEVEL SECURITY;

--
-- Name: harness_sources harness_sources_workspace_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY harness_sources_workspace_isolation ON public.harness_sources USING ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid)) WITH CHECK ((workspace_id = (NULLIF(current_setting('app.workspace_id'::text, true), ''::text))::uuid));


--
-- Name: scratchpad_containers; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.scratchpad_containers ENABLE ROW LEVEL SECURITY;

--
-- Name: scratchpad_containers scratchpad_containers_principal_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY scratchpad_containers_principal_isolation ON public.scratchpad_containers USING (((((owner_principal_type)::text = current_setting('app.principal_type'::text, true)) AND (owner_principal_id = (NULLIF(current_setting('app.principal_id'::text, true), ''::text))::uuid)) OR (current_setting('app.scratchpad_admin_read'::text, true) = 'on'::text) OR (current_setting('app.scratchpad_maintenance'::text, true) = 'on'::text))) WITH CHECK ((((owner_principal_type)::text = current_setting('app.principal_type'::text, true)) AND (owner_principal_id = (NULLIF(current_setting('app.principal_id'::text, true), ''::text))::uuid)));


--
-- Name: scratchpad_notebooks; Type: ROW SECURITY; Schema: public; Owner: -
--

ALTER TABLE public.scratchpad_notebooks ENABLE ROW LEVEL SECURITY;

--
-- Name: scratchpad_notebooks scratchpad_notebooks_principal_isolation; Type: POLICY; Schema: public; Owner: -
--

CREATE POLICY scratchpad_notebooks_principal_isolation ON public.scratchpad_notebooks USING ((EXISTS ( SELECT 1
   FROM public.scratchpad_containers container
  WHERE ((container.id = scratchpad_notebooks.container_id) AND ((((container.owner_principal_type)::text = current_setting('app.principal_type'::text, true)) AND (container.owner_principal_id = (NULLIF(current_setting('app.principal_id'::text, true), ''::text))::uuid)) OR (current_setting('app.scratchpad_admin_read'::text, true) = 'on'::text) OR (current_setting('app.scratchpad_maintenance'::text, true) = 'on'::text)))))) WITH CHECK ((EXISTS ( SELECT 1
   FROM public.scratchpad_containers container
  WHERE ((container.id = scratchpad_notebooks.container_id) AND ((container.owner_principal_type)::text = current_setting('app.principal_type'::text, true)) AND (container.owner_principal_id = (NULLIF(current_setting('app.principal_id'::text, true), ''::text))::uuid)))));


--
-- PostgreSQL database dump complete
--


