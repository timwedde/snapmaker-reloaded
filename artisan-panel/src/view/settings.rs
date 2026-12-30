use super::*;
use crate::{
    app::{Modal, OskField, Selector},
    machine::JOG_SPEEDS,
};

fn setting_row(
    t: Theme,
    w: f32,
    title: &str,
    subtitle: &str,
    interactive: bool,
    right: El,
) -> El {
    key_box_with(
        t,
        w,
        92.,
        16.,
        4.,
        KeyStyle::Normal,
        true,
        interactive,
        row()
            .padding(20.)
            .center_y()
            .child(
                col()
                    .gap(4.)
                    .child(label(title, 22., 750., t.ink))
                    .child(label(subtitle, 16., 550., t.dim)),
            )
            .child(spacer())
            .child(right),
    )
}

#[cfg(any(not(feature = "machine"), target_os = "android"))]
fn switch_pill(t: Theme, id: &str, on: bool) -> El {
    el().key(format!("sw-track-{id}"))
        .size(92., 48.)
        .radius(24.)
        .fill(c(if on { GREEN } else { t.well }))
        .border(2., c(if on { GREEN_BORDER } else { t.seam }))
        .child(
            el().key(format!("sw-knob-{id}"))
                .absolute(if on { 50. } else { 6. }, 6.)
                .size(36., 36.)
                .radius(18.)
                .fill(c(WHITE)),
        )
}

