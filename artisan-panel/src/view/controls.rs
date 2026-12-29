use super::*;
use crate::machine::{JOG_SPEEDS, JOG_STEPS};

fn divider() -> El {
    el().w_full().h(1.).fill(c(RAISED))
}

pub(super) fn movement(s: &State, w: f32, h: f32) -> El {
    let ready = s.status.ready();
    let homed = s.status.xyz.is_some();
    let mut position = card(392., h)
        .child(label("Move", 34., 750., WHITE))
        .child(el().h(10.))
        .child(label("Position in millimeters", 19., 500., MUTED))
        .child(el().h(20.))
        .child(divider());
    for (axis, name) in ["X", "Y", "Z"].into_iter().enumerate() {
        let value = s
            .status
            .xyz
            .map_or_else(|| "—".into(), |xyz| format!("{:.1}", xyz[axis]));
        position = position
            .child(
                row()
                    .w_full()
                    .h(96.)
                    .center_y()
                    .child(label(name, 22., 700., MUTED))
                    .child(spacer())
                    .child(label(value, 40., 700., WHITE)),
            )
            .child(divider());
    }
    position = position.child(spacer()).child(button(
        "home",
        "Home all axes",
        344.,
        76.,
        if homed { RAISED } else { BLUE },
        ready,
        |s| s.send(Command::Home),
    ));

    let width = w - 392. - 16.;
    let mut selector = row().w_full().gap(8.);
    for (i, mm) in JOG_STEPS.into_iter().enumerate() {
        selector = selector.child(button(
            format!("step-{i}"),
            format!("{mm} mm"),
            (width - 48. - 24.) / 4.,
            64.,
            if i == s.step { SELECTED } else { BG },
            true,
            move |s| s.step = i,
        ));
    }
    let mut speeds = col().gap(10.);
    for (group, name) in ["XY mm/s", "Z mm/s"].into_iter().enumerate() {
        let mut line = row()
            .gap(8.)
            .center_y()
            .child(label(name, 19., 600., MUTED).w(96.));
        for speed in JOG_SPEEDS[group] {
            line = line.child(button(
                format!("speed-{group}-{speed}"),
                speed.to_string(),
                (width - 48. - 96. - 6. * 8.) / 6.,
                64.,
                if s.jog_speed[group] == speed {
                    SELECTED
                } else {
                    BG
                },
                true,
                move |s| s.jog_speed[group] = speed,
            ));
        }
        speeds = speeds.child(line);
    }
    let step = JOG_STEPS[s.step];
    let jog = |axis, name: &str, sign: f32| {
        let size = if axis == 2 { 112. } else { 104. };
        button(
            format!("jog-{name}"),
            name,
            size,
            size,
            SELECTED,
            ready && homed,
            move |s| {
                s.send(Command::Jog {
                    axis,
                    mm: sign * step,
                    speed: s.jog_speed[usize::from(axis == 2)],
                })
            },
        )
    };
    let xy = col()
        .center()
        .gap(10.)
        .child(jog(1, "Y−", -1.))
        .child(
            row()
                .center_y()
                .gap(10.)
                .child(jog(0, "X−", -1.))
                .child(row().size(104., 104.).center().child(icon(
                    "M12 2v20M2 12h20M8 6l4-4 4 4M8 18l4 4 4-4M6 8l-4 4 4 4M18 8l4 4-4 4",
                    32.,
                    MUTED,
                )))
                .child(jog(0, "X+", 1.)),
        )
        .child(jog(1, "Y+", 1.));
    let z = col()
        .center()
        .gap(16.)
        .child(jog(2, "Z+", 1.))
        .child(label("Height", 19., 550., MUTED))
        .child(jog(2, "Z−", -1.));
    let controls = card(width, h)
        .gap(18.)
        .child(label("Jog controls", 26., 700., WHITE))
        .child(selector)
        .child(
            row()
                .w_full()
                .grow(1.)
                .center()
                .gap(48.)
                .child(xy)
                .child(el().size(1., 240.).fill(c(RAISED)))
                .child(z),
        )
        .child(speeds);
    row().size(w, h).gap(16.).child(position).child(controls)
}

