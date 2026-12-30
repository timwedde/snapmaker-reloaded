use super::*;
use crate::{
    app::{Modal, OskField},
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

fn enclosure_light(s: &State, t: Theme, w: f32) -> El {
    const OFF: f32 = 68.;
    const STEP: f32 = 52.;
    const GAP: f32 = 8.;
    let current = s.light_preview.or(s.status.brightness);
    let enabled = s.status.ready() && s.status.has_light && !s.waiting_for_storage;
    let mut track = row().key("enclosure-light").gap(GAP);
    for level in [0, 20, 40, 60, 80, 100] {
        let style = if level == 0 && current == Some(0) {
            KeyStyle::Pressed
        } else if level > 0 && current.is_some_and(|b| b >= level) {
            KeyStyle::Orange
        } else {
            KeyStyle::Normal
        };
        let face = if level == 0 {
            let (_, _, _, ink, _) = style.colors(t, enabled);
            row().center().child(label("Off", 19., 750., ink))
        } else {
            el()
        };
        track = track.child(key_box_with(
            t,
            if level == 0 { OFF } else { STEP },
            54.,
            12.,
            3.,
            style,
            enabled || s.light_preview.is_some(),
            false,
            face,
        ));
    }
    if enabled {
        track = track.role("slider").touch_drag_axis(true).on_drag(
            |s: &mut State, d: &mut rune::Drag, tx| {
                // Split each gap equally between its neighbours, including the wider Off key.
                let step = ((d.x - OFF - GAP / 2.) / (STEP + GAP)).floor() + 1.;
                let level = step.clamp(0., 5.) as u8 * 20;
                if d.phase == rune::Phase::Up {
                    s.light_preview = None;
                    if !d.cancelled() && s.status.brightness != Some(level) {
                        s.send(crate::machine::Command::Light(level));
                        // Keep the new level visible until the controller replies.
                        s.light_preview = s.status.busy.then_some(level);
                    }
                } else {
                    s.light_preview = Some(level);
                }
                tx.instant();
            },
        );
    }
    setting_row(
        t,
        w,
        "Enclosure light",
        &current.map_or_else(|| "Unavailable".into(), |b| format!("{b}% brightness")),
        false,
        track,
    )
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
            // Appearance (Bright / Dark)
            let theme_btns = row()
                .gap(8.)
                .child(mini_key_button(
                    t,
                    "theme-bright",
                    "Bright",
                    118.,
                    54.,
                    if !s.dark {
                        KeyStyle::Pressed
                    } else {
                        KeyStyle::Normal
                    },
                    true,
                    |s| s.set_dark(false),
                ))
                .child(mini_key_button(
                    t,
                    "theme-dark",
                    "Dark",
                    118.,
                    54.,
                    if s.dark {
                        KeyStyle::Pressed
                    } else {
                        KeyStyle::Normal
                    },
                    true,
                    |s| s.set_dark(true),
                ));
            rows = rows.child(name_row).child(setting_row(
                t,
                right_w,
                "Appearance",
                "Bright aluminum or dark obsidian",
                false,
                theme_btns,
            ));
        }
        1 => {
            rows = rows.child(enclosure_light(s, t, right_w));
            for (group, (title, sub)) in [
                ("XY jog speed", "Manual gantry feed rate in mm/s"),
                ("Z jog speed", "Manual bed height feed rate in mm/s"),
            ]
            .into_iter()
            .enumerate()
            {
                let mut seg = row().gap(6.);
                for speed in JOG_SPEEDS[group] {
                    seg = seg.child(mini_key_button(
                        t,
                        format!("jog-speed-{group}-{speed}"),
                        speed.to_string(),
                        68.,
                        54.,
                        if s.jog_speed[group] == speed {
                            KeyStyle::Pressed
                        } else {
                            KeyStyle::Normal
                        },
                        true,
                        move |s| s.set_jog_speed(group, speed),
                    ));
                }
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
