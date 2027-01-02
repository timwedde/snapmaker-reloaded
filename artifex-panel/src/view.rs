mod calibrate;
mod camera;
mod controls;
mod dialogs;
mod keyboard;
mod printing;
mod selector;
use selector::selector;
mod settings;
mod wifi;
#[cfg(feature = "machine")]
mod update;

use crate::{
    app::{HoldAction, State},
    machine::Phase,
};
use rune::{
    Color, Curve, Cx, Easing, El, LineCap, ScrollSpec, Shadow, Shape, Transition, Tx, canvas, col,
    el, row, spacer, text, tok::TextStyle,
};

pub(crate) const TE_EASE: Easing = Easing::cubic(0.22, 1.0, 0.36, 1.0);
const TE_KEY_DOWN: Curve = Curve::tween(0.09, TE_EASE);
const TE_KEY_UP: Curve = Curve::tween(0.11, TE_EASE);
pub(crate) const SETTINGS_RAIL: f32 = 340.;
pub(crate) const MODAL_MARK:u32=1;
pub(crate) const KEYBOARD_MARK:u32=2;
const TE_OVERLAY_CURVE: Curve = Curve::tween(0.22, TE_EASE);

pub(super) const FULL_W: f32 = 1240.;
pub(super) const FULL_H: f32 = 760.;
pub(super) const DOCK_H: f32 = 88.;
pub(super) const BODY_H: f32 = FULL_H - DOCK_H - 16.;

pub(super) const ORANGE: u32 = 0xff5519;
pub(super) const ORANGE_EDGE: u32 = 0xb83407;
pub(super) const ORANGE_BORDER: u32 = 0xd9410d;
pub(super) const BLUE: u32 = 0x2684ff;
pub(super) const BLUE_EDGE: u32 = 0x1152ab;
pub(super) const BLUE_BORDER: u32 = 0x1668d4;
pub(super) const GREEN: u32 = 0x14b876;
pub(super) const GREEN_EDGE: u32 = 0x0a6e46;
pub(super) const GREEN_BORDER: u32 = 0x0e945e;
pub(super) const DANGER: u32 = 0xe03124;
pub(super) const DANGER_EDGE: u32 = 0x8a170f;
pub(super) const DANGER_BORDER: u32 = 0xb52218;
pub(super) const WHITE: u32 = 0xffffff;

pub(super) const FOLDER: &str = "M3 5H10L12 8H21V19H3ZM3 10H21";
pub(super) const LAYERS: &str = "M2 7L12 2L22 7L12 12ZM2 12L12 17L22 12M2 17L12 22L22 17";

#[derive(Clone, Copy)]
pub(super) struct Theme {
    pub chassis: u32,
    pub well: u32,
    pub seam: u32,
    pub oled: u32,
    pub oled_bezel: u32,
    pub oled_line: u32,
    pub oled_ink: u32,
    pub oled_dim: u32,
    pub oled_card: u32,
    pub ink: u32,
    pub dim: u32,
    pub key: u32,
    pub key_edge: u32,
    pub key_border: u32,
    pub key_hi: u32,
    pub pressed_bg: u32,
    pub pressed_ink: u32,
    pub pressed_dim: u32,
    pub pressed_border: u32,
    pub pressed_edge: u32,
    pub dark_key: u32,
    pub dark_edge: u32,
    pub dark_border: u32,
    pub dark_hi: u32,
    pub dark_ink: u32,
    pub tile_thumb: u32,
    pub stop_bg: u32,
    pub stop_border: u32,
    pub stop_edge: u32,
    pub red: u32,
    pub disabled_bg: u32,
    pub disabled_ink: u32,
}

