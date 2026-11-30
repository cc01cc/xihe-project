-- V214 (task-1651 / 1648 Q3): collaboration announcements, per-user channel subscriptions and
-- read receipts.
--
-- Announcements are a durable content object. They are deliberately NOT written into `inbox`:
-- inbox rows are derived session-terminal pointers with a fixed `(to_session_id,type,ref)` shape.
--
-- The four channels are a closed vocabulary. Visibility and notification intent are independent:
-- an instance-visible announcement may still choose `notify='none'`, and a subscriber may choose
-- `digest` or `none` without losing the ability to browse. `system` is reserved for internal
-- service publishers; the HTTP controller refuses every human attempt.
--
-- No permission atom is introduced here: the repository's current card scope does not include
-- the permission catalog/seeding files, so publish authority reuses the existing workspace-content
-- write atom (`WRITE_WORKSPACE_CONTENT`) for broadcast/incident and the instance-content write atom
-- (`WRITE_INSTANCE_CONTENT`) for instance-visible rows. A dedicated `ANNOUNCEMENT_PUBLISH` atom is
-- an explicit follow-up for the Lead; see the card's implementation record.

CREATE TABLE announcements (
    id            uuid         PRIMARY KEY,
    workspace_id  uuid         REFERENCES workspaces (id) ON DELETE CASCADE,
    channel       varchar(16)  NOT NULL
        CHECK (channel IN ('broadcast', 'discussion', 'system', 'incident')),
    title         varchar(200) NOT NULL CHECK (length(trim(title)) > 0),
    body          text         NOT NULL CHECK (length(trim(body)) > 0),
    visibility    varchar(16)  NOT NULL
        CHECK (visibility IN ('private', 'workspace', 'instance')),
    notify_mode   varchar(16)  NOT NULL
        CHECK (notify_mode IN ('none', 'digest', 'immediate')),
    author_id     uuid         NOT NULL,
    author_type   varchar(16)  NOT NULL CHECK (author_type IN ('human', 'agent')),
    mentions      jsonb        NOT NULL DEFAULT '[]'::jsonb
        CHECK (jsonb_typeof(mentions) = 'array'),
    refs          jsonb        NOT NULL DEFAULT '[]'::jsonb
        CHECK (jsonb_typeof(refs) = 'array'),
    created_at    timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT ck_announcements_workspace_scope
        CHECK (visibility = 'instance' OR workspace_id IS NOT NULL)
);

CREATE INDEX idx_announcements_feed ON announcements (created_at DESC, id DESC);
CREATE INDEX idx_announcements_workspace ON announcements (workspace_id, created_at DESC)
    WHERE workspace_id IS NOT NULL;
CREATE INDEX idx_announcements_mentions ON announcements USING gin (mentions);
CREATE INDEX idx_announcements_refs ON announcements USING gin (refs);

COMMENT ON TABLE announcements IS
    'task-1651 collaboration announcements: durable content, not an inbox row';
COMMENT ON COLUMN announcements.visibility IS
    'private = author + mentions; workspace = user binding on workspace_id; instance = all authenticated subjects';
COMMENT ON COLUMN announcements.notify_mode IS
    'author intent only; an immediate hint additionally requires a reader subscription of all/mentions';

CREATE TABLE announcement_subscriptions (
    user_id      uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    channel      varchar(16) NOT NULL
        CHECK (channel IN ('broadcast', 'discussion', 'system', 'incident')),
    subscription varchar(16) NOT NULL
        CHECK (subscription IN ('all', 'mentions', 'digest', 'none')),
    updated_at   timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, channel)
);

COMMENT ON TABLE announcement_subscriptions IS
    'task-1651: browsing is governed by visibility, never by this table; this table only gates immediate hints';

CREATE TABLE announcement_reads (
    announcement_id uuid        NOT NULL REFERENCES announcements (id) ON DELETE CASCADE,
    user_id         uuid        NOT NULL REFERENCES users (id) ON DELETE CASCADE,
    read_at         timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (announcement_id, user_id)
);

CREATE INDEX idx_announcement_reads_user ON announcement_reads (user_id, read_at DESC);
