use std::collections::VecDeque;

pub(crate) const PLAY: i32 = 1;
pub(crate) const PAUSE: i32 = 2;
pub(crate) const NEXT: i32 = 4;
pub(crate) const PREVIOUS: i32 = 8;
pub(crate) const BUTTONS: i32 = PLAY | PAUSE | NEXT | PREVIOUS;
const CAPACITY: usize = 16;

#[derive(Default)]
pub(crate) struct Mailbox {
    revision: i64,
    enabled: i32,
    lease: u64,
    pending: VecDeque<(i64, i32)>,
}

impl Mailbox {
    pub(crate) fn arm(&mut self, revision: i64, lease: u64, enabled: i32) {
        self.pending.clear();
        self.revision = revision;
        self.enabled = enabled & BUTTONS;
        self.lease = lease;
    }

    pub(crate) fn push(&mut self, lease: u64, button: i32) {
        if self.revision > 0
            && self.lease == lease
            && matches!(button, PLAY | PAUSE | NEXT | PREVIOUS)
            && self.enabled & button != 0
            && self.pending.len() < CAPACITY
        {
            self.pending.push_back((self.revision, button));
        }
    }

    pub(crate) fn pop(&mut self) -> Option<(i64, i32)> {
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
        queue.arm(3, 1, PLAY | NEXT);
        for button in [PLAY | NEXT, PAUSE, PREVIOUS, 99, PLAY] {
            queue.push(1, button);
        }
        assert_eq!(queue.pop(), Some((3, PLAY)));
        assert_eq!(queue.pop(), None);
    }

    #[test]
    fn publication_revokes_queued_events_and_tags_new_revision() {
        let mut queue = Mailbox::default();
        queue.arm(23, 1, PAUSE);
        queue.push(1, PAUSE);
        queue.arm(24, 2, NEXT);
        queue.push(1, NEXT); // retired WinRT handler arrived after the new one
        queue.push(2, NEXT);
        assert_eq!(queue.pop(), Some((24, NEXT)));
        queue.arm(0, 0, 0);
        queue.push(1, NEXT);
        assert_eq!(queue.pop(), None);
    }

    #[test]
    fn older_subscription_is_rejected_even_for_the_same_occurrence() {
        let mut queue = Mailbox::default();
        queue.arm(1, 1, NEXT);
        queue.arm(1, 2, NEXT);
        queue.push(1, NEXT);
        assert_eq!(queue.pop(), None);
        queue.push(2, NEXT);
        assert_eq!(queue.pop(), Some((1, NEXT)));
    }

    #[test]
    fn bounded_burst_is_never_a_backlog() {
        let mut queue = Mailbox::default();
        queue.arm(1, 1, NEXT);
        for _ in 0..10_000 {
            queue.push(1, NEXT);
        }
        assert_eq!((0..100).filter_map(|_| queue.pop()).count(), CAPACITY);
    }
}
