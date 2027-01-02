use super::*;
use crate::{
    app::Selector,
    camera::{BRIGHTNESS, EXPOSURE, FLICKER, RESOLUTIONS, ROTATIONS, WHITE_BALANCE},
    machine::{HOLD_PERCENT, JOG_SPEEDS, JOG_STEPS},
    settings::{IDLE_MINUTES, STANDBY_DELAYS},
};

pub(super) const POSITION_W: f32 = 420.;
pub(super) const JOG_W: f32 = FULL_W - POSITION_W - 14.;
pub(super) const MODE_H: f32 = 84.;

pub(super) fn selector(s: &State, t: Theme, kind: Selector) -> El {
    use Selector::*;
    let large = matches!(kind, JogMode | StepSize | HoldSpeed);
    let (key, count, width, gap, selected) = match kind {
        JogMode => (
            "jog-mode",
            2,
            (POSITION_W - 12.) / 2.,
            12.,
            Some(usize::from(s.hold_mode)),
        ),
        StepSize | HoldSpeed => {
            let (key, count, index) = if kind == StepSize {
                ("step-size", JOG_STEPS.len(), s.step)
            } else {
                ("hold-speed", HOLD_PERCENT.len(), s.hold_speed)
            };
            let width = (JOG_W + 12.) / count as f32 - 12.;
            (key, count, width, 12., Some(index))
        }
        IdleTimeout => (
            "idle-timeout",
            IDLE_MINUTES.len(),
            78.,
            8.,
            IDLE_MINUTES.iter().position(|&v| v == s.idle_minutes),
        ),
        StandbyDelay => (
            "standby-delay",
            STANDBY_DELAYS.len(),
            78.,
            8.,
            STANDBY_DELAYS.iter().position(|&v| v == s.standby_delay),
        ),
        Theme => ("appearance", 2, 118., 8., Some(usize::from(s.dark))),
        SoundMode => ("sound-mode", 3, 100., 8., Some(s.sound_mode.index())),
        SoundVolume => (
            "sound-volume",
            6,
            52.,
            8.,
            Some(usize::from(s.sound_volume / 20)),
        ),
        Jog(group) => (
            if group == 0 { "xy-speed" } else { "z-speed" },
            JOG_SPEEDS[group].len(),
            444. / JOG_SPEEDS[group].len() as f32 - 6.,
            6.,
            JOG_SPEEDS[group]
                .iter()
                .position(|&v| v == s.jog_speed[group]),
        ),
        Light => (
            "enclosure-light",
            6,
            52.,
            8.,
            s.pending_light
                .or(s.status.brightness)
                .map(|v| usize::from(v / 20)),
        ),
        CamRotate => (
            "cam-rotate",
            ROTATIONS.len(),
            80.,
            8.,
            Some(usize::from(s.camera.config.rotate)),
        ),
        CamRes => (
            "cam-res",
            RESOLUTIONS.len(),
            105.,
            8.,
            Some(usize::from(s.camera.config.resolution)),
        ),
        CamFlicker => (
            "cam-flicker",
            FLICKER.len(),
            105.,
            8.,
            Some(usize::from(s.camera.config.flicker)),
        ),
        CamBright => (
            "cam-bright",
            BRIGHTNESS.len(),
            85.,
            6.,
            Some(usize::from(s.camera.config.brightness)),
        ),
        CamExp => (
            "cam-exp",
            EXPOSURE.len(),
            85.,
            6.,
            Some(usize::from(s.camera.config.exposure)),
        ),
        CamWb => (
            "cam-wb",
            WHITE_BALANCE.len(),
            85.,
            6.,
            Some(usize::from(s.camera.config.white_balance)),
        ),
    };
    let enabled = match kind {
        JogMode | HoldSpeed => s.jog_configurable(),
        Light => s.status.ready() && s.status.has_light,
        _ => true,
    };
    let active = match s.selector_preview {
        Some((source, i)) if source == kind => Some(i),
        _ => selected,
    };
    let stepped = matches!(kind, Light | SoundVolume);
    let first = if stepped { 68. } else { width };
    let show_enabled = kind != Light || enabled || s.pending_light.is_some();
    let mut track = row().key(key).gap(gap);
    for i in 0..count {
        let style = if stepped && i > 0 && active.is_some_and(|end| i <= end) {
            KeyStyle::Orange
        } else if active == Some(i) {
            KeyStyle::Pressed
        } else {
            KeyStyle::Normal
        };
        let title = match kind {
            JogMode => ["Step", "Hold"][i].to_owned(),
            StepSize => format!("{} mm", JOG_STEPS[i]),
            HoldSpeed => format!("{}%", HOLD_PERCENT[i]),
            IdleTimeout if i == 0 => "Off".to_owned(),
            IdleTimeout => IDLE_MINUTES[i].to_string(),
            StandbyDelay => match STANDBY_DELAYS[i] {
                n if n < 60 => format!("{n} s"),
                n => format!("{} min", n / 60),
            },
            Theme => ["Bright", "Dark"][i].to_owned(),
            SoundMode => ["Off", "Alerts", "All"][i].to_owned(),
            Jog(group) => JOG_SPEEDS[group][i].to_string(),
            Light | SoundVolume if i == 0 => "Off".to_owned(),
            Light | SoundVolume => String::new(),
            CamRotate => format!("{}°", ROTATIONS[i]),
            CamRes => RESOLUTIONS[i].2.to_owned(),
            CamFlicker => FLICKER[i].to_owned(),
            CamBright => {
                let v = BRIGHTNESS[i];
                if v > 0 { format!("+{v}") } else { v.to_string() }
            }
            CamExp => EXPOSURE[i].1.to_owned(),
            CamWb => WHITE_BALANCE[i].1.to_owned(),
        };
        let face = if title.is_empty() {
            el()
        } else {
            let (_, _, _, ink, _) = style.colors(t, show_enabled);
            row()
                .center()
                .child(label(title, if large { 22. } else { 19. }, 750., ink))
        };
        track = track.child(key_box_with(
            t,
            if i == 0 { first } else { width },
            if large { MODE_H } else { 54. },
            if large { 16. } else { 12. },
            if large { 5. } else { 3. },
            style,
            show_enabled,
            false,
            face,
        ));
    }
    if !enabled {
        return track;
    }
    track.role("slider").touch_drag_axis(true).on_drag(
        move |s: &mut State, d: &mut rune::Drag, tx| {
            // Split each gap equally, including the one after the wider Off key.
            let step = ((d.x - first - gap / 2.) / (width + gap)).floor() + 1.;
            let i = step.clamp(0., (count - 1) as f32) as usize;
            if d.phase != rune::Phase::Up {
                if s.selector_preview != Some((kind, i)) {
                    s.selector_preview = Some((kind, i));
                    s.play_selector_preview(kind, i);
                }
            } else {
                s.selector_preview = None;
                if !d.cancelled() {
                    s.apply_selector(kind, i);
                }
            }
            tx.instant();
        },
    )
}