fn reel() -> El {
    let disc = |x, y, d, color| el().absolute(x, y).size(d, d).radius(d / 2.).fill(c(color));
    el().size(240., 210.)
        .child(disc(90., 44., 138., 0x2342a3))
        .child(el().absolute(92., 45.).size(64., 136.).fill(c(0x5688ff)))
        .child(disc(22., 40., 148., BLUE))
        .child(disc(31., 49., 130., 0x547bff))
        .child(disc(46., 64., 100., BLUE))
        .child(disc(75., 93., 42., 0x102b7e))
        .child(
            canvas(Shape::new().view_box(240., 210.).stroke_svg(
                "M137 47Q146 10 204 18",
                6.,
                LineCap::Round,
                c(0x547bff),
            ))
            .size(240., 210.),
        )
}

pub(super) fn filament(s: &State, w: f32, h: f32) -> El {
    let tool = s.tool;
    let st = &s.status;
    let ready = st.ready();
    let active = tool == st.tool;
    let mut selector = row().w_full().gap(8.);
    for (i, name) in ["Left nozzle", "Right nozzle"].into_iter().enumerate() {
        selector = selector.child(button(
            format!("nozzle-{i}"),
            name,
            202.,
            64.,
            if tool == i { SELECTED } else { BG },
            true,
            move |s| s.tool = i,
        ));
    }
    let mut left = card(460., h)
        .gap(18.)
        .child(label("Filament", 34., 750., WHITE))
        .child(selector)
        .child(row().w_full().grow(1.).center().child(reel()))
        .child(divider());
    if !st.connected {
        left = left.child(label("Nozzle status unavailable", 19., 550., MUTED));
    } else if active {
        left = left.child(
            row()
                .w_full()
                .h(76.)
                .center()
                .gap(10.)
                .child(icon("M4 12l5 5L20 6", 24., MINT))
                .child(label("Active nozzle", 21., 650., MINT)),
        );
    } else {
        if st.xyz.is_none() {
            left = left.child(label(
                "Home all axes in Move to switch nozzles",
                18.,
                500.,
                ACCENT,
            ));
        }
        let side = if tool == 0 { "left" } else { "right" };
        left = left.child(button(
            "switch",
            format!("Switch to {side} nozzle"),
            412.,
            76.,
            BLUE,
            ready && st.xyz.is_some(),
            move |s| s.send(Command::Switch(tool)),
        ));
    }

    let actual = st.actual[tool];
    let target = st.targets[tool];
    let stable = target > 0 && (actual - f32::from(target)).abs() <= 3.;
    let can_feed = ready && active && actual > 180. && stable;
    let state = if !st.connected {
        "Offline"
    } else if target == 0 {
        "Idle"
    } else if stable {
        "At target"
    } else if actual < f32::from(target) {
        "Heating"
    } else {
        "Cooling"
    };
    let hint = if !st.connected {
        "Offline"
    } else if st.read_only {
        "Read only"
    } else if !active {
        "Nozzle inactive"
    } else if st.busy {
        "Machine busy"
    } else if can_feed {
        "Ready to feed"
    } else if actual <= 180. || target == 0 {
        "Requires > 180 °C"
    } else {
        "Waiting for target"
    };
    let width = w - 460. - 16.;
    let inner = width - 48.;
    let mut feed = row().w_full().gap(16.);
    for (name, unload) in [("Load", false), ("Unload", true)] {
        feed = feed.child(button(
            name,
            name,
            (inner - 16.) / 2.,
            76.,
            SELECTED,
            can_feed,
            move |s| s.send(Command::Feed { tool, unload }),
        ));
    }
    let reading = if st.connected {
        format!("{actual:.1}°")
    } else {
        "—".into()
    };
    let goal = if target == 0 {
        "/ Off".into()
    } else {
        format!("/ {target} °C")
    };
    let right = card(width, h)
        .gap(20.)
        .child(
            row()
                .w_full()
                .center_y()
                .child(label("Nozzle temperature", 26., 700., WHITE))
                .child(spacer())
                .child(label(state, 19., 550., MUTED)),
        )
        .child(
            row()
                .w_full()
                .grow(1.)
                .center()
                .gap(16.)
                .child(label(reading, 84., 750., WHITE))
                .child(label(goal, 26., 550., MUTED)),
        )
        .child(button(
            "nozzle-heat",
            if target == 0 {
                "Heat nozzle"
            } else {
                "Change temperature"
            },
            inner,
            76.,
            BLUE,
            ready,
            move |s| s.edit_target(tool),
        ))
        .child(divider())
        .child(
            row()
                .w_full()
                .center_y()
                .child(label("Feed filament", 22., 650., WHITE))
                .child(spacer())
                .child(label(hint, 18., 550., if can_feed { MINT } else { MUTED })),
        )
        .child(feed);
    row().size(w, h).gap(16.).child(left).child(right)
}
