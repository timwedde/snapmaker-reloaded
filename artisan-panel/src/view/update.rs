use super::*;
use crate::firmware::Update;

pub(super) fn settings(s: &State) -> El {
    row()
        .w_full()
        .h(128.)
        .padding(24.)
        .center_y()
        .radius(16.)
        .fill(c(RAISED))
        .child(
            col()
                .gap(8.)
                .child(label("Controller firmware", 26., 650., WHITE))
                .child(label(
                    "Review a signed update sent over ADB.",
                    19.,
                    500.,
                    MUTED,
                )),
        )
        .child(spacer())
        .child(button(
            "review-update",
            "Review update",
            240.,
            72.,
            BLUE,
            s.status.ready(),
            |s| s.send(Command::ReviewUpdate),
        ))
}

pub(super) fn screen(s: &State, update: &Update) -> El {
    let ready = !s.status.busy;
    let panel = card(940., 530.).gap(22.);
    let warning = || {
        label(
            "Keep the printer powered on until verification finishes.",
            22.,
            550.,
            ACCENT,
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
            let mut buttons = row().gap(16.);
            if !recovery {
                buttons = buttons.child(button(
                    "close-update",
                    "Back",
                    220.,
                    76.,
                    RAISED,
                    ready,
                    |s| s.send(Command::Finish),
                ));
            }
            let buttons = buttons.child(spacer()).child(button(
                "confirm-update",
                action,
                380.,
                76.,
                RED,
                ready && s.status.error.is_none(),
                move |s| {
                    s.send(if recovery {
                        Command::RecoverUpdate
                    } else {
                        Command::InstallUpdate
                    })
                },
            ));
            panel
                .child(label(
                    format!("Artisan A400  ·  Controller {}", product.serial),
                    26.,
                    600.,
                    MUTED,
                ))
                .child(label(
                    format!("{}  →  {target}", product.version),
                    42.,
                    750.,
                    WHITE,
                ))
                .child(label(
                    format!(
                        "Commit {}    ·    SHA-256  {}…",
                        &commit[..10],
                        &digest[..16]
                    ),
                    21.,
                    500.,
                    MUTED,
                ))
                .child(spacer())
                .child(
                    label(
                        s.status.error.as_deref().unwrap_or(if recovery {
                            "Interrupted update. Restore the verified copy from this panel."
                        } else {
                            "This erases and rewrites only the controller application."
                        }),
                        22.,
                        550.,
                        WHITE,
                    )
                    .w(888.)
                    .wrap_anywhere()
                    .max_lines(3),
                )
                .child(warning())
                .child(buttons)
        }
        Update::Writing(_) | Update::Restarting => {
            let title = if let Update::Writing(n) = update {
                format!("Writing controller firmware   {n}%")
            } else {
                "Checking controller restart…".into()
            };
            let mut panel = panel.center().child(label(title, 32., 700., WHITE));
            if let Update::Writing(n) = update {
                panel = panel.child(
                    el().size(800., 12.).radius(6.).fill(c(RAISED)).child(
                        el().size(f32::from(*n) * 8., 12.)
                            .radius(6.)
                            .fill(c(ACCENT)),
                    ),
                );
            }
            panel.child(warning())
        }
        Update::Report(message) | Update::Retry(message) => {
            let retry = matches!(update, Update::Retry(_));
            panel
                .center()
                .child(label("Controller firmware", 32., 700., WHITE))
                .child(
                    label(message, 23., 550., WHITE)
                        .w(848.)
                        .wrap_anywhere()
                        .max_lines(6),
                )
                .child(button(
                    "update-result",
                    if retry { "Check controller" } else { "Done" },
                    320.,
                    76.,
                    BLUE,
                    ready,
                    move |s| {
                        s.send(if retry {
                            Command::CheckController
                        } else {
                            Command::Finish
                        })
                    },
                ))
        }
    }
}
