use super::*;
use crate::controller::software::Action;
use crate::{firmware::Update, machine::Command};

pub(super) fn settings(s: &State, t: Theme, w: f32, mut rows: El) -> El {
    use super::settings::{setting_row, switch_pill};
    let st = &s.status;
    let ready = st.ready() && st.error.is_none() && !st.checking;
    let available = s.update_available();
    let expanded = available && s.update_selection.is_some() && !st.checking;
    let versions = format!(
        "Panel {}    ·    Controller {}",
        env!("CARGO_PKG_VERSION"),
        st.firmware.as_deref().unwrap_or("—")
    );
    let action = if st.checking {
        "Checking…"
    } else if expanded {
        "Close"
    } else if available {
        "Review"
    } else {
        "Check now"
    };
    rows = rows.child(setting_row(
        t,
        w,
        if available {
            "Software updates  ·  Update available"
        } else {
            "Software updates"
        },
        &versions,
        false,
        key_button(
            t,
            "check-release",
            action,
            210.,
            62.,
            if available && !expanded {
                KeyStyle::Orange
            } else {
                KeyStyle::Normal
            },
            ready,
            move |s| {
                if expanded {
                    s.update_selection = None;
                } else if let Some(o) = &s.status.offer
                    && (o.panel || o.controller)
                {
                    s.update_selection = Some((o.panel, o.controller));
                } else {
                    check(s, false);
                }
            },
        ),
    ));
    if !st.checking {
        if let Some(error) = &st.check_error {
            rows = rows.child(label(error, 18., 600., t.red).w(w).wrap_anywhere());
        } else if st.offer.is_some() && !available {
            rows = rows.child(label("Up to date", 18., 600., t.dim));
        }
    }
    if expanded && let (Some(offer), Some((panel, controller))) = (&st.offer, s.update_selection) {
        let choice = |name: &str, version: String, checked: bool, is_panel: bool| {
            tap(
                row()
                    .size(w - 44., 70.)
                    .center_y()
                    .gap(16.)
                    .child(
                        row()
                            .size(36., 36.)
                            .radius(8.)
                            .center()
                            .fill(c(if checked { ORANGE } else { t.oled_line }))
                            .child(if checked {
                                icon("M4 12L9 17L20 6", 25., WHITE)
                            } else {
                                el()
                            }),
                    )
                    .child(label(name, 22., 700., WHITE))
                    .child(spacer())
                    .child(mono(version, 19., 700., WHITE)),
                name,
                move |s| {
                    if let Some((app, fw)) = &mut s.update_selection {
                        if is_panel {
                            *app = !*app;
                        } else {
                            *fw = !*fw;
                        }
                    }
                },
            )
        };
        let both = offer.panel && offer.controller;
        let mut info = oled(t, w, if both { 326. } else { 256. }).gap(8.);
        if offer.panel {
            info = info.child(choice(
                "Artifex Panel",
                format!(
                    "{} → {}",
                    env!("CARGO_PKG_VERSION"),
                    offer.panel_version().unwrap_or("—")
                ),
                panel,
                true,
            ));
        }
        if offer.controller {
            info = info.child(choice(
                "Controller",
                format!("{} → {}", offer.installed, offer.controller_version()),
                controller,
                false,
            ));
        }
        let source = if offer.online() { "GitHub" } else { "USB" };
        let mut selected = offer.clone();
        selected.panel = panel && offer.panel;
        selected.controller = controller && offer.controller;
        let summary = if panel || controller {
            format!("{} · {:.2} MB", source, selected.size() as f64 / 1e6)
        } else {
            "Select an update".into()
        };
        let mut notes = col().size(w - 44., 46.).scroll(ScrollSpec::default());
        for line in offer
            .notes()
            .lines()
            .map(str::trim)
            .filter(|l| !l.is_empty())
            .take(250)
        {
            notes = notes.child(
                label(line.trim_start_matches('#').trim(), 17., 550., t.oled_dim)
                    .w(w - 54.)
                    .wrap_anywhere(),
            );
        }
        let message = match (panel, controller) {
            (true, true) => "Panel restarts first. Confirm firmware after restart.",
            (true, false) => "Panel will restart after installation.",
            (false, true) => "Review controller details before installing.",
            _ => "",
        };
        let title = if panel && controller {
            "Install both"
        } else if panel {
            "Install Panel"
        } else {
            "Continue"
        };
        let offer = offer.clone();
        info = info.child(oled_rule(t)).child(notes).child(
            row()
                .w_full()
                .center_y()
                .child(
                    col()
                        .gap(5.)
                        .child(label(summary, 18., 700., WHITE))
                        .child(label(message, 17., 550., t.oled_dim)),
                )
                .child(spacer())
                .child(key_button(
                    t,
                    "stage",
                    title,
                    210.,
                    62.,
                    KeyStyle::Orange,
                    ready && (panel || controller),
                    move |s| {
                        s.update_selection = None;
                        s.send(Command::Software(Action::Stage {
                            offer: offer.clone(),
                            panel,
                            controller,
                        }));
                    },
                )),
        );
        rows = rows.child(info);
    }
    let toggle = setting_row(
        t,
        w,
        "Check on startup",
        "Notify me when an update is available.",
        ready,
        switch_pill(t, "startup-updates", st.startup_updates),
    );
    rows = rows.child(if ready {
        tap(toggle, "startup-updates", |s| {
            s.startup_pending = false;
            s.send(Command::Software(Action::ToggleStartup));
        })
    } else {
        toggle
    });
    if s.usb_available || s.staged_update || available {
        let mut sources = row().w(w).gap(12.);
        if available {
            sources = sources.child(key_button(
                t,
                "refresh",
                "Check GitHub",
                252.,
                66.,
                KeyStyle::Normal,
                ready,
                |s| check(s, false),
            ));
        }
        if s.usb_available {
            sources = sources.child(key_button(
                t,
                "usb-release",
                "Check USB",
                220.,
                66.,
                KeyStyle::Normal,
                ready,
                |s| check(s, true),
            ));
        }
        if s.staged_update {
            sources = sources.child(key_button(
                t,
                "adb-release",
                "Review ADB bundle",
                280.,
                66.,
                KeyStyle::Normal,
                ready,
                |s| s.send(Command::Software(Action::Adb)),
            ));
        }
        rows = rows.child(sources);
    }
    rows
}

fn check(s: &mut State, usb: bool) {
    s.startup_pending = false;
    s.update_selection = Some((false, false));
    s.send(Command::Software(if usb {
        Action::Usb
    } else {
        Action::Online
    }));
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
        Update::Working(message) => oled(t, w, h)
            .center()
            .gap(20.)
            .child(label(*message, 32., 700., t.oled_ink))
            .child(warning()),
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
