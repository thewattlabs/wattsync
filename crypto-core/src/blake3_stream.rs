//! BLAKE3 over a file that arrives a buffer at a time.
//!
//! The one-shot `blake3_hex` in `filen` needs the whole input, which is exactly what a streamed copy does not have. A
//! hasher is therefore held here, named by a handle, the way `proton` holds a keyring: nothing hands out the state, and a
//! handle that was closed is refused rather than silently starting a new hash.

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

use blake3::Hasher;

static HASHERS: OnceLock<Mutex<HashMap<u64, Hasher>>> = OnceLock::new();
static NEXT_HANDLE: OnceLock<Mutex<u64>> = OnceLock::new();

fn hashers() -> &'static Mutex<HashMap<u64, Hasher>> {
    HASHERS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn next_handle() -> u64 {
    let counter = NEXT_HANDLE.get_or_init(|| Mutex::new(1));
    let mut guard = match counter.lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    let handle = *guard;
    *guard = guard.saturating_add(1);
    handle
}

/// Starts a hash and returns its handle. `0` is never a handle.
pub fn create() -> u64 {
    let handle = next_handle();
    let mut guard = match hashers().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard.insert(handle, Hasher::new());
    handle
}

/// Feeds one buffer in. `false` means the handle is not one this module issued, or was already closed.
pub fn update(handle: u64, data: &[u8]) -> bool {
    let mut guard = match hashers().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    match guard.get_mut(&handle) {
        Some(hasher) => {
            hasher.update(data);
            true
        }
        None => false,
    }
}

/// The digest so far, in the lower-case hex every other digest in the app uses.
///
/// It does not consume the handle: a caller that finishes and then closes is the normal shape, and a caller that asks
/// twice gets the same answer.
pub fn finish_hex(handle: u64) -> Option<String> {
    let guard = match hashers().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard
        .get(&handle)
        .map(|hasher| hasher.finalize().to_hex().to_string())
}

/// Drops a hasher. Returns whether there was one to drop.
pub fn close(handle: u64) -> bool {
    let mut guard = match hashers().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard.remove(&handle).is_some()
}

/// How many hashers are open, which is what a leak test asserts against.
pub fn open_handles() -> usize {
    let guard = match hashers().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard.len()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_streamed_hash_matches_the_one_shot_hash() {
        let data: Vec<u8> = (0..70_000u32).map(|index| (index % 251) as u8).collect();

        let handle = create();
        for chunk in data.chunks(4096) {
            assert!(update(handle, chunk));
        }
        let streamed = finish_hex(handle).expect("a handle that was just used");
        assert!(close(handle));

        assert_eq!(streamed, blake3::hash(&data).to_hex().to_string());
    }

    #[test]
    fn a_closed_handle_is_refused_rather_than_restarted() {
        let handle = create();
        assert!(close(handle));

        assert!(!update(handle, b"late bytes"));
        assert_eq!(None, finish_hex(handle));
    }

    #[test]
    fn handles_are_not_reused() {
        let first = create();
        let second = create();
        assert_ne!(first, second);
        assert!(close(first));
        assert!(close(second));
    }

    #[test]
    fn finishing_does_not_consume_the_handle() {
        let handle = create();
        assert!(update(handle, b"abc"));
        let first = finish_hex(handle);
        let second = finish_hex(handle);
        assert_eq!(first, second);
        assert!(close(handle));
    }
}
