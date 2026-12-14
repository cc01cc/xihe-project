//! Per-root capture paths: store-first (self + Flatten) and the store mirror
//! that follows a git-path capture (self + `Opaque`/`Reject`).

pub(crate) use super::*;
mod impl_a;
mod impl_b;
mod impl_c;
