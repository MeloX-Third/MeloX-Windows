//! MeloX Windows x64 SMTC interface. No global hooks, messages into other
//! windows, paths/URLs, audio access, JNA callbacks, or networking.
#[cfg(any(test, windows))]
mod mailbox;

#[cfg(windows)]
mod win;

#[cfg(windows)]
pub use win::*;
