use super::*;
use crate::app::{OskField, Selector};

pub(super) fn setting_row(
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

pub(super) fn switch_pill(t: Theme, id: &str, on: bool) -> El {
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

fn light_level(s: &State) -> Option<u8> {
    match s.selector_preview {
        Some((Selector::Light, i)) => Some(i as u8 * 20),
        _ => s.pending_light.or(s.status.brightness),
    }
}

pub(super) fn settings(s: &State, t: Theme, w: f32, h: f32) -> El {
    let cat_w = SETTINGS_RAIL;
    let right_w = w - cat_w - 14.;
    let system = "Boot & firmware";
    #[cfg(feature = "machine")]
    let system = if s.status.update_available { "Update available" } else { system };
    let cats: [(&str, u32, String); 7] = [
        ("General", ORANGE, s.machine_name.clone()),
        ("Wi-Fi", BLUE, s.wifi.summary().into()),
        (
            "Hardware",
            GREEN,
            format!("XY {} · Z {} mm/s", s.jog_speed[0], s.jog_speed[1]),
        ),
        ("Camera", GREEN, s.camera.summary()),
        (
            "Standby",
            BLUE,
            if s.idle_minutes == 0 {
                "Idle timeout off".into()
            } else {
                format!("After {} min idle", s.idle_minutes)
            },
        ),
        ("System", 0xf4f4f0, system.into()),
        (
            "Remote access",
            BLUE,
            if s.remote_enabled {
                "Moonraker enabled"
            } else {
                "Off"
            }
            .into(),
        ),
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
                        .child(label(sub, 15., 600., sub_ink).w(cat_w - 72.).max_lines(1)),
                )
                .child(spacer())
                .child(dot(if active { dot_rgb } else { 0x8d8c84 })),
        );
        cat_list = cat_list.child(
            item.key(format!("setcat-{i}"))
                .role("button")
                .on_press(move |s: &mut State, tx: &mut Tx| {
                    if s.settings_cat != i {
                        s.play(crate::sound::Sound::Tap);
                    }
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
        .key(format!("settings-rows-{}", s.settings_cat))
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
            let sound_mode = match s.selector_preview {
                Some((Selector::SoundMode, i)) => crate::sound::SoundMode::from_index(i),
                _ => s.sound_mode,
            };
            let sound_vol = match s.selector_preview {
                Some((Selector::SoundVolume, i)) => i as u8 * 20,
                _ => s.sound_volume,
            };
            rows = rows
                .child(name_row)
                .child(setting_row(
                    t,
                    right_w,
                    "Appearance",
                    "Bright aluminum or dark obsidian",
                    false,
                    selector(s, t, Selector::Theme),
                ))
                .child(setting_row(
                    t,
                    right_w,
                    "Sounds",
                    sound_mode.subtitle(),
                    false,
                    selector(s, t, Selector::SoundMode),
                ))
                .child(setting_row(
                    t,
                    right_w,
                    "Sound volume",
                    &format!("{sound_vol}% volume"),
                    false,
                    selector(s, t, Selector::SoundVolume),
                ));
        }
        1 => rows = wifi::rows(s, t, right_w, rows),
        2 => {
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
        3 => rows = super::camera::settings_rows(s, t, right_w, rows),
        4 => {
            let ready = s.can_standby_now();
            rows = rows
                .child(setting_row(
                    t,
                    right_w,
                    "Idle timeout",
                    "Minutes without activity",
                    false,
                    selector(s, t, Selector::IdleTimeout),
                ))
                .child(tap(
                    setting_row(
                        t,
                        right_w,
                        "Standby after printing",
                        "Default for new prints · Change in Print options",
                        true,
                        switch_pill(t, "standby-default", s.standby_default),
                    ),
                    "standby-default",
                    |s| {
                        s.toggle_standby_default();
                        s.play_toggle(s.standby_default);
                    },
                ))
                .child(setting_row(
                    t,
                    right_w,
                    "Countdown",
                    "Before automatic standby",
                    false,
                    selector(s, t, Selector::StandbyDelay),
                ))
                .child(spacer())
                .child(hold_key(
                    s,
                    t,
                    "standby-now",
                    HoldAction::Standby,
                    "HOLD",
                    "Standby now",
                    (!ready && !s.hold_completed(HoldAction::Standby)).then(|| {
                        "Requires an idle printer, heaters off and all zones at 45 °C or below".into()
                    }),
                    right_w,
                    132.,
                    KeyStyle::Dark,
                    ready,
                ));
        }
        6 => {
            rows = rows.child(tap(
                setting_row(
                    t,
                    right_w,
                    "Moonraker",
                    "Allow printing over HTTP on trusted networks only",
                    true,
                    switch_pill(t, "moonraker", s.remote_enabled),
                ),
                "moonraker",
                |s| {
                    s.toggle_remote();
                    s.play_toggle(s.remote_enabled);
                },
            ));
            if s.remote_enabled {
                let host = if !cfg!(feature = "machine") {
                    s.remote_ip
                        .map_or_else(|| "No LAN connection".into(), |ip| format!("{ip}:7125"))
                } else if s.wifi.status.ip.is_empty() {
                    "Wi-Fi disconnected".into()
                } else {
                    format!("{}:7125", s.wifi.status.ip)
                };
                rows = rows
                    .child(setting_row(
                        t,
                        right_w,
                        "Printer address",
                        "Select Klipper in your slicer",
                        false,
                        mono(host, 20., 700., t.ink),
                    ))
                    .child(tap(
                        setting_row(
                            t,
                            right_w,
                            "API key",
                            if s.reveal_key_until.is_some() {
                                "Tap to hide"
                            } else {
                                "Tap to show"
                            },
                            true,
                            mono(
                                if s.reveal_key_until.is_some() {
                                    &s.remote_key
                                } else {
                                    "••••••••••••••••"
                                },
                                20.,
                                700.,
                                t.ink,
                            ),
                        ),
                        "show-key",
                        State::toggle_key_visibility,
                    ))
                    .child(spacer())
                    .child(hold_key(
                        s,
                        t,
                        "regenerate-key",
                        HoldAction::RotateKey,
                        "HOLD",
                        "Regenerate API key",
                        Some("Disconnects clients and invalidates the previous key".into()),
                        right_w,
                        132.,
                        KeyStyle::Dark,
                        true,
                    ));
            }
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
                    "Artifex Panel · TE Field · GLES 3",
                    false,
                    label(concat!("v", env!("CARGO_PKG_VERSION")), 20., 700., t.dim),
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
