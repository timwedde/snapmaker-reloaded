use super::*;
fn panel(t: &str, h: f32) -> El {
    card(604., h)
        .gap(16.)
        .on_press(|_: &mut State, _: &mut Tx| {})
        .child(label(t, 30., 700., WHITE))
}
pub(super) fn dialog(s: &State) -> Option<El> {
    // A recurring fault must never cover Stop or its confirmation.
    if s.modal != Some(Modal::Stop)
        && let Some(e) = s.error.as_ref().or(s.status.error.as_ref())
    {
        let print = matches!(
            s.status.phase,
            Phase::Starting
                | Phase::Heating
                | Phase::Printing
                | Phase::Pausing
                | Phase::Paused
                | Phase::Resuming
        );
        let mut message = panel("Panel message", 332.)
            .child(
                label(e, 21., 500., WHITE)
                    .w(556.)
                    .wrap_anywhere()
                    .max_lines(5),
            )
            .child(spacer());
        if print && s.status.connected {
            message = message.child(button("stop", "Stop print…", 556., 64., RED, true, |s| {
                s.modal = Some(Modal::Stop)
            }));
        }
        return Some(message.child(label("Tap outside to dismiss", 18., 500., MUTED)));
    }
    let st = &s.status;
    let ready = st.connected && !st.busy;
    Some(match s.modal? {
        Modal::Zone => {
            let bed = s.info.as_ref().and_then(|i| i.bed);
            let mut zones = row().gap(12.);
            for (whole, t) in [(false, "Inner bed"), (true, "Whole bed")] {
                zones = zones.child(button(
                    if whole { "whole" } else { "inner" },
                    t,
                    272.,
                    94.,
                    SELECTED,
                    ready && bed.unwrap_or(0) <= if whole { 80 } else { 110 },
                    move |s| s.start_job(whole),
                ))
            }
            panel("Choose a heating zone", 284.)
                .child(label(
                    bed.map_or_else(
                        || "Bed target from G-code".into(),
                        |n| format!("Bed target   {n} °C"),
                    ),
                    21.,
                    550.,
                    MUTED,
                ))
                .child(zones)
                .child(label(
                    if bed.unwrap_or(0) > 80 {
                        "Whole bed is limited to 80 °C"
                    } else {
                        "Select a zone to start printing."
                    },
                    18.,
                    500.,
                    MUTED,
                ))
        }
        Modal::Stop => panel("Stop this print?", 230.)
            .child(label("The current job will end.", 21., 500., MUTED))
            .child(button(
                "confirm-stop",
                "Stop print",
                556.,
                76.,
                RED,
                st.connected,
                |s| {
                    s.modal = None;
                    s.send(Command::Stop)
                },
            )),
        Modal::Offset(tool) => {
            let value = st.offsets[tool];
            let mut steps = row().gap(12.);
            for (i, t) in ["0.02 mm", "0.1 mm"].into_iter().enumerate() {
                steps = steps.child(button(
                    format!("zstep-{i}"),
                    t,
                    272.,
                    66.,
                    if s.z_step == i { SELECTED } else { BG },
                    true,
                    move |s| s.z_step = i,
                ));
            }
            let adjust = |sign: f32| {
                let mm = ((value + sign * [0.02, 0.1][s.z_step]) * 100.).round() / 100.;
                button(
                    if sign > 0. { "plus" } else { "minus" },
                    if sign > 0. { "+" } else { "−" },
                    94.,
                    94.,
                    RAISED,
                    ready && st.tool == tool && mm.abs() <= 0.5,
                    move |s| s.send(Command::LiveZ { tool, mm }),
                )
            };
            panel("Live Z offset", 382.)
                .child(label(
                    if tool == 0 {
                        "Left nozzle · Changes apply immediately"
                    } else {
                        "Right nozzle · Changes apply immediately"
                    },
                    20.,
                    500.,
                    MUTED,
                ))
                .child(steps)
                .child(
                    row()
                        .w_full()
                        .center_y()
                        .child(adjust(-1.))
                        .child(spacer())
                        .child(label(format!("{value:+.2} mm"), 46., 700., WHITE))
                        .child(spacer())
                        .child(adjust(1.)),
                )
                .child(
                    row()
                        .w_full()
                        .child(label("Closer to bed", 18., 500., MUTED))
                        .child(spacer())
                        .child(label("Farther from bed", 18., 500., MUTED)),
                )
        }
        Modal::Temperature(i) => {
            let bed = i == 2;
            let max = if !bed {
                300
            } else if st.whole {
                80
            } else {
                110
            };
            let mut d = panel(
                ["Left nozzle target", "Right nozzle target", "Bed target"][i],
                642.,
            )
            .child(
                row()
                    .w_full()
                    .center_y()
                    .child(label(
                        format!("Current {:.0} °C", st.actual[i]),
                        21.,
                        500.,
                        MUTED,
                    ))
                    .child(spacer())
                    .child(label(
                        if s.draft == 0 {
                            "Off".into()
                        } else {
                            format!("{} °C", s.draft)
                        },
                        42.,
                        700.,
                        if s.draft > max { 0xff9999 } else { WHITE },
                    )),
            );
            let mut presets = row().gap(8.);
            for n in if bed {
                [0, 50, 60, 80]
            } else {
                [0, 200, 210, 235]
            } {
                presets = presets.child(button(
                    format!("preset-{n}"),
                    if n == 0 {
                        "Off".into()
                    } else {
                        format!("{n}°")
                    },
                    133.,
                    60.,
                    if s.draft == n { SELECTED } else { BG },
                    true,
                    move |s| {
                        s.draft = n;
                        s.fresh = true
                    },
                ))
            }
            d = d.child(presets);
            for keys in [
                ["1", "2", "3"],
                ["4", "5", "6"],
                ["7", "8", "9"],
                ["Clear", "0", "⌫"],
            ] {
                let mut line = row().gap(8.);
                for key in keys {
                    line = line.child(button(key, key, 180., 64., RAISED, true, move |s| {
                        s.draft = match key {
                            "Clear" => 0,
                            "⌫" => s.draft / 10,
                            _ => (if s.fresh { 0 } else { s.draft * 10 }
                                + key.parse::<u16>().unwrap())
                            .min(999),
                        };
                        s.fresh = false;
                    }))
                }
                d = d.child(line)
            }
            d.child(button(
                "apply",
                if s.draft > max {
                    format!("Maximum {max} °C")
                } else {
                    "Apply target".into()
                },
                556.,
                72.,
                BLUE,
                ready && s.draft <= max,
                move |s| {
                    s.modal = None;
                    s.send(Command::Target {
                        heater: i,
                        celsius: s.draft,
                    })
                },
            ))
        }
    })
}
