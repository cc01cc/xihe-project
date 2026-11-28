-- task-1528: the Session creator is a member of its roster and its OWNER.
--
-- sessions.user_id already records the creator, but the roster used to hold agents only. The
-- conversation now starts with one HUMAN OWNER row (role=OWNER, order_index=1 so it sorts first),
-- written by SessionParticipantService#ensureOwnerParticipant inside the creation transaction.
--
-- OWNER is a session-scoped role, distinct from the workspace OWNER role (V92 already keeps the
-- two authorization planes apart). It is always HUMAN, unique per Session, and never removed or
-- downgraded -- the service refuses both, this migration makes the data shape agree.
--
-- Additive: no backfill. XH is pre-release (D-215); existing dev sessions without an OWNER row are
-- discarded/rebuilt, not migrated.

ALTER TABLE session_participants DROP CONSTRAINT ck_session_participants_role;

ALTER TABLE session_participants
    ADD CONSTRAINT ck_session_participants_role
        CHECK (role IN ('OWNER', 'PRIMARY', 'MEMBER', 'GUARD'));

-- The OWNER is a human: an agent can never own the conversation.
ALTER TABLE session_participants
    ADD CONSTRAINT ck_session_participants_owner_kind
        CHECK (role <> 'OWNER' OR principal_kind = 'HUMAN');

-- Exactly one OWNER per Session (mirrors uq_session_participants_primary for PRIMARY).
CREATE UNIQUE INDEX uq_session_participants_owner
    ON session_participants (session_id) WHERE role = 'OWNER';

COMMENT ON CONSTRAINT ck_session_participants_owner_kind ON session_participants IS
    'The session OWNER is always HUMAN (task-1528)';