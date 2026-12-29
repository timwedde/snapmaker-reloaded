mod calibrate;
mod controls;
mod dialogs;
mod printing;
#[cfg(feature = "machine")]
mod update;
use crate::{
    app::{Modal, State},
    machine::{Command, Phase},
};
use rune::{
    Color, Cx, El, LineCap, ScrollSpec, Shape, Tx, canvas, col, el, row, spacer, text,
    tok::TextStyle,
};

const RAIL: f32 = 144.;
const CONTENT: f32 = 1248. - RAIL - 16.;
const BG: u32 = 0x0e141f;
const PANEL: u32 = 0x192231;
const RAISED: u32 = 0x263348;
const SELECTED: u32 = 0x223960;
const BLUE: u32 = 0x3965f3;
const ACCENT: u32 = 0x95b5ff;
const MINT: u32 = 0x57dfbc;
const RED: u32 = 0x77333f;
const WHITE: u32 = 0xf3f6ff;
const MUTED: u32 = 0xa7b3c9;
const FOLDER: &str = "M3 5H10L12 8H21V19H3ZM3 10H21";
const LAYERS: &str = "M2 7L12 2L22 7L12 12ZM2 12L12 17L22 12M2 17L12 22L22 17";
const NAV: &[(&str, &str)] = &[
    ("Files", FOLDER),
    (
        "Move",
        "M12 2V22M2 12H22M8 6L12 2L16 6M8 18L12 22L16 18M6 8L2 12L6 16M18 8L22 12L18 16",
    ),
    (
        "Filament",
        "M12 3A9 9 0 1 1 11.99 3ZM12 9A3 3 0 1 1 11.99 9ZM12 21H22V18",
    ),
    (
        "Calibrate",
        "M12 2V7M12 17V22M2 12H7M17 12H22M12 4A8 8 0 1 1 11.99 4ZM10 12H14",
    ),
    #[cfg(feature = "machine")]
    (
        "Settings",
        "M4 6H8M12 6H20M4 12H14M18 12H20M4 18H6M10 18H20M8 6A2 2 0 1 1 12 6A2 2 0 1 1 8 6M14 12A2 2 0 1 1 18 12A2 2 0 1 1 14 12M6 18A2 2 0 1 1 10 18A2 2 0 1 1 6 18",
    ),
];

fn c(rgb: u32) -> Color {
    Color::srgb(rgb)
}
fn label(t: impl Into<String>, size: f32, weight: f32, rgb: u32) -> El {
    text(t.into())
        .font(TextStyle::new(size, weight))
        .color(c(rgb))
}
fn icon(path: &str, size: f32, rgb: u32) -> El {
    canvas(
        Shape::new()
            .view_box(24., 24.)
            .stroke_svg(path, 1.75, LineCap::Round, c(rgb)),
    )
    .size(size, size)
}
fn card(w: f32, h: f32) -> El {
    col().size(w, h).padding(24.).radius(20.).fill(c(PANEL))
}
fn tap(e: El, key: impl Into<String>, action: impl Fn(&mut State) + 'static) -> El {
    e.key(key.into())
        .role("button")
        .press(c(WHITE).alpha(0.12))
        .on_press(move |s: &mut State, tx: &mut Tx| {
            tx.instant();
            action(s)
        })
}
fn button(
    key: impl Into<String>,
    t: impl Into<String>,
    w: f32,
    h: f32,
    bg: u32,
    enabled: bool,
    action: impl Fn(&mut State) + 'static,
) -> El {
    let ink = if !enabled {
        0x758199
    } else if bg == SELECTED {
        ACCENT
    } else {
        WHITE
    };
    let e = row()
        .size(w, h)
        .radius(14.)
        .center()
        .fill(c(if enabled { bg } else { 0x202c3d }))
        .child(label(
            t,
            if h >= 90. {
                28.
            } else if h >= 64. {
                22.
            } else {
                19.
            },
            650.,
            ink,
        ));
    if enabled { tap(e, key, action) } else { e }
}
#[cfg(feature = "machine")]
fn settings(s: &State) -> El {
    let settings = card(CONTENT, 768.)
        .gap(28.)
        .child(label("Settings", 34., 750., WHITE));
    #[cfg(target_os = "android")]
    let settings = settings.child(startup_video());
    settings.child(update::settings(s))
}

