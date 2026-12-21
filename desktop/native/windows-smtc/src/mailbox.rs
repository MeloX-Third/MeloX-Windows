use std::collections::VecDeque;

pub(crate) const PLAY: i32 = 1;
pub(crate) const PAUSE: i32 = 2;
pub(crate) const NEXT: i32 = 4;
pub(crate) const PREVIOUS: i32 = 8;
pub(crate) const SEEK_POSITION: i32 = 16;
pub(crate) const BUTTONS: i32 = PLAY | PAUSE | NEXT | PREVIOUS | SEEK_POSITION;
pub(crate) const MAX_TIMELINE_US: i64 = i64::MAX / 10;
const CAPACITY: usize = 16;

#[derive(Default)]
pub(crate) struct Mailbox {
    revision: i64,
    enabled: i32,
    lease: u64,
    duration_us: i64,
    pending: VecDeque<(i64, i32, i64)>,
}

impl Mailbox {
    pub(crate) fn arm(&mut self, revision: i64, lease: u64, enabled: i32, duration_us: i64) {
        self.pending.clear();
        self.revision = revision;
        self.enabled = enabled & BUTTONS;
        self.lease = lease;
        self.duration_us = duration_us;
    }

    pub(crate) fn push(&mut self, lease: u64, button: i32) {
        if self.revision > 0
            && self.lease == lease
            && matches!(button, PLAY | PAUSE | NEXT | PREVIOUS)
            && self.enabled & button != 0
            && self.pending.len() < CAPACITY
        {
            self.pending.push_back((self.revision, button, 0));
        }
    }

    pub(crate) fn push_seek(&mut self, lease: u64, ticks: i64) {
        if self.lease == lease && self.allows_timeline(self.revision, self.duration_us)
            && ticks >= 0 && ticks <= self.duration_us * 10 && self.pending.len() < CAPACITY
        {
            self.pending.push_back((self.revision, SEEK_POSITION, ticks / 10));
        }
    }

    pub(crate) fn allows_timeline(&self, revision: i64, duration_us: i64) -> bool {
        revision > 0 && self.revision == revision && self.enabled & SEEK_POSITION != 0
            && self.duration_us == duration_us && (1..=MAX_TIMELINE_US).contains(&duration_us)
    }

    pub(crate) fn pop(&mut self) -> Option<(i64, i32, i64)> {
        self.pending.pop_front()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn disabled_unknown_and_composite_buttons_are_discarded() {
        let mut queue = Mailbox::default();
        queue.push(1, PLAY);
        assert_eq!(queue.pop(), None);
        queue.arm(3, 1, PLAY | NEXT, 0);
        for button in [PLAY | NEXT, PAUSE, PREVIOUS, 99, PLAY] {
            queue.push(1, button);
        }
        assert_eq!(queue.pop(), Some((3, PLAY, 0)));
        assert_eq!(queue.pop(), None);
    }

    #[test]
    fn publication_revokes_queued_events_and_tags_new_revision() {
        let mut queue = Mailbox::default();
        queue.arm(23, 1, PAUSE, 0);
        queue.push(1, PAUSE);
        queue.arm(24, 2, NEXT, 0);
        queue.push(1, NEXT); // retired WinRT handler arrived after the new one
        queue.push(2, NEXT);
        assert_eq!(queue.pop(), Some((24, NEXT, 0)));
        queue.arm(0, 0, 0, 0);
        queue.push(1, NEXT);
        assert_eq!(queue.pop(), None);
    }

    #[test]
    fn older_subscription_is_rejected_even_for_the_same_occurrence() {
        let mut queue = Mailbox::default();
        queue.arm(1, 1, NEXT, 0);
        queue.arm(1, 2, NEXT, 0);
        queue.push(1, NEXT);
        assert_eq!(queue.pop(), None);
        queue.push(2, NEXT);
        assert_eq!(queue.pop(), Some((1, NEXT, 0)));
    }

    #[test]
    fn seek_is_bounded_to_the_active_lease_in_native_ticks() {
        let mut queue = Mailbox::default();
        queue.arm(9, 1, SEEK_POSITION | PLAY, 100);
        queue.push(1, SEEK_POSITION);
        for t in [-1, 1001, i64::MAX] { queue.push_seek(1, t); }
        queue.push_seek(0, 623);
        queue.push_seek(1, 623);
        assert_eq!(queue.pop(), Some((9, SEEK_POSITION, 62)));
        assert_eq!(queue.pop(), None);
        assert!(!queue.allows_timeline(8, 100));
        assert!(!queue.allows_timeline(9, 101));
        assert!(queue.allows_timeline(9, 100));
        queue.push_seek(1, 0);
        queue.arm(10, 2, SEEK_POSITION, 10);
        queue.push_seek(1, 1);
        queue.push_seek(2, 100);
        assert_eq!(queue.pop(), Some((10, SEEK_POSITION, 10)));
        assert_eq!(queue.pop(), None);
        queue.arm(0, 0, 0, 0);
        queue.push_seek(2, 0);
        assert_eq!(queue.pop(), None);
    }

    #[test]
    fn bounded_burst_is_never_a_backlog() {
        let mut queue = Mailbox::default();
        queue.arm(1, 1, NEXT, 0);
        for _ in 0..10_000 {
            queue.push(1, NEXT);
        }
        assert_eq!((0..100).filter_map(|_| queue.pop()).count(), CAPACITY);
    }
}
