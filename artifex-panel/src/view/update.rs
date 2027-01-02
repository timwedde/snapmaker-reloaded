use super::*;
use crate::controller::software::Action;
use crate::{firmware::Update, machine::Command};

pub(super) fn settings(s: &State, t: Theme, w: f32) -> El {
    key_box(
        t,
        w,
        96.,
        KeyStyle::Normal,
        true,
        row()
            .padding(20.)
            .center_y()
            .child(
                col()
                    .gap(4.)
                    .child(label("Software updates", 22., 750., t.ink))
                    .child(label(
                        if s.status.update_available {
                            "Update available · Review before installing"
                        } else {
                            "Artifex Panel and controller firmware"
                        },
                        16.,
                        550.,
                        t.dim,
                    )),
            )
            .child(spacer())
            .child(key_button(
                t,
                "review-update",
                "Updates",
                220.,
                58.,
                KeyStyle::Orange,
                s.status.ready() && s.status.phase == Phase::Idle && s.status.error.is_none(),
                |s| s.send(Command::Software(Action::Open)),
            )),
    )
}

pub(super) fn screen(s: &State, t: Theme, update: &Update) -> El {
    let ready = !s.status.busy;
    let w = 960.;
    let h = 560.;
    let warning = || {
        label(
            "Keep the printer powered on until verification finishes.",
            20.,
            600.,
            ORANGE,
        )
    };
    match update {
        Update::Menu => {
            let option = |id: &str, title: &str, action: fn() -> Action| {
                key_button(t, id, title, 300., 84., KeyStyle::Normal, ready, move |s| {
                    s.send(Command::Software(action()))
                })
            };
            let versions = format!(
                "Artifex Panel  {}     ·     Controller  {}",
                env!("CARGO_PKG_VERSION"),
                s.status.firmware.as_deref().unwrap_or("—")
            );
            let daily = if s.status.daily_updates {
                "Daily checks · On"
            } else {
                "Daily checks · Off"
            };
            let intro = oled(t, w, 360.)
                .gap(18.)
                .child(label("Software updates", 34., 750., t.oled_ink))
                .child(oled_rule(t))
                .child(label(versions, 23., 650., t.oled_ink))
                .child(label(
                    "Put signed release files at the USB drive root or in Update/.",
                    19.,
                    550.,
                    t.oled_dim,
                ))
                .child(spacer())
                .child(label(
                    "Daily checks run while idle. Installation always requires confirmation.",
                    18.,
                    550.,
                    t.oled_dim,
                ));
            let sources = row()
                .w(w)
                .gap(16.)
                .child(option("online", "Check GitHub", || Action::Online))
                .child(option("from-usb", "Check USB", || Action::Usb))
                .child(option("staged", "Review ADB bundle", || Action::Adb));
            let bottom = row()
                .w(w)
                .child(key_button(
                    t,
                    "close-updates",
                    "Back",
                    200.,
                    78.,
                    KeyStyle::Normal,
                    ready,
                    |s| s.send(Command::Finish),
                ))
                .child(spacer())
                .child(option("daily", daily, || Action::Daily));
            col()
                .size(w, h)
                .gap(16.)
                .child(intro)
                .child(sources)
                .child(bottom)
        }
        Update::Working(message) => oled(t, w, h)
            .center()
            .gap(20.)
            .child(label(*message, 32., 700., t.oled_ink))
            .child(warning()),
        Update::Offer(offer) => {
            let action = |id: &str, text: &str, panel, controller, style| {
                key_button(
                    t,
                    id,
                    text,
                    230.,
                    80.,
                    style,
                    ready && s.status.error.is_none(),
                    move |s| s.send(Command::Software(Action::Stage { panel, controller })),
                )
            };
            let mut buttons = row()
                .w(w)
                .gap(12.)
                .child(key_button(
                    t,
                    "close-offer",
                    "Back",
                    170.,
                    80.,
                    KeyStyle::Normal,
                    ready,
                    |s| s.send(Command::Finish),
                ))
                .child(spacer());
            if offer.panel && offer.controller {
                buttons = buttons
                    .child(action(
                        "app-only",
                        "Panel only",
                        true,
                        false,
                        KeyStyle::Normal,
                    ))
                    .child(action(
                        "controller-only",
                        "Controller only",
                        false,
                        true,
                        KeyStyle::Normal,
                    ))
                    .child(action("both", "Install both", true, true, KeyStyle::Orange));
            } else if offer.panel || offer.controller {
                buttons = buttons.child(action(
                    "install",
                    if offer.panel {
                        "Install Panel"
                    } else {
                        "Review controller"
                    },
                    offer.panel,
                    offer.controller,
                    KeyStyle::Orange,
                ));
            }
            let mut details = col()
                .w(w - 68.)
                .gap(10.)
                .scroll(ScrollSpec::default())
                .h(165.);
            for line in offer
                .notes()
                .lines()
                .map(str::trim)
                .filter(|s| !s.is_empty())
                .take(250)
            {
                details = details.child(
                    label(line.trim_start_matches('#').trim(), 18., 550., t.oled_ink)
                        .w(w - 90.)
                        .wrap_anywhere(),
                );
            }
            let summary = if offer.panel || offer.controller {
                format!(
                    "{} · {:.2} MB total",
                    if offer.online() { "GITHUB" } else { "USB" },
                    offer.size() as f64 / 1e6
                )
            } else {
                "No newer versions available".into()
            };
            let panel = format!(
                "Panel    {}    →    {}",
                env!("CARGO_PKG_VERSION"),
                offer.panel_version().unwrap_or("—")
            );
            let controller = format!(
                "Controller    {}    →    {}",
                offer.installed,
                offer.controller_version()
            );
            let mut info = oled(t, w, 554.)
                .gap(14.)
                .child(label(summary, 24., 700., t.oled_dim))
                .child(label(panel, 25., 700., t.oled_ink))
                .child(label(controller, 25., 700., t.oled_ink))
                .child(oled_rule(t))
                .child(details)
                .child(spacer());
            if offer.panel || offer.controller {
                let message = if offer.panel && offer.controller {
                    "Install both to restart Panel first, then confirm the controller update."
                } else if offer.panel {
                    "Installing Panel will restart the app."
                } else {
                    "Review the controller version and serial number before installing."
                };
                info = info
                    .child(
                        label(message, 19., 550., t.oled_dim)
                            .w(w - 60.)
                            .wrap_anywhere(),
                    )
                    .child(warning());
            }
            col().size(w, 650.).gap(16.).child(info).child(buttons)
        }
        Update::Review {
            product,
            target,
            commit,
            digest,
        } => {
            let recovery = product.bootloader;
            let action = if recovery {
                "Recover controller"
            } else if product.version == *target {
                "Reinstall controller"
            } else {
                "Update controller"
            };
            let mut buttons = row().w(w).gap(14.);
            if !recovery {
                buttons = buttons.child(key_button(
                    t,
                    "close-update",
                    "Back",
                    220.,
                    84.,
                    KeyStyle::Normal,
                    ready,
                    |s| s.send(Command::Finish),
                ));
            }
            let buttons = buttons.child(spacer()).child(key_button(
                t,
                "confirm-update",
                action,
                380.,
                84.,
                KeyStyle::Danger,
                ready && s.status.error.is_none(),
                move |s| {
                    s.send(if recovery {
                        Command::RecoverUpdate
                    } else {
                        Command::InstallUpdate
                    })
                },
            ));
            col()
                .size(w, h)
                .gap(16.)
                .child(
                    oled(t, w, h - 100.)
                        .gap(16.)
                        .child(label(
                            format!("ARTISAN A400 · CONTROLLER {}", product.serial),
                            16.,
                            700.,
                            t.oled_dim,
                        ))
                        .child(oled_rule(t))
                        .child(label(
                            format!("{}  →  {target}", product.version),
                            42.,
                            800.,
                            t.oled_ink,
                        ))
                        .child(label(
                            format!("Commit {}  ·  SHA-256 {}", &commit[..10], &digest[..16]),
                            19.,
                            550.,
                            t.oled_dim,
                        ))
                        .child(spacer())
                        .child(
                            label(
                                s.status.error.as_deref().unwrap_or(if recovery {
                                    "Interrupted update. Restore the verified copy from this panel."
                                } else {
                                    "This erases and rewrites only the controller application."
                                }),
                                21.,
                                550.,
                                t.oled_ink,
                            )
                            .w(w - 48.)
                            .wrap_anywhere()
                            .max_lines(3),
                        )
                        .child(warning()),
                )
                .child(buttons)
        }
        Update::Writing(_) | Update::Restarting => {
            let title = if let Update::Writing(n) = update {
                format!("Writing controller firmware · {n}%")
            } else {
                "Checking controller restart…".into()
            };
            let mut panel = oled(t, w, h)
                .center()
                .gap(22.)
                .child(label(title, 32., 750., t.oled_ink));
            if let Update::Writing(n) = update {
                panel = panel.child(
                    el().size(760., 16.).radius(5.).fill(c(0x1d2026)).child(
                        el().size(f32::from(*n) * 7.6, 16.)
                            .radius(5.)
                            .fill(c(ORANGE)),
                    ),
                );
            }
            panel.child(warning())
        }
        Update::Report(message) | Update::Retry(message) => {
            let retry = matches!(update, Update::Retry(_));
            col()
                .size(w, h)
                .gap(16.)
                .child(
                    oled(t, w, h - 100.)
                        .center()
                        .gap(18.)
                        .child(label("Software updates", 32., 750., t.oled_ink))
                        .child(
                            label(message, 22., 550., t.oled_dim)
                                .w(w - 80.)
                                .wrap_anywhere()
                                .max_lines(6),
                        ),
                )
                .child(row().w(w).center().child(key_button(
                    t,
                    "update-result",
                    if retry { "Check controller" } else { "Done" },
                    340.,
                    84.,
                    KeyStyle::Orange,
                    ready,
                    move |s| {
                        s.send(if retry {
                            Command::CheckController
                        } else {
                            Command::Finish
                        })
                    },
                )))
        }
    }
}
