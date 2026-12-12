use std::sync::atomic::{AtomicUsize, Ordering};
use std::sync::{Mutex, PoisonError};

use super::RuntimeError;

static INJECTED: Mutex<Option<RuntimeError>> = Mutex::new(None);
static TAKEN: AtomicUsize = AtomicUsize::new(0);

/// Clears the slot when the test ends, so leakage is bounded to a single test.
pub(crate) struct Injection;

impl Drop for Injection {
    fn drop(&mut self) {
        *INJECTED.lock().unwrap_or_else(PoisonError::into_inner) = None;
    }
}

pub(crate) fn inject(error: RuntimeError) -> Injection {
    *INJECTED.lock().unwrap_or_else(PoisonError::into_inner) = Some(error);
    Injection
}

/// Consumes the injected error; `None` afterwards, so at most one caller can be affected.
pub(crate) fn take() -> Option<RuntimeError> {
    let injected = INJECTED
        .lock()
        .unwrap_or_else(PoisonError::into_inner)
        .take();
    if injected.is_some() {
        TAKEN.fetch_add(1, Ordering::SeqCst);
    }
    injected
}

/// How many injections actually fired. A test asserting "the original error survived" must also
/// assert this is exactly 1 -- an un-fired seam would otherwise read as green: "did not reach it"
/// and "reached it and it worked" look identical.
pub(crate) fn take_count() -> usize {
    TAKEN.load(Ordering::SeqCst)
}
