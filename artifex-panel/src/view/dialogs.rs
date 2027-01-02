use super::*;
use crate::{
    app::{HoldAction, Modal},
    machine::{Command, Phase},
};

pub(super) fn dialog_shell(t: Theme, w: f32) -> El {
    col()
        .w(w)
        .padding(24.)
        .gap(16.)
        .radius(22.)
        .fill(c(t.chassis))
        .border(2., c(t.oled_bezel))
        .shadow(24., 64., c(0x000000).alpha(0.60))
        .on_press(|_: &mut State, _: &mut Tx| {})
}

pub(super) fn dialog(s: &State, t: Theme) -> Option<El> {
    if let Some(e) = s.visible_error() {
        let printing = matches!(
            s.status.phase,
            Phase::Starting
                | Phase::Heating
                | Phase::Printing
                | Phase::Pausing
                | Phase::Paused
                | Phase::Resuming
        );
        let controller_fault = s.status.error.as_deref() == Some(e);
        let saved_recovery = controller_fault && e.contains("saved recovery");
        let w = 640.;
        let inner = w - 48.;
        let mut msg = dialog_shell(t, w).child(
            oled(t, inner, 210.)
                .gap(12.)
                .child(label("PANEL MESSAGE", 15., 700., ORANGE))
                .child(
                    label(e, 20., 550., t.oled_ink)
                        .w(inner - 44.)
                        .wrap_anywhere()
                        .max_lines(5),
                ),
        );
        if (printing || s.hold_completed(HoldAction::StopPrint)) && s.status.connected {
            msg = msg.child(hold_key(
                s,
                t,
                "err-stop",
                HoldAction::StopPrint,
                "HOLD",
                "Stop print",
                None,
                inner,
                96.,
                KeyStyle::Stop,
                true,
            ));
        } else if (saved_recovery || s.hold_completed(HoldAction::DiscardRecovery))
            && s.status.connected
        {
            msg = msg.child(hold_key(
                s,
                t,
                "err-discard-recovery",
                HoldAction::DiscardRecovery,
                "HOLD",
                "Discard saved recovery",
                None,
                inner,
                96.,
                KeyStyle::Orange,
                !s.status.busy,
            ));
        } else if (controller_fault || s.hold_completed(HoldAction::RestartController))
            && s.status.connected
        {
            msg = msg.child(hold_key(
                s,
                t,
                "err-restart",
                HoldAction::RestartController,
                "HOLD",
                "Restart controller",
                None,
                inner,
                96.,
                KeyStyle::Orange,
                !s.status.busy,
            ));
        }
        return Some(msg.child(label("Tap outside to dismiss", 17., 600., t.dim)));
    }

    if let Some(pair) = &s.pair_request {
        let w = 640.;
        let inner = w - 48.;
        let half = (inner - 12.) / 2.;
        let secs = pair
            .expires
            .saturating_duration_since(std::time::Instant::now())
            .as_secs();
        return Some(
            dialog_shell(t, w)
                .child(
                    oled(t, inner, 206.)
                        .gap(10.)
                        .child(
                            row()
                                .w_full()
                                .child(mono("PAIR NEW DEVICE", 15., 700., ORANGE))
                                .child(spacer())
                                .child(mono(format!("{secs}s"), 15., 600., t.oled_dim)),
                        )
                        .child(
                            row()
                                .w_full()
                                .grow(1.)
                                .center()
                                .child(mono(&pair.code, 58., 700., t.oled_ink)),
                        )
                        .child(
                            row()
                                .w_full()
                                .center()
                                .child(
                                    label(&pair.client, 18., 600., t.oled_dim)
                                        .w(inner - 44.)
                                        .max_lines(1),
                                ),
                        ),
                )
                .child(
                    row()
                        .w(inner)
                        .gap(12.)
                        .child(key_button(
                            t,
                            "pair-decline",
                            "Decline",
                            half,
                            84.,
                            KeyStyle::Normal,
                            true,
                            |s| s.respond_pair(false),
                        ))
                        .child(key_button(
                            t,
                            "pair-approve",
                            "Approve",
                            half,
                            84.,
                            KeyStyle::Green,
                            true,
                            |s| s.respond_pair(true),
                        )),
                ),
        );
    }

    let st = &s.status;
    let ready = st.ready();
    let in_job = matches!(
        st.phase,
        Phase::Starting
            | Phase::Heating
            | Phase::Printing
            | Phase::Pausing
            | Phase::Paused
            | Phase::Resuming
    );
    let dual_job =
        in_job && (s.info.as_ref().is_some_and(|i| i.dual) || (st.targets[0] > 0 && st.targets[1] > 0));

    let w = 660.;
    let inner = w - 48.;

    Some(match s.modal? {
        Modal::Wifi => return wifi::dialog(s, t),
        Modal::CameraTune => return Some(camera::tune_dialog(s, t)),
        Modal::Offset(tool) => {
            let value = st.offsets[tool];
            let mut d = dialog_shell(t, w);
            if dual_job {
                let half = (inner - 12.) / 2.;
                let mut switcher = row().w(inner).gap(12.);
                for (i, name) in ["Left nozzle", "Right nozzle"].into_iter().enumerate() {
                    let active = tool == i;
                    let style = if active {
                        KeyStyle::Pressed
                    } else {
                        KeyStyle::Normal
                    };
                    let (_, _, _, ink, sub_ink) = style.colors(t, true);
                    let item = key_box(
                        t,
                        half,
                        68.,
                        style,
                        true,
                        row()
                            .padding(18.)
                            .center_y()
                            .child(label(name, 20., 750., ink))
                            .child(spacer())
                            .child(label(format!("{:+.2}", st.offsets[i]), 17., 650., sub_ink)),
                    );
                    switcher = switcher.child(tap(item, format!("z-switch-{i}"), move |s| {
                        s.modal = Some(Modal::Offset(i));
                    }));
                }
                d = d.child(switcher);
            }
            let z_steps = crate::machine::Z_STEPS;
            let step_w = (inner - 24.) / 3.;
            let mut steps = row().w(inner).gap(12.);
            for (i, txt) in ["0.02 mm", "0.05 mm", "0.10 mm"].into_iter().enumerate() {
                steps = steps.child(key_button(
                    t,
                    format!("zstep-{i}"),
                    txt,
                    step_w,
                    72.,
                    if s.z_step == i {
                        KeyStyle::Pressed
                    } else {
                        KeyStyle::Normal
                    },
                    true,
                    move |s| s.z_step = i,
                ));
            }
            let adj_w = (inner - 12.) / 2.;
            let adjust = |sign: f32, sym: &str, sub: &str| {
                let delta = z_steps[s.z_step.min(2)];
                let mm = ((value + sign * delta) * 100.).round() / 100.;
                let enabled = ready && mm.abs() <= 0.5 && (dual_job || st.tool == tool);
                let style = KeyStyle::Blue;
                let (_, _, _, ink, sub_ink) = style.colors(t, enabled);
                let box_el = key_box(
                    t,
                    adj_w,
                    118.,
                    style,
                    enabled,
                    col()
                        .center()
                        .gap(2.)
                        .child(label(sym, 44., 800., ink))
                        .child(label(sub, 16., 650., sub_ink)),
                );
                if enabled {
                    tap(
                        box_el,
                        if sign > 0. { "z-plus" } else { "z-minus" },
                        move |s| s.send(Command::LiveZ { tool, mm }),
                    )
                } else {
                    box_el
                }
            };
            d.child(
                oled(t, inner, 152.)
                    .gap(8.)
                    .child(
                        row()
                            .w_full()
                            .child(mono("LIVE Z OFFSET", 14., 600., t.oled_dim))
                            .child(spacer())
                            .child(mono(
                                if tool == 0 {
                                    "LEFT NOZZLE"
                                } else {
                                    "RIGHT NOZZLE"
                                },
                                14.,
                                600.,
                                t.oled_dim,
                            )),
                    )
                    .child(
                        row()
                            .w_full()
                            .grow(1.)
                            .center()
                            .child(mono(format!("{value:+.2} mm"), 56., 700., BLUE)),
                    ),
            )
            .child(steps)
            .child(
                row()
                    .w(inner)
                    .gap(12.)
                    .child(adjust(-1., "−", "Closer"))
                    .child(adjust(1., "+", "Farther")),
            )
        }
        Modal::Temperature(i) => {
            let bed = i == 2;
            let max = crate::machine::temperature_limit(i, st.whole)?;
            let over = s.draft > max;
            let mut d = dialog_shell(t, w);
            if dual_job && !bed {
                let half = (inner - 12.) / 2.;
                let mut switcher = row().w(inner).gap(12.);
                for (n, name) in ["Left nozzle", "Right nozzle"].into_iter().enumerate() {
                    let active = i == n;
                    let style = if active {
                        KeyStyle::Pressed
                    } else {
                        KeyStyle::Normal
                    };
                    let (_, _, _, ink, sub_ink) = style.colors(t, true);
                    let item = key_box(
                        t,
                        half,
                        68.,
                        style,
                        true,
                        row()
                            .padding(18.)
                            .center_y()
                            .child(label(name, 20., 750., ink))
                            .child(spacer())
                            .child(label(format!("{:.0}°", st.actual[n]), 17., 650., sub_ink)),
                    );
                    switcher = switcher.child(tap(item, format!("t-switch-{n}"), move |s| {
                        s.edit_target(n);
                    }));
                }
                d = d.child(switcher);
            }
            d = d.child(
                oled(t, inner, 108.)
                    .padding(18.)
                    .child(
                        row()
                            .w_full()
                            .center_y()
                            .child(
                                col()
                                    .gap(4.)
                                    .child(mono(
                                        ["LEFT NOZZLE TARGET", "RIGHT NOZZLE TARGET", "BED TARGET"]
                                            [i],
                                        14.,
                                        600.,
                                        t.oled_dim,
                                    ))
                                    .child(label(
                                        format!("Current {:.0} °C · Max {max} °C", st.actual[i]),
                                        16.,
                                        550.,
                                        t.oled_dim,
                                    )),
                            )
                            .child(spacer())
                            .child(mono(
                                if s.draft == 0 {
                                    "Off".into()
                                } else {
                                    format!("{}°", s.draft)
                                },
                                48.,
                                700.,
                                if over { ORANGE } else { t.oled_ink },
                            )),
                    ),
            );

            let preset_w = (inner - 30.) / 4.;
            let mut presets = row().w(inner).gap(10.);
            for n in if bed {
                [0, 50, 60, 80]
            } else {
                [0, 200, 210, 235]
            } {
                presets = presets.child(key_button(
                    t,
                    format!("preset-{n}"),
                    if n == 0 {
                        "Off".into()
                    } else {
                        format!("{n}°")
                    },
                    preset_w,
                    68.,
                    if s.draft == n {
                        KeyStyle::Pressed
                    } else {
                        KeyStyle::Normal
                    },
                    true,
                    move |s| {
                        s.draft = n;
                        s.fresh = true;
                    },
                ));
            }
            d = d.child(presets);

            let key_w = (inner - 20.) / 3.;
            for keys in [
                ["1", "2", "3"],
                ["4", "5", "6"],
                ["7", "8", "9"],
                ["Clear", "0", "⌫"],
            ] {
                let mut line = row().w(inner).gap(10.);
                for k in keys {
                    line = line.child(key_button(
                        t,
                        format!("num-{k}"),
                        k,
                        key_w,
                        70.,
                        KeyStyle::Normal,
                        true,
                        move |s| {
                            s.draft = match k {
                                "Clear" => 0,
                                "⌫" => s.draft / 10,
                                _ => (if s.fresh { 0 } else { s.draft * 10 }
                                    + k.parse::<u16>().unwrap())
                                .min(999),
                            };
                            s.fresh = false;
                        },
                    ));
                }
                d = d.child(line);
            }

            d.child(key_button(
                t,
                "apply-temp",
                if over {
                    format!("Maximum {max} °C")
                } else {
                    "Apply".into()
                },
                inner,
                78.,
                KeyStyle::Orange,
                ready && !over,
                move |s| {
                    s.modal = None;
                    s.send(Command::Target {
                        heater: i,
                        celsius: s.draft,
                    });
                },
            ))
        }
    })
}