#[cfg(all(target_os = "android", feature = "machine"))]
fn startup_video() -> El {
    let current = crate::boot_video::enabled();
    let on = matches!(current, Ok(true));
    let mut item = row()
        .w_full()
        .h(128.)
        .padding(24.)
        .center_y()
        .radius(16.)
        .fill(c(RAISED))
        .child(
            col()
                .gap(8.)
                .child(label("Startup video", 26., 650., WHITE))
                .child(label(
                    current
                        .err()
                        .unwrap_or("Play the Snapmaker animation and sound on the next boot."),
                    19.,
                    500.,
                    MUTED,
                )),
        )
        .child(spacer());
    if current.is_ok() {
        item = tap(
            item.child(label(if on { "On" } else { "Off" }, 22., 600., WHITE))
                .child(el().w(18.))
                .child(
                    el().size(84., 48.)
                        .radius(24.)
                        .fill(c(if on { BLUE } else { 0x536178 }))
                        .child(
                            el().absolute(if on { 41. } else { 5. }, 5.)
                                .size(38., 38.)
                                .radius(19.)
                                .fill(c(WHITE)),
                        ),
                ),
            "startup-video",
            |s| {
                if let Err(message) = crate::boot_video::toggle() {
                    s.error = Some(message.into());
                }
            },
        );
    }
    item
}

fn nav(s: &State) -> El {
    let mut rail = col()
        .size(RAIL, 768.)
        .padding(10.)
        .gap(8.)
        .radius(20.)
        .fill(c(0x141c2a));
    for (i, (name, path)) in NAV.iter().copied().enumerate() {
        if name == "Settings" {
            rail = rail.child(spacer());
        }
        let active = s.page == i;
        let ink = if active { WHITE } else { MUTED };
        let mut item = col()
            .size(RAIL - 20., 120.)
            .gap(7.)
            .center()
            .radius(13.)
            .child(icon(path, 48., ink))
            .child(label(name, 19., 600., ink));
        if active {
            item = item.fill(c(SELECTED));
        }
        rail = rail.child(tap(item, name, move |s| {
            if !s.status.busy {
                s.page = i;
                s.tool = s.status.tool;
            }
        }));
    }
    rail
}
pub fn view(s: &State, cx: &mut Cx<State>) -> El {
    let (w, h) = cx.window_size();
    let mut root = row().w_full().h_full().center().fill(c(BG));
    #[cfg(feature = "machine")]
    if let Some(update) = &s.status.update {
        return root.child(update::screen(s, update));
    }
    let body = if s.status.phase == Phase::Idle && !s.setup {
        row()
            .size(1248., 768.)
            .gap(16.)
            .child(nav(s))
            .child(match s.page {
                0 => printing::files(s),
                1 => controls::movement(s, CONTENT, 768.),
                2 => controls::filament(s, CONTENT, 768.),
                #[cfg(feature = "machine")]
                4 => settings(s),
                _ => calibrate::calibrate(s, CONTENT, 768.),
            })
    } else if !s.status.connected && s.status.phase != Phase::Idle {
        card(1248., 768.).center().gap(20.)
            .child(label("Printer disconnected", 38., 700., WHITE))
            .child(label("Check the printer before restarting the panel. Controls and live readings are unavailable.", 23., 500., MUTED))
    } else if matches!(
        s.status.phase,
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
        printing::job(s)
    } else {
        calibrate::calibrate(s, 1248., 768.)
    };
    root = root.child(body.key(format!("page-{}-{}-{:?}", s.page, s.setup, s.status.phase)));
    if let Some(dialog) = dialogs::dialog(s) {
        root = root
            .child(tap(
                el().absolute(0., 0.)
                    .size(w, h)
                    .fill(c(0x030713).alpha(0.78)),
                "dismiss",
                State::dismiss,
            ))
            .child(row().absolute(0., 0.).size(w, h).center().child(dialog));
    }
    root
}
