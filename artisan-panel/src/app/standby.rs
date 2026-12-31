use super::*;

impl State {
    pub fn cancel_standby(&mut self) {
        self.auto_standby = false;
        self.standby_deadline = None;
        self.standby_seconds = None;
    }

    pub(super) fn poll_standby(&mut self, tx: &mut Tx) -> bool {
        use Phase::*;
        let st = &self.status;
        if matches!(st.phase, Standby | Waking) {
            self.restore_light = true;
        }
        let active = matches!(
            st.phase,
            Starting | Heating | Printing | Pausing | Paused | Resuming
        );
        // Apply once on entry, so pause/resume never undoes a per-print override.
        if active && !self.print_active {
            self.auto_standby = self.standby_default;
        }
        self.print_active = active;
        if !active {
            self.print_options = false;
        }
        if !self.print_options {
            self.standby_preview = None;
        }
        if !self.auto_standby {
            if st.phase != Complete || !st.busy {
                self.standby_seconds = None;
            }
            return false;
        }
        if !st.connected
            || st.read_only
            || st.error.is_some()
            || self.error.is_some()
            || !(active || st.phase == Complete)
        {
            self.cancel_standby();
            return true;
        }
        if st.phase != Complete || !st.cool_and_idle || st.busy {
            self.standby_deadline = None;
            return self.standby_seconds.take().is_some();
        }
        let now = Instant::now();
        let deadline = self
            .standby_deadline
            .get_or_insert(now + Duration::from_secs(self.standby_delay));
        let remaining = deadline.saturating_duration_since(now);
        if remaining.is_zero() {
            if tx.input_waiting() {
                tx.wake_after(Duration::ZERO);
                return false;
            }
            self.cancel_standby();
            self.send(Command::EnterStandby);
            if self.status.busy {
                self.standby_seconds = Some(0);
            }
            return true;
        }
        let seconds = remaining.as_millis().div_ceil(1000).max(1) as u64;
        tx.wake_after(remaining.saturating_sub(Duration::from_secs(seconds - 1)));
        self.standby_seconds.replace(seconds) != Some(seconds)
    }
}

#[cfg(all(test, not(feature = "machine")))]
mod tests {
    use super::*;
    use rune::{Env, Runtime, TouchPhase};

    #[test]
    fn standby_requires_continuous_cooldown_and_cancellation_wins() {
        let mut s = State::new();
        s.standby_default = true;
        s.standby_delay = 120;
        s.status.phase = Phase::Heating;
        let mut rt = Runtime::new(s, view::view, (1280., 800.), Env::new(true, 1.));
        rt.poll = Some(State::poll);
        rt.frame(0.);
        assert!(rt.state.auto_standby);
        rt.state.cancel_standby();
        rt.state.status.phase = Phase::Printing;
        rt.frame(0.016);
        assert!(!rt.state.auto_standby);
        rt.state.status.phase = Phase::Stopped;
        rt.frame(0.016);
        rt.state.status.phase = Phase::Heating;
        rt.frame(0.016);
        assert!(rt.state.auto_standby);
        rt.state.status.phase = Phase::Complete;
        rt.frame(0.016);
        assert!(rt.state.standby_deadline.is_none());
        rt.state.status.cool_and_idle = true;
        rt.frame(0.016);
        assert_eq!(rt.state.standby_seconds, Some(120));
        rt.state.standby_deadline = Some(Instant::now());
        rt.state.status.cool_and_idle = false;
        rt.frame(0.016);
        assert_eq!(rt.state.status.phase, Phase::Complete);
        assert!(rt.state.standby_deadline.is_none());
        rt.state.status.cool_and_idle = true;
        rt.frame(0.016);
        rt.state.standby_deadline = Some(Instant::now());
        rt.touch(1, TouchPhase::Started, 620., 690., 0.1);
        rt.frame(0.016);
        assert!(!rt.state.auto_standby);
        rt.touch(1, TouchPhase::Ended, 620., 690., 0.2);
        rt.frame(0.016);
        assert!(!rt.state.auto_standby);
        assert_eq!(rt.state.status.phase, Phase::Complete);
        for phase in [Phase::Stopped, Phase::Failed, Phase::Stopping] {
            rt.state.auto_standby = true;
            rt.state.status.phase = phase;
            rt.frame(0.016);
            assert!(!rt.state.auto_standby);
        }
    }
}
