//! Operating-system entropy.
//!
//! `rand` 0.10 models every generator as fallible (`TryRng`), because a system RNG call can fail.
//! None of our callers can act on that: a vault key, content key, nonce or SRP secret drawn from a
//! buffer the OS could not fill is a silent catastrophe, and the platforms we ship to offer no
//! recovery path. So the failure is turned into a panic right here, which is exactly what `rand`
//! 0.8's `OsRng` did when it filled via the infallible `RngCore` methods, and every random draw in
//! the crate goes through this one function so no caller can accidentally ignore the error and
//! carry on with the zeroed buffer.
//!
//! Both release and debug profiles use `panic = "abort"`, so the process stops instead of
//! unwinding with a half-filled key.

use rand::rand_core::UnwrapErr;
use rand::rngs::SysRng;
use rand::TryRng;

/// The OS generator in the infallible shape `rand_core`-based APIs ask for.
///
/// A library that takes a `CryptoRng` (rPGP's packet encryption does) cannot accept a fallible generator, because
/// `CryptoRng` is by definition infallible. [`UnwrapErr`] is that adapter: it panics exactly where
/// [`fill_os_random`] does, for the same reason.
pub fn os_rng() -> UnwrapErr<SysRng> {
    UnwrapErr(SysRng)
}

/// Fills `dest` with entropy from the operating system, or aborts the process if it cannot.
pub fn fill_os_random(dest: &mut [u8]) {
    rand::rngs::SysRng
        .try_fill_bytes(dest)
        .expect("the operating system random number generator failed");
}

#[cfg(test)]
mod tests {
    use super::fill_os_random;

    #[test]
    fn fills_the_whole_buffer_and_does_not_repeat_itself() {
        let mut first = [0u8; 64];
        let mut second = [0u8; 64];
        fill_os_random(&mut first);
        fill_os_random(&mut second);
        assert_ne!(first, [0u8; 64]);
        assert_ne!(first, second);

        let mut empty: [u8; 0] = [];
        fill_os_random(&mut empty);
    }
}
