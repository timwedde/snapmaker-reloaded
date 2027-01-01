use super::*;
use crate::machine::HOLD_PERCENT;

const RENEW: Duration = Duration::from_millis(32);

pub(super) struct Continuous {
    fingers: [Option<u64>; 6],
    last: Instant,
    remote: bool,
    remote_percent: Option<u16>,
    remote_seen: Instant,
    #[cfg(feature = "machine")]
    updates: mpsc::Sender<(Instant, u8, u16, u16)>,
}

fn button(axis: usize, sign: f32) -> usize {
    2 * axis + usize::from(sign < 0.)
}

impl Continuous {
    fn mask(&self) -> u8 {
        self.fingers.iter().enumerate().fold(
            0,
            |mask, (i, id)| {
                if id.is_some() { mask | (1 << i) } else { mask }
            },
        )
    }

    #[cfg(not(feature = "machine"))]
    fn direction(&self) -> [f32; 3] {
        std::array::from_fn(|i| {
            if self.fingers[2 * i].is_some() {
                1.
            } else if self.fingers[2 * i + 1].is_some() {
                -1.
            } else {
                0.
            }
        })
    }
}

impl State {
    pub fn jog_configurable(&self) -> bool {
        !self.status.busy
            && self.jogs.is_empty()
            && self.continuous.is_none()
            && self.hold.is_none()
    }

    pub(super) fn continuous_button(&self, axis: usize, sign: f32) -> (bool, bool) {
        let i = button(axis, sign);
        let pressed = |idx: usize| {
            self.continuous
                .as_ref()
                .is_some_and(|c| c.fingers[idx].is_some())
        };
        (self.jog_ready() && !pressed(i ^ 1), pressed(i))
    }

    pub fn jog_contact(&mut self, axis: usize, sign: f32, id: u64, down: bool, tx: &mut Tx) {
        let i = button(axis, sign);
        if down {
            if !self.hold_mode || self.continuous_button(axis, sign) != (true, false) {
                return;
            }
            if self.continuous.is_none() {
                #[cfg(feature = "machine")]
                let (updates, rx) = mpsc::channel();
                #[cfg(feature = "machine")]
                self.send(Command::HoldJog(rx));
                #[cfg(not(feature = "machine"))]
                {
                    self.status.busy = true;
                }
                if !self.status.busy {
                    return;
                }
                self.continuous = Some(Continuous {
                    fingers: [None; 6],
                    last: Instant::now(),
                    remote: false,
                    remote_percent: None,
                    remote_seen: Instant::now(),
                    #[cfg(feature = "machine")]
                    updates,
                });
            }
        }
        let Some(c) = &mut self.continuous else {
            return;
        };
        if !down && c.fingers[i] != Some(id) {
            return;
        }
        c.fingers[i] = down.then_some(id);
        if c.mask() == 0 {
            self.release_continuous();
        } else {
            self.renew_jog(tx, true);
        }
        tx.instant();
    }

