use super::*;

const SLIDERS: &str = "M3 6H7M11 6H21M3 17H14M18 17H21M9 4a2 2 0 1 0 0 4a2 2 0 1 0 0 -4M16 15a2 2 0 1 0 0 4a2 2 0 1 0 0 -4";
const CLOSE: &str = "M5 5L19 19M5 19L19 5";
const POWER: &str = "M12 2V11M6 5a9 9 0 1 0 12 0";

pub(super) fn preview(s: &State, t: Theme, h: f32) -> El {
    let w = 456.;
    let open = s.print_options;
    let on = s.auto_standby;
    let mut button = row()
        .size(74., 74.)
        .radius(13.)
        .fill(c(0x212327))
        .center()
        .child(icon(if open { CLOSE } else { SLIDERS }, 34., 0xd0d2d7));
    if on && !open {
        button = button.child(
            el().absolute(57., 8.)
                .size(9., 9.)
                .radius(5.)
                .fill(c(ORANGE)),
        );
    }
    let button = button.absolute(0., h - 74.);
    if !open {
        return tap(
            preview_box(s, t, w, h).child(button),
            "print-preview",
            |s| s.print_options = true,
        );
    }
    let toggle = |value: bool| {
        let active = on == value;
        let bg = if !active {
            0x0b0c0e
        } else if value {
            ORANGE
        } else {
            0xf3f2ed
        };
        tap(
            row()
                .size(68., 62.)
                .radius(9.)
                .center()
                .fill(c(bg))
                .child(mono(
                    if value { "ON" } else { "OFF" },
                    18.,
                    700.,
                    if !active {
                        0xa5a9b0
                    } else if value {
                        WHITE
                    } else {
                        0x141518
                    },
                )),
            if value { "standby-on" } else { "standby-off" },
            move |s| {
                if value {
                    s.auto_standby = true
                } else {
                    s.cancel_standby()
                }
            },
        )
    };
    col()
        .size(w, h)
        .gap(18.)
        .child(
            row()
                .w_full()
                .center_y()
                .child(mono("PRINT OPTIONS", 16., 700., t.oled_ink))
                .child(spacer())
                .child(mono("THIS PRINT ONLY", 14., 600., t.oled_dim)),
        )
        .child(
            row()
                .size(w, 106.)
                .radius(14.)
                .padding(17.)
                .fill(c(t.oled_card))
                .center_y()
                .child(
                    col()
                        .gap(6.)
                        .child(label("Auto standby", 24., 750., t.oled_ink))
                        .child(mono("AFTER COOLDOWN", 15., 600., t.oled_dim)),
                )
                .child(spacer())
                .child(
                    row()
                        .padding(4.)
                        .radius(12.)
                        .fill(c(0x0b0c0e))
                        .child(toggle(false))
                        .child(toggle(true)),
                ),
        )
        .child(tap(button, "close-options", |s| s.print_options = false))
}

pub(super) fn badge() -> El {
    tap(
        row()
            .size(382., 68.)
            .radius(12.)
            .center()
            .gap(14.)
            .fill(c(0x2a1b13))
            .child(icon(POWER, 26., ORANGE))
            .child(mono("Standby after cooldown", 18., 700., 0xff854e))
            .child(el().size(1., 30.).fill(c(0x794329)))
            .child(icon(CLOSE, 22., 0xff854e)),
        "disarm-standby",
        State::cancel_standby,
    )
}

pub(super) fn cooldown(s: &State, t: Theme) -> El {
    let title = match s.standby_seconds {
        None => "Cooling down".into(),
        Some(0) => "Entering standby…".into(),
        Some(sec) => format!("Standby in {sec}s"),
    };
    let top = oled(t, FULL_W, FULL_H - 184.)
        .gap(16.)
        .child(status_dot(GREEN, "PRINT COMPLETE", 16.))
        .child(
            row()
                .w_full()
                .grow(1.)
                .center_y()
                .gap(32.)
                .child(preview_box(s, t, 460., 460.))
                .child(
                    col()
                        .w(660.)
                        .gap(22.)
                        .child(mono("AUTO STANDBY", 17., 700., ORANGE))
                        .child(label(title, 48., 800., t.oled_ink))
                        .child(label(display_name(s), 25., 700., t.oled_dim).elide_middle())
                        .child(oled_rule(t))
                        .child(
                            row()
                                .gap(12.)
                                .child(metric_col(
                                    192.,
                                    "LEFT NOZZLE",
                                    format!("{:.0}°", s.status.actual[0]),
                                    t.oled_dim,
                                    t.oled_ink,
                                ))
                                .child(metric_col(
                                    192.,
                                    "RIGHT NOZZLE",
                                    format!("{:.0}°", s.status.actual[1]),
                                    t.oled_dim,
                                    t.oled_ink,
                                ))
                                .child(metric_col(
                                    220.,
                                    "BED · HOTTEST",
                                    format!("{:.0}°", s.status.actual[2].max(s.status.outer_bed)),
                                    t.oled_dim,
                                    t.oled_ink,
                                )),
                        )
                        .child(label(
                            if s.standby_seconds.is_none() {
                                "Waiting for idle and all zones at 45 °C or below."
                            } else {
                                "Tap the screen to wake the printer from standby."
                            },
                            20.,
                            550.,
                            t.oled_dim,
                        )),
                ),
        );
    col().size(FULL_W, FULL_H).gap(16.).child(top).child(
        key_button(
            t,
            "cancel-standby",
            "Cancel standby",
            FULL_W,
            168.,
            KeyStyle::Orange,
            s.auto_standby,
            State::cancel_standby,
        )
        .on_pressing_change(|s: &mut State, down: bool, tx: &mut Tx| {
            // A finger already on Cancel wins over the countdown deadline.
            if down && s.auto_standby {
                s.cancel_standby();
                tx.instant();
            }
        }),
    )
}

pub(crate) fn sleeping(s: &State) -> El {
    let area = el().w_full().h_full().fill(c(0x000000));
    if s.status.phase == Phase::Standby && !s.status.busy {
        tap(
            area.center()
                .child(label("Tap to wake", 34., 700., 0x8e949c)),
            "wake-printer",
            |s| s.send(Command::Wake),
        )
    } else {
        area.center()
            .child(label("Waking printer…", 38., 750., WHITE))
    }
}
