use super::*;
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
                    .child(label("Controller firmware", 22., 750., t.ink))
                    .child(label(
                        "Review a signed update sent over ADB.",
                        16.,
                        550.,
                        t.dim,
                    )),
            )
            .child(spacer())
            .child(key_button(
                t,
                "review-update",
                "Review update",
                220.,
                58.,
                KeyStyle::Orange,
                s.status.ready(),
                |s| s.send(Command::ReviewUpdate),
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
                            format!(
                                "Commit {}  ·  SHA-256 {}",
                                &commit[..10],
                                &digest[..16]
                            ),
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
                    el().size(760., 16.)
                        .radius(5.)
                        .fill(c(0x1d2026))
                        .child(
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
                        .child(label("Controller firmware", 32., 750., t.oled_ink))
                        .child(
                            label(message, 22., 550., t.oled_dim)
                                .w(w - 80.)
                                .wrap_anywhere()
                                .max_lines(6),
                        ),
                )
                .child(
                    row().w(w).center().child(key_button(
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
                    )),
                )
        }
    }
}