    pub(super) fn remote_hold_jog(
        &mut self,
        mask: u8,
        percent: u16,
        tx: &mut Tx,
    ) -> Result<(), &'static str> {
        if mask > 0b111111
            || (mask & 0b000011) == 0b000011
            || (mask & 0b001100) == 0b001100
            || (mask & 0b110000) == 0b110000
        {
            return Err("Invalid jog direction");
        }
        if mask == 0 {
            if self.continuous.as_ref().is_some_and(|c| c.remote) {
                self.release_continuous();
                tx.instant();
            }
            return Ok(());
        }
        if !HOLD_PERCENT.contains(&u32::from(percent)) {
            return Err("Invalid jog speed");
        }
        let fingers: [Option<u64>; 6] =
            std::array::from_fn(|i| ((mask & (1 << i)) != 0).then_some(u64::MAX - 1));
        if let Some(c) = &mut self.continuous {
            if !c.remote {
                return Err("Local jog in progress");
            }
            let changed = c.fingers != fingers || c.remote_percent != Some(percent);
            c.fingers = fingers;
            c.remote_percent = Some(percent);
            c.remote_seen = Instant::now();
            self.renew_jog(tx, changed);
            self.idle_input();
            return Ok(());
        }
        if !self.controls_ready() || self.status.phase != Phase::Idle || !self.jog_ready_for(true) {
            return Err("Jog unavailable");
        }
        #[cfg(feature = "machine")]
        let (updates, rx) = mpsc::channel();
        #[cfg(feature = "machine")]
        self.send(Command::HoldJog(rx));
        #[cfg(not(feature = "machine"))]
        {
            self.status.busy = true;
        }
        if !self.status.busy {
            return Err("Jog unavailable");
        }
        let now = Instant::now();
        self.continuous = Some(Continuous {
            fingers,
            last: now,
            remote: true,
            remote_percent: Some(percent),
            remote_seen: now,
            #[cfg(feature = "machine")]
            updates,
        });
        self.renew_jog(tx, true);
        self.idle_input();
        Ok(())
    }

    pub(super) fn release_continuous(&mut self) {
        // Dropping the sole sender is a stop, even during UART preflight.
        if self.continuous.take().is_some() {
            #[cfg(not(feature = "machine"))]
            {
                self.status.busy = false;
            }
        }
    }

    pub(super) fn renew_jog(&mut self, tx: &mut Tx, changed: bool) -> bool {
        let Some(remote) = self.continuous.as_ref().map(|c| c.remote) else {
            return false;
        };
        if !self.status.busy || !self.jog_ready_for(remote) {
            self.release_continuous();
            return true;
        }
        let c = self.continuous.as_mut().unwrap();
        if c.remote && c.remote_seen.elapsed() >= Duration::from_millis(160) {
            self.release_continuous();
            return true;
        }
        let elapsed = c.last.elapsed();
        if elapsed >= Duration::from_millis(100) {
            self.release_continuous();
            return true;
        }
        if !changed && elapsed < RENEW {
            tx.wake_after(RENEW - elapsed);
            return false;
        }
        let mask = c.mask();
        let pct = c
            .remote_percent
            .map(u32::from)
            .unwrap_or(HOLD_PERCENT[self.hold_speed]);
        let xy_feed = if mask & 0b001111 != 0 {
            (u32::from(self.jog_speed[0]) * 60 * pct / 100) as u16
        } else {
            0
        };
        let z_feed = if mask & 0b110000 != 0 {
            (u32::from(self.jog_speed[1]) * 60 * pct / 100) as u16
        } else {
            0
        };
        c.last = Instant::now();
        tx.wake_after(RENEW);
        #[cfg(feature = "machine")]
        {
            if c.updates.send((c.last, mask, xy_feed, z_feed)).is_err() {
                self.release_continuous();
                return true;
            }
            changed
        }
        #[cfg(not(feature = "machine"))]
        {
            let dir = c.direction();
            let dt = elapsed.as_secs_f32();
            let speeds = [
                f32::from(xy_feed) / 60.,
                f32::from(xy_feed) / 60.,
                f32::from(z_feed) / 60.,
            ];
            if let Some(xyz) = &mut self.status.xyz {
                const LIMITS: [(f32, f32); 3] = [(-31.6, 375.4), (-2.6, 404.4), (0., 420.)];
                let target = std::array::from_fn(|i| xyz[i] + dir[i] * speeds[i] * dt);
                if target
                    .iter()
                    .zip(LIMITS)
                    .any(|(v, (min, max))| !(min..=max).contains(v))
                {
                    self.release_continuous();
                } else {
                    *xyz = target;
                }
            }
            true
        }
    }
}

#[cfg(all(test, not(feature = "machine")))]
#[test]
fn continuous_contacts_release_independently_and_cannot_restart_after_cancel() {
    use rune::{Env, Runtime, TouchPhase::*};
    let mut s = State::new();
    s.page = 2;
    let mut rt = Runtime::new(s, view::view, (1280., 800.), Env::new(true, 1.));
    rt.poll = Some(State::poll);
    rt.frame(0.);
    let mut time = 0.;
    let mut touch = |rt: &mut Runtime<State>, id, phase, x, y| {
        time += 0.01;
        rt.touch(id, phase, x, y, time);
        rt.frame(0.01);
    };
    touch(&mut rt, 0, Started, 310., 625.);
    touch(&mut rt, 0, Ended, 310., 625.);
    assert!(rt.state.hold_mode);
    touch(&mut rt, 1, Started, 892., 397.);
    assert!(!rt.state.status.busy);
    touch(&mut rt, 1, Ended, 892., 397.);
    rt.update(|s, t| {
        s.status.xyz = Some([100.; 3]);
        t.instant();
    });
    rt.frame(0.);
    touch(&mut rt, 2, Started, 892., 397.);
    touch(&mut rt, 3, Started, 1090., 263.);
    assert_eq!(
        rt.state.continuous.as_ref().unwrap().direction(),
        [1., 0., 1.]
    );
    rt.state.continuous.as_mut().unwrap().last -= Duration::from_millis(40);
    rt.frame(0.04);
    let [x, y, z] = rt.state.status.xyz.unwrap();
    assert!(x > 100. && z > 100. && y == 100.);
    touch(&mut rt, 2, Ended, 892., 397.);
    assert_eq!(
        rt.state.continuous.as_ref().unwrap().direction(),
        [0., 0., 1.]
    );
    touch(&mut rt, 3, Moved, 900., 610.);
    assert!(!rt.state.status.busy);
    touch(&mut rt, 3, Moved, 1090., 263.);
    assert!(rt.state.continuous.is_none());
    touch(&mut rt, 3, Ended, 1090., 263.);
    touch(&mut rt, 4, Started, 892., 397.);
    touch(&mut rt, 4, Cancelled, 892., 397.);
    assert!(!rt.state.status.busy);
    touch(&mut rt, 5, Started, 892., 397.);
    rt.state.continuous.as_mut().unwrap().last -= Duration::from_millis(120);
    rt.frame(0.12);
    assert!(!rt.state.status.busy);
}
