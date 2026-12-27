//! SHA-1 over a file that arrives a buffer at a time.
//!
//! A revision's extended attributes declare `Digests.SHA1` over the *plaintext*, block after block, and the value is
//! only known once the last block has gone past: `xattr::content_digest` takes the whole file, which is exactly what an
//! upload that streams its blocks does not have. The hasher is held here, named by a handle, the way `blake3_stream`
//! holds its own: nothing hands out the state, and a handle that was closed is refused rather than silently starting a
//! new hash.

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock};

use sha1::{Digest, Sha1};

static HASHERS: OnceLock<Mutex<HashMap<u64, Sha1>>> = OnceLock::new();
static NEXT_HANDLE: OnceLock<Mutex<u64>> = OnceLock::new();

fn hashers() -> &'static Mutex<HashMap<u64, Sha1>> {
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
    guard.insert(handle, Sha1::new());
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

/// The digest so far, as the lower-case hex the XAttr declares.
///
/// It does not consume the handle — a caller that finishes and then closes is the normal shape — and asking twice
/// answers the same thing, which is what lets a failed upload finish the handle it abandons.
pub fn finish_hex(handle: u64) -> Option<String> {
    let guard = match hashers().lock() {
        Ok(guard) => guard,
        Err(poisoned) => poisoned.into_inner(),
    };
    guard.get(&handle).map(|hasher| {
        let mut hasher = hasher.clone();
        hex::encode(hasher.finalize())
    })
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
    fn a_streamed_sha1_matches_the_whole_buffer_one() {
        let data: Vec<u8> = (0..70_000u32).map(|index| (index % 251) as u8).collect();

        let handle = create();
        for chunk in data.chunks(4096) {
            assert!(update(handle, chunk));
        }
        let streamed = finish_hex(handle).expect("a handle that was just used");
        assert!(close(handle));

        assert_eq!(streamed, crate::proton::xattr::content_digest(&data));
    }

    #[test]
    fn finishing_twice_answers_the_same_value() {
        let handle = create();
        assert!(update(handle, b"one buffer"));
        let once = finish_hex(handle);
        let twice = finish_hex(handle);
        assert!(close(handle));

        assert_eq!(once, twice);
        assert!(once.is_some());
    }

    #[test]
    fn a_closed_handle_is_refused_rather_than_restarted() {
        let handle = create();
        assert!(close(handle));

        assert!(!update(handle, b"late bytes"));
        assert_eq!(None, finish_hex(handle));
    }
}
