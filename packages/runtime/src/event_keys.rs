//! Single event-key entry for the Runtime module.
//!
//! Only real event names belong here. Channel envelope message types
//! (`hello` / `welcome` / `request` / `response` / `ack` / `error`) stay in
//! `channel_proto.rs`; they are transport framing, not event keys, and declaring
//! them here would make the root gate read `error` as a Runtime-owned event that
//! collides with the chat `error` event.

/// One declared event key with its ownership and surface kind.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct EventKey {
    pub key: &'static str,
    pub owner: &'static str,
    pub kind: &'static str,
}

pub const fn event_key(key: &'static str, owner: &'static str, kind: &'static str) -> EventKey {
    EventKey { key, owner, kind }
}

/// App-level liveness event on the Runtime⇄CP channel. CP declares the same key for
/// its own SSE surfaces; both are platform-owned, so the root gate sees no conflict.
pub const HEARTBEAT: EventKey = event_key("heartbeat", "platform", "channel_event");

/// Runtime cannot reconstruct the event stream; consumers must re-read the full list.
pub const SNAPSHOT_REQUIRED: EventKey =
    event_key("snapshot_required", "workspace", "workspace_event");

/// A workspace file changed; CP relays this kind on the Workspace SSE surface.
pub const FILE_CHANGED: EventKey = event_key("file_changed", "workspace", "workspace_event");

pub const EVENT_KEYS: &[EventKey] = &[HEARTBEAT, SNAPSHOT_REQUIRED, FILE_CHANGED];