pub(super) fn theme(dark: bool) -> Theme {
    if dark {
        Theme {
            chassis: 0x131417,
            well: 0x0b0c0e,
            seam: 0x343842,
            oled: 0x040506,
            oled_bezel: 0x484d59,
            oled_line: 0x232730,
            oled_ink: 0xf6f6f2,
            oled_dim: 0x9aa0ad,
            oled_card: 0x111318,
            ink: 0xf6f6f2,
            dim: 0xa5abb8,
            key: 0x2a2d34,
            key_edge: 0x07080a,
            key_border: 0x434753,
            key_hi: 0x525766,
            pressed_bg: 0xf4f3ee,
            pressed_ink: 0x121316,
            pressed_dim: 0x555860,
            pressed_border: 0xd8d7d0,
            pressed_edge: 0x9d9c94,
            dark_key: 0x3b3f4a,
            dark_edge: 0x0a0b0d,
            dark_border: 0x555b69,
            dark_hi: 0x676e7f,
            dark_ink: 0xf6f6f2,
            tile_thumb: 0x090a0c,
            stop_bg: 0x351b1b,
            stop_border: 0x9c3832,
            stop_edge: 0x140909,
            red: 0xff6257,
            disabled_bg: 0x1e2026,
            disabled_ink: 0x5c616e,
        }
    } else {
        Theme {
            chassis: 0xdcdbd5,
            well: 0xd0cfc8,
            seam: 0xbfbdb4,
            oled: 0x0b0c0e,
            oled_bezel: 0xb5b3aa,
            oled_line: 0x23262d,
            oled_ink: 0xf4f4f0,
            oled_dim: 0x8b909c,
            oled_card: 0x14171c,
            ink: 0x17181a,
            dim: 0x5e6066,
            key: 0xf4f3ee,
            key_edge: 0xb3b1a8,
            key_border: 0xc5c3ba,
            key_hi: 0xffffff,
            pressed_bg: 0x18191c,
            pressed_ink: 0xf4f4f0,
            pressed_dim: 0xa0a4ae,
            pressed_border: 0x0d0e10,
            pressed_edge: 0x090a0b,
            dark_key: 0x25262a,
            dark_edge: 0x111214,
            dark_border: 0x17181b,
            dark_hi: 0x3f4148,
            dark_ink: 0xf4f4f0,
            tile_thumb: 0x121418,
            stop_bg: 0xf4f3ee,
            stop_border: 0xd48983,
            stop_edge: 0xb88b87,
            red: 0xe03124,
            disabled_bg: 0xe6e5df,
            disabled_ink: 0x9a9991,
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub(super) enum KeyStyle {
    Normal,
    Pressed,
    Dark,
    Orange,
    Blue,
    Green,
    Stop,
    Danger,
}

impl KeyStyle {
    pub(super) fn colors(self, t: Theme, enabled: bool) -> (u32, u32, u32, u32, u32) {
        // (face, edge, border, ink, sub_ink)
        if !enabled {
            return (
                t.disabled_bg,
                t.seam,
                t.seam,
                t.disabled_ink,
                t.disabled_ink,
            );
        }
        match self {
            Self::Normal => (t.key, t.key_edge, t.key_border, t.ink, t.dim),
            Self::Pressed => (
                t.pressed_bg,
                t.pressed_edge,
                t.pressed_border,
                t.pressed_ink,
                t.pressed_dim,
            ),
            Self::Dark => (t.dark_key, t.dark_edge, t.dark_border, t.dark_ink, t.oled_dim),
            Self::Orange => (ORANGE, ORANGE_EDGE, ORANGE_BORDER, WHITE, 0xffd7c7),
            Self::Blue => (BLUE, BLUE_EDGE, BLUE_BORDER, WHITE, 0xc9e0ff),
            Self::Green => (GREEN, GREEN_EDGE, GREEN_BORDER, WHITE, 0xc4f5e0),
            Self::Stop => (t.stop_bg, t.stop_edge, t.stop_border, t.red, t.red),
            Self::Danger => (DANGER, DANGER_EDGE, DANGER_BORDER, WHITE, 0xffc7c2),
        }
    }

    pub(super) fn top_highlight(self, t: Theme, enabled: bool) -> Option<Color> {
        if !enabled {
            return None;
        }
        Some(match self {
            Self::Normal => c(t.key_hi),
            Self::Pressed => return None,
            Self::Dark => c(t.dark_hi),
            Self::Orange => c(0xff8254),
            Self::Blue => c(0x5ea4ff),
            Self::Green => c(0x48d69c),
            Self::Stop => c(WHITE).alpha(0.12),
            Self::Danger => c(0xff6a5e),
        })
    }
}

pub(super) fn c(rgb: u32) -> Color {
    Color::srgb(rgb)
}

pub(super) fn label(t: impl Into<String>, size: f32, weight: f32, rgb: u32) -> El {
    text(t.into())
        .font(TextStyle::new(size, weight).features("'tnum' 1"))
        .color(c(rgb))
}

pub(super) fn mono(t: impl Into<String>, size: f32, weight: f32, rgb: u32) -> El {
    text(t.into())
        .font(TextStyle::new(size, weight).mono().tracking(0.5))
        .color(c(rgb))
}

pub(super) fn icon(path: &str, size: f32, rgb: u32) -> El {
    canvas(
        Shape::new()
            .view_box(24., 24.)
            .stroke_svg(path, 1.85, LineCap::Round, c(rgb)),
    )
    .size(size, size)
}

pub(super) fn dot(rgb: u32) -> El {
    el().size(12., 12.).radius(6.).fill(c(rgb))
}

pub(super) fn status_dot(rgb: u32, txt: impl Into<String>, size: f32) -> El {
    row()
        .center_y()
        .gap(8.)
        .child(el().size(9., 9.).radius(4.5).fill(c(rgb)))
        .child(mono(txt, size, 700., rgb))
}

pub(super) fn ring(rgb: u32) -> El {
    el().size(26., 26.)
        .radius(13.)
        .border(2.5, c(rgb).alpha(0.42))
}

pub(super) fn oled(t: Theme, w: f32, h: f32) -> El {
    col()
        .size(w, h)
        .padding(22.)
        .radius(18.)
        .fill(c(t.oled))
        .border(3., c(t.oled_bezel))
        .box_shadow(Shadow {
            y: 3.,
            blur: 12.,
            color: c(0x000000).alpha(0.90),
            inset: true,
            ..Shadow::default()
        })
}

pub(super) fn oled_rule(t: Theme) -> El {
    el().w_full().h(1.).fill(c(t.oled_line))
}

pub(super) fn tap(e: El, key: impl Into<String>, action: impl Fn(&mut State) + 'static) -> El {
    e.key(key.into())
        .role("button")
        .on_press(move |s: &mut State, tx: &mut Tx| {
            let before = (
                s.osk.is_some(),
                s.modal.is_some() || s.visible_error().is_some(),
            );
            let had_sound = s.has_pending_sound();
            action(s);
            if !had_sound && !s.has_pending_sound() {
                s.play(crate::sound::Sound::Tap);
            }
            let after = (
                s.osk.is_some(),
                s.modal.is_some() || s.visible_error().is_some(),
            );
            if !cfg!(target_os = "android") && before != after {
                tx.motion_curve(TE_OVERLAY_CURVE);
            } else {
                tx.instant();
            }
        })
}

/// Physical TE machined keycap with bottom bevel, curved inset top chamfer, and crisp border.
/// Uses flat `spatial_id == 0` instances only so Android GLES 3 renders every keycap natively.
pub(super) fn key_box_with(
    t: Theme,
    w: f32,
    h: f32,
    radius: f32,
    raised_bevel: f32,
    style: KeyStyle,
    enabled: bool,
    interactive: bool,
    face: El,
) -> El {
    let (bg, edge, border, _, _) = style.colors(t, enabled);
    let pressed = style == KeyStyle::Pressed && enabled;
    let press_drop = (raised_bevel - 2.).clamp(1., 3.);
    let edge_h = (h - press_drop).max(1.);
    let face_h = (h - raised_bevel).max(1.);
    let edge_el = el()
        .key("edge")
        .absolute(0., press_drop)
        .size(w, edge_h)
        .radius(radius)
        .fill(c(edge));

    let mut face_el = face
        .key("face")
        .absolute(0., if pressed { press_drop } else { 0. })
        .size(w, face_h)
        .radius(radius)
        .fill(c(bg))
        .border(1.5, c(border));
    if pressed {
        face_el = face_el.box_shadow(Shadow {
            y: 2.,
            blur: 4.,
            color: c(0x000000).alpha(0.22),
            inset: true,
            ..Shadow::default()
        });
    } else if let Some(hi) = style.top_highlight(t, enabled) {
        face_el = face_el.box_shadow(Shadow {
            y: 1.5,
            blur: 0.,
            color: hi,
            inset: true,
            ..Shadow::default()
        });
    }
    if interactive && enabled && !pressed {
        face_el = face_el
            .group_press()
            .press_offset(0., press_drop)
            .press_brightness(0.97)
            .press_motion(TE_KEY_DOWN, TE_KEY_UP);
    }

    let mut outer = el().size(w, h).child(edge_el).child(face_el);
    if interactive && enabled && !pressed {
        outer = outer.press_group();
    }
    outer
}

pub(super) fn key_box(
    t: Theme,
    w: f32,
    h: f32,
    style: KeyStyle,
    enabled: bool,
    face: El,
) -> El {
    key_box_with(t, w, h, 16., 5., style, enabled, true, face)
}

pub(super) fn key_button(
    t: Theme,
    id: impl Into<String>,
    title: impl Into<String>,
    w: f32,
    h: f32,
    style: KeyStyle,
    enabled: bool,
    action: impl Fn(&mut State) + 'static,
) -> El {
    let (_, _, _, ink, _) = style.colors(t, enabled);
    let size = if h >= 96. {
        26.
    } else if h >= 68. {
        22.
    } else {
        19.
    };
    let box_el = key_box(
        t,
        w,
        h,
        style,
        enabled,
        row().center().child(label(title, size, 750., ink)),
    );
    if enabled {
        tap(box_el, id, action)
    } else {
        box_el
    }
}

pub(super) fn hold_ring(progress: f32, rgb: u32, done: bool) -> El {
    if done {
        return icon("M4 12L10 18L20 6", 28., rgb);
    }
    let mut shape = Shape::new().view_box(32., 32.).stroke_svg(
        "M16 4A12 12 0 1 1 15.99 4Z",
        3.,
        LineCap::Round,
        c(rgb).alpha(0.32),
    );
    if progress > 0.01 {
        let steps = ((progress * 36.).ceil() as usize).max(2);
        for i in 0..steps {
            let a0 = -std::f32::consts::FRAC_PI_2
                + (i as f32 / steps as f32) * progress * std::f32::consts::TAU;
            let a1 = -std::f32::consts::FRAC_PI_2
                + ((i + 1) as f32 / steps as f32) * progress * std::f32::consts::TAU;
            shape = shape.line(
                [16. + 12. * a0.cos(), 16. + 12. * a0.sin()],
                [16. + 12. * a1.cos(), 16. + 12. * a1.sin()],
                3.5,
                LineCap::Round,
                c(rgb),
            );
        }
    }
    canvas(shape).size(28., 28.)
}

/// Mechanical hold-to-act TE keycap with progress sweep & circular ring.
pub(super) fn hold_key(
    s: &State,
    t: Theme,
    id: impl Into<String>,
    action: HoldAction,
    tag: &str,
    title: impl Into<String>,
    sub: Option<String>,
    w: f32,
    h: f32,
    style: KeyStyle,
    enabled: bool,
) -> El {
    let done = s.hold_completed(action);
    let lit = enabled || (done && action != HoldAction::Home);
    let (_, _, _, ink, sub_ink) = style.colors(t, lit);
    let progress = if done {
        1.
    } else if enabled {
        s.hold_progress(action)
    } else {
        0.
    };
    let sweep_color = match style {
        KeyStyle::Normal | KeyStyle::Dark | KeyStyle::Pressed => c(ink).alpha(0.24),
        KeyStyle::Stop => c(DANGER).alpha(0.28),
        _ => c(0x0b0c0e).alpha(0.24),
    };
    let tag_text = if done {
        "DONE"
    } else if progress > 0.01 {
        "HOLDING…"
    } else {
        tag
    };
    let title_size = if w <= 210. || h < 114. { 23. } else { 28. };
    let pad = if h <= 104. { 14. } else { 18. };
    let face_h = (h - 5.).max(1.);
    let mut bottom = col().gap(3.).child(label(title, title_size, 800., ink));
    if let Some(sub) = sub {
        bottom = bottom.child(label(sub, 16., 600., sub_ink));
    }
    let content = col()
        .w_full()
        .h_full()
        .padding(pad)
        .child(
            row()
                .w_full()
                .center_y()
                .child(hold_ring(progress, ink, done))
                .child(spacer())
                .child(mono(tag_text, 13., 700., ink)),
        )
        .child(spacer())
        .child(bottom);

    let mut face = el();
    if progress > 0.005 {
        let inner_w = (w - 3.).max(1.);
        let inner_h = (face_h - 3.).max(1.);
        let sweep_w = (inner_w * progress).min(inner_w);
        face = face.child(
            el().absolute(1.5, 1.5)
                .size(sweep_w, inner_h)
                .clip_x()
                .child(
                    el().size(inner_w, inner_h)
                        .radius(14.5)
                        .fill(sweep_color),
                ),
        );
    }
    let face = face.child(content);

    let box_el = key_box(t, w, h, style, lit, face).key(id.into()).role("button");
    // Keep the Home face steady during a jog, but never start a hold while moving.
    if enabled && !(action == HoldAction::Home && s.status.busy) {
        box_el
            .on_press(|_: &mut State, _: &mut Tx| {})
            .pressing_tracks_bounds()
            .on_pressing_change(move |s: &mut State, down: bool, tx: &mut Tx| {
                s.set_hold(action, down, tx);
            })
    } else {
        box_el
    }
}

fn dock(s: &State, t: Theme) -> El {
    const ITEMS: [(&str, u32); 5] = [
        ("Files", ORANGE),
        ("Filament", ORANGE),
        ("Move", BLUE),
        ("Calibrate", GREEN),
        ("Settings", 0xf4f4f0),
    ];
    let gap = 12.;
    let w = (FULL_W - gap * 4.) / 5.;
    let mut bar = row().size(FULL_W, DOCK_H).gap(gap);
    for (i, (name, dot_rgb)) in ITEMS.into_iter().enumerate() {
        let active = s.page == i;
        let style = if active {
            KeyStyle::Pressed
        } else {
            KeyStyle::Normal
        };
        let (_, _, _, ink, sub) = style.colors(t, true);
        let updates = i == 4 && s.update_available();
        let title = label(name, 22., 750., ink);
        let title = if updates {
            col()
                .gap(4.)
                .child(title)
                .child(label("Update available", 16., 600., sub))
        } else {
            title
        };
        let d_rgb = if updates {
            ORANGE
        } else if active {
            dot_rgb
        } else {
            0x8d8c84
        };
        let item = key_box(
            t,
            w,
            DOCK_H,
            style,
            true,
            row()
                .padding(20.)
                .center_y()
                .child(title)
                .child(spacer())
                .child(dot(d_rgb)),
        );
        bar = bar.child(item.key(format!("dock-{i}")).role("button").on_press(
            move |s: &mut State, tx: &mut Tx| {
                if !s.status.busy && s.page != i {
                    s.play(crate::sound::Sound::Tap);
                }
                if updates && s.page != 4 && !s.status.busy {
                    s.settings_cat = 5;
                }
                s.navigate(i, tx);
            },
        ));
    }
    bar
}

pub fn view(s: &State, cx: &mut Cx<State>) -> El {
    let (w, h) = cx.window_size();
    let t = theme(s.dark);
    let mut root = row().w_full().h_full().center().fill(c(t.chassis));

    #[cfg(feature = "machine")]
    if let Some(update) = &s.status.update {
        return root.child(update::screen(s, t, update));
    }

    if s.status.phase == Phase::Idle
        && let Some(seconds) = s.standby_seconds
    {
        // Consume the wake tap here so it cannot activate the underlying controls.
        return root.child(
            col()
                .key("idle-countdown")
                .w_full()
                .h_full()
                .fill(c(0x090a0c))
                .center()
                .gap(18.)
                .child(mono("IDLE · STANDBY IN", 22., 700., WHITE))
                .child(mono(format!("{seconds} s"), 88., 800., ORANGE))
                .child(label("Tap anywhere to stay awake", 24., 600., WHITE))
                .on_press(|_: &mut State, _: &mut Tx| {})
                .on_pressing_change(|s: &mut State, down, tx: &mut Tx| {
                    if down {
                        s.cancel_standby();
                        tx.instant();
                    }
                }),
        );
    }

    let feedback = s.feedback_phase();
    let phase = feedback.unwrap_or(s.status.phase);
    let body = if matches!(phase, Phase::Standby | Phase::Waking) && s.status.connected {
        printing::options::sleeping(s)
    } else if phase == Phase::Idle && s.calibration_page.is_none() {
        let page_view = match s.page {
            0 => printing::files(s, t),
            1 => controls::filament(s, t, FULL_W, BODY_H),
            2 => controls::movement(s, t, BODY_H),
            3 => calibrate::calibrate(s, t, FULL_W, BODY_H),
            _ => settings::settings(s, t, FULL_W, BODY_H),
        };
        col()
            .key(format!("idle-shell-{}", s.dark))
            .size(FULL_W, FULL_H)
            .gap(16.)
            .child(page_view.key(format!("page-{}-{}", s.page, s.dark)))
            .child(dock(s, t).key(format!("dock-{}", s.dark)))
    } else if !s.status.connected && s.status.phase != Phase::Idle {
        oled(t, FULL_W, FULL_H)
            .key(format!("disconnected-{}", s.dark))
            .center()
            .gap(20.)
            .child(label("Printer disconnected", 38., 750., t.oled_ink))
            .child(label(
                "Check the printer before restarting the panel. Controls and live readings are unavailable.",
                22.,
                500.,
                t.oled_dim,
            ))
    } else if matches!(
        phase,
        Phase::Starting
            | Phase::Heating
            | Phase::Printing
            | Phase::Pausing
            | Phase::Paused
            | Phase::Resuming
            | Phase::Stopping
            | Phase::Complete
            | Phase::Stopped
            | Phase::Failed
    ) {
        let done = matches!(
            phase,
            Phase::Complete | Phase::Stopped | Phase::Failed
        );
        printing::job(s, t, phase).key(format!("job-{done}-{}", s.dark))
    } else {
        calibrate::calibrate(s, t, FULL_W, FULL_H).key(format!(
            "cal-{:?}-{:?}-{}",
            s.calibration_page, calibrate::screen(s), s.dark
        ))
    };

    root = root.child(body);

    if matches!(phase, Phase::Standby | Phase::Waking) && s.visible_error().is_none() {
        return root;
    }
    if s.camera.full && s.camera.connected && s.visible_error().is_none() && s.pair_request.is_none() && s.osk.is_none() {
        return root.child(camera::fullscreen(s, t, w, h));
    }
    if let Some(toast) = &s.toast
        && s.modal.is_none()
        && s.osk.is_none()
        && s.visible_error().is_none()
        && s.pair_request.is_none()
        && s.calibration_page.is_none()
        && !s.batch_mode
        && !s.print_options
        && (!toast.review || phase == Phase::Idle)
        && matches!(
            phase,
            Phase::Idle | Phase::Printing | Phase::Paused | Phase::Heating
        )
    {
        let review = toast.review;
        let (x, y, width, height) = toast.bounds(w, h);
        let glyph = if review {
            "M12 20V4 M5 11L12 4L19 11"
        } else {
            "M4 12L9 17L20 6"
        };
        let mut card = row()
            .key("notification")
            .absolute(x, y)
            .size(width, height)
            .center_y()
            .gap(18.)
            .padding(22.)
            .radius(17.)
            .fill(c(0x1b1d21))
            .border(2., c(0x414348))
            .shadow(10., 24., c(0).alpha(0.5))
            .child(
                row()
                    .size(42., 42.)
                    .radius(21.)
                    .center()
                    .fill(c(if review { ORANGE } else { GREEN }))
                    .child(icon(glyph, 26., 0x111111)),
            )
            .child(
                col()
                    .gap(5.)
                    .child(label(toast.title, 23., 700., WHITE))
                    .child(
                        mono(&toast.detail, 16., 700., 0xb8bbc2)
                            .w(348.)
                            .max_lines(1),
                    ),
            );
        if review {
            card = card
                .child(spacer())
                .child(label("Review ›", 21., 700., 0xff763e));
        }
        root = root.child(card.on_press(move |s: &mut State, tx: &mut Tx| {
            if review && (s.status.busy || s.status.phase != Phase::Idle) {
                return;
            }
            s.toast = None;
            #[cfg(feature = "machine")]
            if review && let Some(offer) = &s.status.offer {
                s.update_selection = Some((offer.panel, offer.controller));
                s.settings_cat = 5;
                s.navigate(4, tx);
            }
            tx.instant();
        }));
    }
    if let Some(osk) = keyboard::keyboard(s, t) {
        root = root
            .child(
                tap(
                    el().absolute(0., 0.)
                        .size(w, h)
                        .fill(c(0x08090b).alpha(0.74))
                        .mark(KEYBOARD_MARK),
                    "dismiss-osk",
                    State::dismiss,
                )
                .transition(Transition::opacity()),
            )
            .child(
                col()
                    .key("osk-sheet")
                    .absolute(0., 0.)
                    .size(w, h)
                    .padding(20.)
                    .child(spacer())
                    .child(osk)
                    .transition(Transition::offset(0., 480.)),
            );
    } else if let Some(dialog) = dialogs::dialog(s, t) {
        root = root
            .child(
                tap(
                    el().absolute(0., 0.)
                        .size(w, h)
                        .fill(c(0x08090b).alpha(0.78))
                        .mark(MODAL_MARK),
                    "dismiss",
                    State::dismiss,
                )
                .transition(Transition::opacity()),
            )
            .child(
                row()
                    .key("modal-sheet")
                    .absolute(0., 0.)
                    .size(w, h)
                    .center()
                    .child(dialog)
                    .transition(Transition::offset(0., 760.)),
            );
    }
    if feedback.is_some() || s.hold_completed(HoldAction::DeleteSelected) {
        // The outgoing controls no longer describe the live machine or file list.
        root = root.child(
            el().absolute(0., 0.)
                .size(w, h)
                .on_press(|_: &mut State, _: &mut Tx| {}),
        );
    }
    root
}
