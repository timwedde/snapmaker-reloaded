use super::*;
use crate::{
    app::{HoldAction, Selector},
    machine::Command,
};

pub(super) fn movement(s: &State, t: Theme, h: f32) -> El {
    let homed = s.status.xyz.is_some();
    let left_w = selector::POSITION_W;
    let right_w = selector::JOG_W;
    let step_h = selector::MODE_H;
    let oled_h = h - step_h - selector::MODE_H - 28.;

    let mut axes = col().w_full().grow(1.).gap(0.);
    for (axis, name) in ["X", "Y", "Z"].into_iter().enumerate() {
        let value = s
            .status
            .xyz
            .map_or_else(|| "—".into(), |xyz| format!("{:.1}", xyz[axis]));
        axes = axes.child(
            row()
                .w_full()
                .grow(1.)
                .center_y()
                .child(mono(name, 26., 700., BLUE))
                .child(spacer())
                .child(mono(value, 52., 700., t.oled_ink)),
        );
        if axis < 2 {
            axes = axes.child(oled_rule(t));
        }
    }

    let left = col()
        .size(left_w, h)
        .gap(14.)
        .child(hold_key(
            s,
            t,
            "hold-home",
            HoldAction::Home,
            if s.homing {
                "HOMING…"
            } else if homed {
                "HOLD TO RE-HOME"
            } else {
                "HOLD TO HOME"
            },
            "Home all axes",
            None,
            left_w,
            step_h,
            if homed {
                KeyStyle::Dark
            } else {
                KeyStyle::Blue
            },
            s.status.connected && !s.status.read_only && !s.homing,
        ))
        .child(
            oled(t, left_w, oled_h)
                .gap(14.)
                .child(
                    row()
                        .w_full()
                        .h(22.)
                        .center_y()
                        .child(mono("POSITION · MM", 14., 600., t.oled_dim))
                        .child(spacer())
                        .child(if homed {
                            status_dot(GREEN, "HOMED", 14.)
                        } else {
                            mono("UNHOMED", 14., 600., t.oled_dim)
                        }),
                )
                .child(axes),
        )
        .child(selector(s, t, Selector::JogMode));

    let amount = if s.hold_mode {
        Selector::HoldSpeed
    } else {
        Selector::StepSize
    };

    let pad = 124.;
    let jog = |axis: usize, name: &str, sign: f32, style: KeyStyle| {
        let (enabled, pressed) = s.jog_button(axis, sign);
        let style = if pressed { KeyStyle::Pressed } else { style };
        let (_, _, _, ink, _) = style.colors(t, enabled);
        let key = key_box(
            t, pad, pad, style, enabled,
            row().center().child(label(name, 26., 750., ink)),
        )
        .key(format!("jog-{name}"))
        .role("button");
        if s.hold_mode {
            return key
                .on_touch(move |s: &mut State, ev: rune::TouchEvent, tx| {
                    let inside = (0. ..ev.w).contains(&ev.x) && (0. ..ev.h).contains(&ev.y);
                    match ev.phase {
                        rune::TouchPhase::Started => s.jog_contact(axis, sign, ev.id, true, tx),
                        rune::TouchPhase::Cancelled => s.cancel_jogs(),
                        rune::TouchPhase::Moved if inside => tx.live_only(),
                        _ => s.jog_contact(axis, sign, ev.id, false, tx),
                    }
                    true
                })
                .on_drag(move |s: &mut State, d: &mut rune::Drag, tx| {
                    if d.phase == rune::Phase::Down {
                        s.jog_contact(axis, sign, u64::MAX, true, tx);
                    } else if d.phase == rune::Phase::Up || d.x < 0. || d.y < 0. || d.x >= d.w || d.y >= d.h {
                        s.jog_contact(axis, sign, u64::MAX, false, tx);
                    }
                });
        }
        key.press_on_down()
            .on_press(move |s: &mut State, tx: &mut Tx| s.jog(axis, sign, tx))
            .on_touch(move |s: &mut State, ev: rune::TouchEvent, tx| {
                match ev.phase {
                    rune::TouchPhase::Started => s.jog(axis, sign, tx),
                    rune::TouchPhase::Cancelled => s.cancel_jogs(),
                    _ => tx.live_only(),
                }
                true
            })
    };

    let center_badge = |svg_path: &str| {
        row()
            .size(pad, pad)
            .center()
            .child(
                row()
                    .size(88., 88.)
                    .radius(44.)
                    .center()
                    .border(2., c(t.seam))
                    .child(icon(svg_path, 36., t.dim)),
            )
    };

    let xy = col()
        .gap(10.)
        .center()
        .child(jog(1, "Y−", -1., KeyStyle::Normal))
        .child(
            row()
                .gap(10.)
                .center_y()
                .child(jog(0, "X−", -1., KeyStyle::Normal))
                .child(center_badge(
                    "M12 3V21M3 12H21M9 6L12 3L15 6M9 18L12 21L15 18M6 9L3 12L6 15M18 9L21 12L18 15",
                ))
                .child(jog(0, "X+", 1., KeyStyle::Normal)),
        )
        .child(jog(1, "Y+", 1., KeyStyle::Normal));

    let z = col()
        .gap(10.)
        .center()
        .child(jog(2, "Z+", 1., KeyStyle::Blue))
        .child(center_badge("M12 3V21M8 7L12 3L16 7M8 17L12 21L16 17"))
        .child(jog(2, "Z−", -1., KeyStyle::Blue));

    let well_h = h - step_h - 14.;
    let well = row()
        .size(right_w, well_h)
        .radius(20.)
        .fill(c(t.well))
        .border(1.5, c(t.seam))
        .box_shadow(Shadow {
            y: 2.,
            blur: 6.,
            color: c(0x000000).alpha(0.14),
            inset: true,
            ..Shadow::default()
        })
        .center()
        .gap(36.)
        .child(xy)
        .child(el().size(2., 260.).radius(1.).fill(c(t.seam)))
        .child(z);

    let right = col()
        .size(right_w, h)
        .gap(14.)
        .child(selector(s, t, amount))
        .child(well);

    row().size(FULL_W, h).gap(14.).child(left).child(right)
}