fn selector(s: &State, t: Theme, kind: Selector) -> El {
    use Selector::*;
    let (key, count, width, gap, selected) = match kind {
        Theme => ("appearance", 2, 118., 8., Some(usize::from(s.dark))),
        Jog(group) => (
            if group == 0 { "xy-speed" } else { "z-speed" },
            JOG_SPEEDS[group].len(),
            68.,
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
    };
    let enabled =
        kind != Light || (s.status.ready() && s.status.has_light && !s.waiting_for_storage);
    let active = match s.selector_preview {
        Some((source, i)) if source == kind => Some(i),
        _ => selected,
    };
    let first = if kind == Light { 68. } else { width };
    let show_enabled = enabled || s.pending_light.is_some();
    let mut track = row().key(key).gap(gap);
    for i in 0..count {
        let style = if kind == Light && i > 0 && active.is_some_and(|end| i <= end) {
            KeyStyle::Orange
        } else if active == Some(i) {
            KeyStyle::Pressed
        } else {
            KeyStyle::Normal
        };
        let title = match kind {
            Theme => ["Bright", "Dark"][i].to_owned(),
            Jog(group) => JOG_SPEEDS[group][i].to_string(),
            Light if i == 0 => "Off".to_owned(),
            Light => String::new(),
        };
        let face = if title.is_empty() {
            el()
        } else {
            let (_, _, _, ink, _) = style.colors(t, show_enabled);
            row().center().child(label(title, 19., 750., ink))
        };
        track = track.child(key_box_with(
            t,
            if i == 0 { first } else { width },
            54.,
            12.,
            3.,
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
                s.selector_preview = Some((kind, i));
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

fn light_level(s: &State) -> Option<u8> {
    match s.selector_preview {
        Some((Selector::Light, i)) => Some(i as u8 * 20),
        _ => s.pending_light.or(s.status.brightness),
    }
}

pub(super) fn settings(s: &State, t: Theme, w: f32, h: f32) -> El {
    let cat_w = SETTINGS_RAIL;
    let right_w = w - cat_w - 14.;
    let cats: [(&str, u32, String); 4] = [
        ("General", ORANGE, s.machine_name.clone()),
        (
            "Hardware",
            GREEN,
            format!("XY {} · Z {} mm/s", s.jog_speed[0], s.jog_speed[1]),
        ),
        (
            "Calibration",
            BLUE,
            format!("{}×{} · {} °C", s.grid, s.grid, s.bed_temp),
        ),
        ("System", 0xf4f4f0, "Boot & firmware".into()),
    ];

    let mut cat_list = col()
        .size(cat_w, h)
        .gap(10.)
        .scroll(ScrollSpec::default());
    for (i, (name, dot_rgb, sub)) in cats.into_iter().enumerate() {
        let active = s.settings_cat == i;
        let style = if active {
            KeyStyle::Pressed
        } else {
            KeyStyle::Normal
        };
        let (_, _, _, ink, sub_ink) = style.colors(t, true);
        let item = key_box(
            t,
            cat_w,
            96.,
            style,
            true,
            row()
                .padding(20.)
                .center_y()
                .child(
                    col()
                        .gap(4.)
                        .child(label(name, 23., 750., ink))
                        .child(label(sub, 15., 600., sub_ink).w(cat_w - 72.).elide_middle()),
                )
                .child(spacer())
                .child(dot(if active { dot_rgb } else { 0x8d8c84 })),
        );
        cat_list = cat_list.child(
            item.key(format!("setcat-{i}"))
                .role("button")
                .on_press(move |s: &mut State, tx: &mut Tx| {
                    s.settings_cat = i;
                    // GLES crossfades retained frames instead of animating individual rows.
                    #[cfg(target_os = "android")]
                    tx.instant();
                    #[cfg(not(target_os = "android"))]
                    tx.motion_curve(Curve::tween(0.15, TE_EASE));
                }),
        );
    }

    let mut rows = col()
        .size(right_w, h)
        .gap(12.)
        .scroll(ScrollSpec::default());

    match s.settings_cat {
        0 => {
            // Machine name (opens OSK)
            let name_row = tap(
                setting_row(
                    t,
                    right_w,
                    "Machine name",
                    "Tap to edit with on-screen keyboard",
                    true,
                    row()
                        .gap(12.)
                        .center_y()
                        .child(label(&s.machine_name, 20., 700., t.ink))
                        .child(label("EDIT →", 16., 700., BLUE)),
                ),
                "edit-machine-name",
                |s| {
                    let current = s.machine_name.clone();
                    s.open_osk(OskField::MachineName, "Machine name", current);
                },
            );
            rows = rows.child(name_row).child(setting_row(
                t,
                right_w,
                "Appearance",
                "Bright aluminum or dark obsidian",
                false,
                selector(s, t, Selector::Theme),
            ));
        }
        1 => {
            rows = rows.child(setting_row(
                t, right_w, "Enclosure light",
                &light_level(s).map_or_else(|| "Unavailable".into(), |b| format!("{b}% brightness")),
                false, selector(s, t, Selector::Light),
            ));
            for (group, (title, sub)) in [
                ("XY jog speed", "Manual gantry feed rate in mm/s"),
                ("Z jog speed", "Manual bed height feed rate in mm/s"),
            ]
            .into_iter()
            .enumerate()
            {
                let seg = selector(s, t, Selector::Jog(group));
                rows = rows.child(setting_row(t, right_w, title, sub, false, seg));
            }
        }
        2 => {
            let mut grids = row().gap(8.);
            for n in [3, 5, 9] {
                grids = grids.child(mini_key_button(
                    t,
                    format!("def-grid-{n}"),
                    format!("{n}×{n}"),
                    94.,
                    54.,
                    if s.grid == n {
                        KeyStyle::Pressed
                    } else {
                        KeyStyle::Normal
                    },
                    true,
                    move |s| s.set_grid(n),
                ));
            }
            let temp_row = tap(
                setting_row(
                    t,
                    right_w,
                    "Default leveling bed temp",
                    "Tap to adjust target (50–80 °C)",
                    true,
                    label(format!("{} °C", s.bed_temp), 24., 800., ORANGE),
                ),
                "edit-def-level-temp",
                |s| {
                    s.draft = s.bed_temp;
                    s.fresh = true;
                    s.modal = Some(Modal::LevelTemp);
                },
            );
            rows = rows
                .child(setting_row(
                    t,
                    right_w,
                    "Default probe grid",
                    "Used for heated bed leveling",
                    false,
                    grids,
                ))
                .child(temp_row);
        }
        _ => {
            #[cfg(all(target_os = "android", feature = "machine"))]
            {
                let current = crate::boot_video::enabled();
                let on = matches!(current, Ok(true));
                let item = setting_row(
                    t,
                    right_w,
                    "Startup video",
                    current
                        .as_ref()
                        .err()
                        .copied()
                        .unwrap_or("Play the Snapmaker animation and sound on the next boot."),
                    current.is_ok(),
                    switch_pill(t, "startup-video", on),
                );
                rows = rows.child(if current.is_ok() {
                    tap(item, "startup-video", |s| {
                        if let Err(message) = crate::boot_video::toggle() {
                            s.error = Some(message.into());
                        }
                    })
                } else {
                    item
                });
            }
            #[cfg(feature = "machine")]
            {
                rows = rows.child(update::settings(s, t, right_w));
            }
            #[cfg(not(feature = "machine"))]
            {
                rows = rows.child(setting_row(
                    t,
                    right_w,
                    "Startup video",
                    "Available on Artisan Android hardware",
                    false,
                    switch_pill(t, "startup-video", false),
                ));
            }
            rows = rows
                .child(setting_row(
                    t,
                    right_w,
                    "Panel build",
                    "Artisan Panel · TE Field · GLES 3",
                    false,
                    label("v1.0.0", 20., 700., t.dim),
                ))
                .child(setting_row(
                    t,
                    right_w,
                    "Controller firmware",
                    if !cfg!(feature = "machine") {
                        "Simulator"
                    } else if s.status.connected {
                        "Online"
                    } else {
                        "Offline"
                    },
                    false,
                    mono(
                        if s.status.connected {
                            s.status.firmware.as_deref().unwrap_or("—")
                        } else {
                            "—"
                        },
                        20.,
                        700.,
                        if s.status.firmware.is_some() && s.status.connected {
                            GREEN
                        } else {
                            t.dim
                        },
                    ),
                ));
        }
    }

    row().size(w, h).gap(14.).child(cat_list).child(rows)
}