pub(super) fn filament(s: &State, t: Theme, w: f32, h: f32) -> El {
    let st = &s.status;
    let ready = st.ready();
    let tool = s.tool.min(1);
    let active = tool == st.tool;
    let actual = st.actual[tool];
    let target = st.targets[tool];
    let can_feed = ready && st.can_feed(tool);

    let status_text = if !st.connected {
        "OFFLINE"
    } else if st.read_only {
        "READ ONLY"
    } else if !active {
        if st.xyz.is_none() {
            "HOME AXES IN MOVE TO SWITCH"
        } else {
            "SWITCHING NOZZLE…"
        }
    } else if st.busy {
        "MACHINE BUSY"
    } else if can_feed {
        "READY TO FEED"
    } else if actual <= 180. || target == 0 {
        "HEAT > 180 °C TO FEED"
    } else {
        "WAITING FOR TARGET"
    };

    let switching = st.busy || (st.xyz.is_some() && tool != st.tool);
    let deck_h = 204.;
    let oled_h = h - deck_h - 14.;
    let card_w = (w - 44. - 14.) / 2.;
    let card_h = oled_h - 80. - 14. - 1. - 14. - 54.;

    let mut cards = row().w_full().gap(14.);
    for i in 0..2 {
        let is_sel = tool == i;
        let is_hw_active = st.tool == i;
        let a = st.actual[i];
        let tgt = st.targets[i];
        let pct = (a / 260.).clamp(0., 1.);
        let reading = if st.connected {
            format!("{a:.0}°")
        } else {
            "—".into()
        };
        let goal = if tgt == 0 {
            "/ Off".into()
        } else {
            format!("/ {tgt}°C")
        };
        let card_el = col()
            .size(card_w, card_h)
            .padding(24.)
            .radius(14.)
            .fill(c(if is_sel { 0x15181f } else { 0x0f1115 }))
            .border(2., c(if is_sel { ORANGE } else { 0x22262e }))
            .child(
                row()
                    .w_full()
                    .h(22.)
                    .center_y()
                    .child(mono(
                        if i == 0 {
                            "T0 · LEFT NOZZLE"
                        } else {
                            "T1 · RIGHT NOZZLE"
                        },
                        15.,
                        600.,
                        if is_sel { ORANGE } else { t.oled_dim },
                    ))
                    .child(spacer())
                    .child(if is_hw_active {
                        status_dot(GREEN, "ACTIVE", 14.)
                    } else {
                        mono("STANDBY", 14., 600., t.oled_dim)
                    }),
            )
            .child(spacer())
            .child(
                row()
                    .w_full()
                    .items_baseline()
                    .gap(12.)
                    .child(mono(
                        reading,
                        76.,
                        700.,
                        if is_sel { t.oled_ink } else { 0x7e8490 },
                    ))
                    .child(mono(goal, 24., 600., t.oled_dim)),
            )
            .child(spacer())
            .child(
                el().size(card_w - 48., 12.)
                    .radius(4.)
                    .fill(c(0x1d2026))
                    .child(
                        el().key(format!("fil-bar-{i}"))
                            .size((card_w - 48.) * pct, 12.)
                            .radius(4.)
                            .fill(c(if a > 180. { ORANGE } else { 0x4b515e })),
                    ),
            );

        if !switching && ready {
            cards = cards.child(tap(card_el, format!("fil-nozzle-{i}"), move |s| {
                if s.status.busy
                    || !s.status.ready()
                    || (s.status.xyz.is_some() && s.tool != s.status.tool)
                {
                    return;
                }
                s.tool = i;
                if s.status.tool != i && s.status.xyz.is_some() {
                    s.send(Command::Switch(i));
                }
            }));
        } else {
            cards = cards.child(card_el);
        }
    }

    let bed_actual = st.actual[2];
    let bed_target = st.targets[2];
    let bed_reading = if st.connected {
        format!("{bed_actual:.0}°")
    } else {
        "—".into()
    };
    let bed_goal = if bed_target == 0 {
        "/ Off".into()
    } else {
        format!("/ {bed_target}°C")
    };
    let bed_strip = row()
        .w_full()
        .h(54.)
        .padding(14.)
        .radius(12.)
        .fill(c(t.oled_card))
        .border(1., c(t.oled_line))
        .center_y()
        .gap(12.)
        .child(icon(
            "M4 18h16M6 14h12M8 9c0-1.5 1-2 1-3.5M12 9c0-1.5 1-2 1-3.5M16 9c0-1.5 1-2 1-3.5",
            20.,
            GREEN,
        ))
        .child(mono(
            if st.whole {
                "HEATED BED · WHOLE"
            } else {
                "HEATED BED · INNER"
            },
            14.,
            600.,
            GREEN,
        ))
        .child(spacer())
        .child(
            row()
                .items_baseline()
                .gap(8.)
                .child(mono(bed_reading, 20., 700., GREEN))
                .child(mono(bed_goal, 16., 600., t.oled_dim)),
        )
        .child(icon(
            "M12 20h9M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4Z",
            16.,
            GREEN,
        ));
    let bed_el = if ready {
        tap(bed_strip, "fil-bed", |s| s.edit_target(2))
    } else {
        bed_strip
    };

    let top = oled(t, w, oled_h)
        .gap(14.)
        .child(
            row()
                .w_full()
                .child(mono("DUAL EXTRUDER", 15., 600., t.oled_dim))
                .child(spacer())
                .child(mono(
                    status_text,
                    14.,
                    600.,
                    if can_feed { GREEN } else { ORANGE },
                )),
        )
        .child(cards)
        .child(oled_rule(t))
        .child(bed_el);

    // Aligned 50/50 split directly matching T0 / T1 cards above
    let half_w = (w - 14.) / 2.;
    let btn_w = (half_w - 14.) / 2.;
    let tool_name = if tool == 0 {
        "Left nozzle"
    } else {
        "Right nozzle"
    };

    let make_action = |id: &str,
                       ornament: El,
                       title_txt: &str,
                       sub_txt: String,
                       mono_sub: bool,
                       style: KeyStyle,
                       enabled: bool,
                       action: Box<dyn Fn(&mut State)>|
     -> El {
        let (_, _, _, ink, sub_ink) = style.colors(t, enabled);
        let sub_el = if mono_sub {
            mono(sub_txt, 15., 600., sub_ink)
        } else {
            label(sub_txt, 16., 600., sub_ink)
        };
        let box_el = key_box(
            t,
            btn_w,
            deck_h,
            style,
            enabled,
            col()
                .padding(20.)
                .child(ornament)
                .child(spacer())
                .child(label(title_txt, 28., 800., ink))
                .child(sub_el.w(btn_w - 40.).elide_middle()),
        );
        if enabled {
            tap(box_el, id, move |s| action(s))
        } else {
            box_el
        }
    };

    let (_, _, _, h_ink, _) = KeyStyle::Orange.colors(t, ready);
    let (_, _, _, l_ink, _) = KeyStyle::Green.colors(t, can_feed);
    let (_, _, _, u_ink, _) = KeyStyle::Normal.colors(t, can_feed);

    let left_pair = row()
        .size(half_w, deck_h)
        .gap(14.)
        .child(make_action(
            "fil-heat",
            ring(h_ink),
            if target > 0 { "Set temp" } else { "Heat" },
            if target > 0 {
                format!("{tool_name} · {target}°")
            } else {
                format!("{tool_name} · Off")
            },
            true,
            KeyStyle::Orange,
            ready,
            Box::new(move |s| s.edit_target(tool)),
        ))
        .child(make_action(
            "fil-cool",
            dot(if target > 0 && ready { BLUE } else { 0x6c727f }),
            "Cooldown",
            "Heater off".into(),
            false,
            KeyStyle::Dark,
            ready && target > 0,
            Box::new(move |s| {
                s.send(Command::Target {
                    heater: tool,
                    celsius: 0,
                });
            }),
        ));

    let right_pair = row()
        .size(half_w, deck_h)
        .gap(14.)
        .child(make_action(
            "fil-load",
            ring(l_ink),
            "Load",
            "Feed filament".into(),
            false,
            KeyStyle::Green,
            can_feed,
            Box::new(move |s| s.send(Command::Feed { tool, unload: false })),
        ))
        .child(make_action(
            "fil-unload",
            ring(u_ink),
            "Unload",
            "Retract filament".into(),
            false,
            KeyStyle::Normal,
            can_feed,
            Box::new(move |s| s.send(Command::Feed { tool, unload: true })),
        ));

    col()
        .size(w, h)
        .gap(14.)
        .child(top)
        .child(row().size(w, deck_h).gap(14.).child(left_pair).child(right_pair))
}
