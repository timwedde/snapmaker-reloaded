use super::*;
use crate::machine::Mesh;

fn centered(child: El) -> El {
    row().w_full().grow(1.).center().child(child)
}

fn nozzles(phase: Phase, width: f32) -> El {
    let mut shape = Shape::new().view_box(320., 270.).line(
        [22., 236.],
        [298., 236.],
        8.,
        LineCap::Round,
        c(0x647391),
    );
    for (i, x) in [45., 170.].into_iter().enumerate() {
        let measured = phase == Phase::ZReady || (phase == Phase::MeasuringRight && i == 0);
        let active = !measured && (phase == Phase::MeasuringRight) == (i == 1);
        let y = if active { 40. } else { 0. };
        let ink = c(if measured {
            MINT
        } else if active {
            BLUE
        } else {
            MUTED
        });
        shape = shape
            .rounded_rect([x + 7., y + 12., 93., 78.], 8., ink)
            .rounded_rect([x, y + 98., 106., 34.], 4., ink)
            .rounded_rect([x + 43., y + 166., 20., 15.], 2., ink);
        for j in (0..42).step_by(2) {
            let d = j as f32;
            shape = shape.line(
                [x + d + 2., y + 131. + d],
                [x + 104. - d, y + 131. + d],
                4.,
                LineCap::Round,
                ink,
            );
        }
        let letter = if i == 0 {
            format!("M{} {}v30h18", x + 45., y + 36.)
        } else {
            format!(
                "M{} {}v-30h10a8 8 0 0 1 0 16h-10m10 0l10 14",
                x + 44.,
                y + 66.
            )
        };
        shape = shape.stroke_svg(
            &letter,
            5.,
            LineCap::Round,
            c(if active { WHITE } else { BG }),
        );
    }
    canvas(shape).size(width, width * 270. / 320.)
}

fn choices(s: &State, w: f32, h: f32) -> El {
    let width = (w - 68.) / 2.;
    let inner = width - 48.;
    let ready = s.status.ready();
    let pane = || {
        col()
            .size(width, h - 112.)
            .padding(24.)
            .gap(14.)
            .radius(16.)
            .fill(c(BG))
    };
    let actions = row()
        .gap(12.)
        .child(button(
            "setup-level",
            "Set up leveling",
            inner - 176.,
            76.,
            SELECTED,
            !s.status.busy,
            |s| s.setup = true,
        ))
        .child(button(
            "view-mesh",
            "View mesh",
            164.,
            76.,
            SELECTED,
            ready,
            |s| {
                s.surface = false;
                s.send(Command::ReadMesh);
            },
        ));
    let bed = pane()
        .child(centered(grid(5, 5, 184., &[], None)))
        .child(label("Heated bed leveling", 28., 700., WHITE))
        .child(label(
            "Level the bed, then calibrate both nozzles.",
            20.,
            500.,
            MUTED,
        ))
        .child(actions);
    let z = pane()
        .child(centered(nozzles(Phase::Idle, 240.)))
        .child(label("Z offset calibration", 28., 700., WHITE))
        .child(label(
            "Calibrate both nozzles using the saved mesh.",
            20.,
            500.,
            MUTED,
        ))
        .child(button(
            "auto-z",
            "Start automatic calibration",
            inner,
            76.,
            SELECTED,
            ready,
            |s| {
                s.send(Command::CalibrateZ);
            },
        ));
    row().size(w, h).child(
        card(w, h)
            .gap(20.)
            .child(label("Calibrate", 34., 750., WHITE))
            .child(row().gap(20.).child(bed).child(z)),
    )
}

struct Heights<'a> {
    mesh: &'a Mesh,
    low: f32,
    high: f32,
}

impl Heights<'_> {
    fn color(&self, value: f32) -> u32 {
        let t = (value - (self.low + self.high) * 0.5) / (self.high - self.low).max(0.001);
        let end = if t < 0. {
            [115., 171., 255.]
        } else {
            [255., 210., 120.]
        };
        [105., 223., 206.]
            .into_iter()
            .zip(end)
            .fold(0, |rgb, (a, b)| {
                (rgb << 8) | (a + (b - a) * t.abs() * 2.).round() as u32
            })
    }

    fn surface(&self) -> El {
        let Mesh { nx, ny, heights } = self.mesh;
        // Front row is Y=0. Scale relief independently from the bed footprint.
        let project = |i: usize| {
            let x = (i % nx) as f32 / (nx - 1) as f32;
            let y = 1. - (i / nx) as f32 / (ny - 1) as f32;
            let z = (heights[i] - self.low) / (self.high - self.low).max(0.05);
            [310. + (x - y) * 275., 160. + (x + y) * 140. - z * 120.]
        };
        let mut shape = Shape::new().view_box(620., 500.).stroke_svg(
            "M35 335L310 195L585 335L310 475Z",
            3.,
            LineCap::Round,
            c(RAISED),
        );
        for (i, &height) in heights.iter().enumerate() {
            let p = project(i);
            let ink = c(self.color(height));
            for j in [i + 1, i + nx] {
                if j >= heights.len() || (j == i + 1 && j % nx == 0) {
                    continue;
                }
                let q = project(j);
                let mid = [(p[0] + q[0]) / 2., (p[1] + q[1]) / 2.];
                shape = shape.line(p, mid, 4., LineCap::Round, ink).line(
                    mid,
                    q,
                    4.,
                    LineCap::Round,
                    c(self.color(heights[j])),
                );
            }
            shape = shape.rounded_rect([p[0] - 6., p[1] - 6., 12., 12.], 6., ink);
        }
        canvas(shape).size(620., 500.)
    }
}

fn grid(nx: usize, ny: usize, size: f32, points: &[usize], data: Option<&Heights>) -> El {
    let gap = if size < 200. { 4. } else { 6. };
    let side = (size - 16. + gap) / nx.max(ny) as f32 - gap;
    let mut board = col().padding(8.).gap(gap).radius(14.).fill(c(0x0b111c));
    for y in (0..ny).rev() {
        let mut line = row().gap(gap);
        for x in 0..nx {
            let i = y * nx + x;
            let (bg, content) = if let Some(data) = data {
                let v = data.mesh.heights[i];
                let value = format!("{v:.3}");
                let font = (side * 1.52 / value.len() as f32).min(28.);
                (data.color(v), label(value, font, 650., BG))
            } else if points.contains(&i) {
                (MINT, icon("M5 12L10 17L20 7", 28., BG))
            } else {
                (0x23334c, el().size(8., 8.).radius(4.).fill(c(0x7390bd)))
            };
            line = line.child(
                row()
                    .size(side, side)
                    .center()
                    .radius((side / 7.).min(12.))
                    .fill(c(bg))
                    .child(content),
            );
        }
        board = board.child(line);
    }
    board
}

fn stat(name: &str, value: impl Into<String>, ink: u32) -> El {
    row()
        .w_full()
        .h(80.)
        .center_y()
        .padding(18.)
        .radius(16.)
        .fill(c(RAISED))
        .child(label(name, 22., 600., WHITE))
        .child(spacer())
        .child(label(value, 22., 650., ink))
}

fn save_actions(width: f32, text: &str, enabled: bool) -> El {
    row()
        .gap(16.)
        .child(button(
            "discard",
            "Discard",
            158.,
            76.,
            RAISED,
            enabled,
            |s| {
                s.send(Command::Cancel);
            },
        ))
        .child(button(
            "save-cal",
            text,
            width - 174.,
            76.,
            BLUE,
            enabled,
            |s| {
                s.send(Command::Save);
            },
        ))
}

pub(super) fn calibrate(s: &State, w: f32, h: f32) -> El {
    let st = &s.status;
    let ready = st.ready();
    let left_w = 700.;
    let right_w = w - left_w - 16.;
    let inner = right_w - 48.;
    let mut left = card(left_w, h);
    let mut right = card(right_w, h).gap(20.);
    let stop = |text: &str| {
        button("stop-cal", text, inner, 76., RED, st.connected, |s| {
            s.send(Command::Cancel);
        })
    };
    match st.phase {
        Phase::Idle if !s.setup => return choices(s, w, h),
        Phase::Idle | Phase::BedHeating | Phase::Probing => {
            let setup = st.phase == Phase::Idle;
            let n = if setup || st.grid == 0 {
                s.grid
            } else {
                st.grid
            };
            left = left
                .child(label("Heated bed leveling", 30., 700., WHITE))
                .child(centered(grid(
                    n,
                    n,
                    586.,
                    if setup { &[] } else { &st.points },
                    None,
                )));
            if setup {
                let mut grids = row().gap(10.);
                for n in [3, 5, 9] {
                    grids = grids.child(button(
                        format!("grid-{n}"),
                        format!("{n} × {n}"),
                        (inner - 20.) / 3.,
                        72.,
                        if n == s.grid { BLUE } else { RAISED },
                        true,
                        move |s| s.grid = n,
                    ));
                }
                let mut temps = row().gap(10.);
                for t in [50, 60, 70, 80] {
                    temps = temps.child(button(
                        format!("level-{t}"),
                        format!("{t} °C"),
                        (inner - 30.) / 4.,
                        72.,
                        if t == s.bed_temp { BLUE } else { RAISED },
                        true,
                        move |s| s.bed_temp = t,
                    ));
                }
                right = right
                    .child(label("Probe grid", 28., 700., WHITE))
                    .child(grids)
                    .child(el().w_full().h(1.).fill(c(RAISED)))
                    .child(label("Bed temperature", 26., 700., WHITE))
                    .child(temps)
                    .child(stat("Left nozzle", "150 °C", WHITE))
                    .child(spacer())
                    .child(
                        row()
                            .gap(16.)
                            .child(button("level-back", "Back", 140., 76., RAISED, true, |s| {
                                s.setup = false
                            }))
                            .child(button(
                                "start-level",
                                "Heat & level bed",
                                inner - 156.,
                                76.,
                                BLUE,
                                ready,
                                |s| {
                                    s.setup = false;
                                    s.surface = false;
                                    s.send(Command::Level {
                                        grid: s.grid,
                                        celsius: s.bed_temp,
                                    });
                                },
                            )),
                    );
            } else {
                if st.phase == Phase::BedHeating {
                    right = right
                        .child(label("Heating", 34., 700., WHITE))
                        .child(stat(
                            "Bed",
                            format!(
                                "{:.0} / {} °C",
                                st.actual[2],
                                if st.targets[2] == 0 {
                                    s.bed_temp
                                } else {
                                    st.targets[2]
                                }
                            ),
                            ACCENT,
                        ))
                        .child(stat(
                            "Left nozzle",
                            format!("{:.0} / 150 °C", st.actual[0]),
                            ACCENT,
                        ));
                } else {
                    right = right.child(label("Probing", 34., 700., WHITE)).child(label(
                        format!("{} of {} points measured", st.points.len(), n * n),
                        24.,
                        550.,
                        MUTED,
                    ));
                }
                right = right.child(spacer()).child(stop("Stop leveling"));
            }
        }
        Phase::MeasuringLeft | Phase::MeasuringRight | Phase::ZReady => {
            let done = st.phase == Phase::ZReady;
            let current = if done {
                2
            } else if st.phase == Phase::MeasuringRight {
                1
            } else {
                0
            };
            left = left
                .child(label("Z offset calibration", 30., 700., WHITE))
                .child(centered(nozzles(st.phase, 440.)));
            right = right
                .child(label("Automatic calibration", 22., 600., MUTED))
                .child(label(
                    [
                        "Measuring left nozzle",
                        "Measuring right nozzle",
                        "Calibration complete",
                    ][current],
                    32.,
                    700.,
                    WHITE,
                ));
            for (i, name) in ["Left nozzle", "Right nozzle"].into_iter().enumerate() {
                let (state, ink) = if i < current {
                    ("Measured", MINT)
                } else if i == current {
                    ("Measuring…", ACCENT)
                } else {
                    ("Waiting", MUTED)
                };
                right = right.child(stat(name, state, ink));
            }
            right = right.child(spacer()).child(if done {
                save_actions(inner, "Save Z offsets", ready)
            } else {
                stop("Cancel after current measurement")
            });
        }
        Phase::MeshReady | Phase::SavedMesh => {
            let saved = st.phase == Phase::SavedMesh;
            let mesh = st.mesh.as_ref().filter(|m| {
                m.nx > 1
                    && m.ny > 1
                    && m.heights.len() == m.nx * m.ny
                    && m.heights.iter().all(|v| v.is_finite())
            });
            let mut header = row()
                .w_full()
                .center_y()
                .gap(10.)
                .child(label("Bed mesh", 30., 700., WHITE))
                .child(spacer());
            right = right.child(label(
                if saved {
                    "Saved mesh"
                } else {
                    "Leveling complete"
                },
                32.,
                700.,
                WHITE,
            ));
            if let Some(m) = mesh {
                for (surface, text) in [(false, "Heights"), (true, "3D")] {
                    header = header.child(button(
                        format!("mesh-{text}"),
                        text,
                        130.,
                        64.,
                        if surface == s.surface { BLUE } else { RAISED },
                        true,
                        move |s| s.surface = surface,
                    ));
                }
                let low = m.heights.iter().copied().fold(f32::INFINITY, f32::min);
                let high = m.heights.iter().copied().fold(f32::NEG_INFINITY, f32::max);
                let data = Heights { mesh: m, low, high };
                left = left
                    .child(header)
                    .child(centered(if s.surface {
                        data.surface()
                    } else {
                        grid(m.nx, m.ny, 580., &[], Some(&data))
                    }))
                    .child(
                        row()
                            .w_full()
                            .child(label(
                                format!("{} × {} points · mm", m.nx, m.ny),
                                20.,
                                550.,
                                MUTED,
                            ))
                            .child(spacer())
                            .child(label(
                                if s.surface {
                                    "Height exaggerated"
                                } else {
                                    "Front edge ↓"
                                },
                                20.,
                                550.,
                                MUTED,
                            )),
                    );
                right = right
                    .child(stat("Height range", format!("{:.3} mm", high - low), WHITE))
                    .child(stat("Lowest", format!("{low:.3} mm"), data.color(low)))
                    .child(stat("Highest", format!("{high:.3} mm"), data.color(high)));
            } else {
                left =
                    left.child(header)
                        .child(centered(label("Mesh unavailable", 26., 600., MUTED)));
            }
            right = right.child(spacer()).child(if saved {
                button("mesh-back", "Back", inner, 76., RAISED, ready, |s| {
                    s.send(Command::Finish);
                })
            } else if mesh.is_some() {
                save_actions(inner, "Save mesh & calibrate Z", ready)
            } else {
                stop("Discard")
            });
        }
        Phase::Unconfirmed => {
            return card(w, h)
                .center()
                .gap(20.)
                .child(label("Calibration exit unconfirmed", 34., 700., WHITE))
                .child(label(
                    "Check the printer before restarting the panel.",
                    23.,
                    500.,
                    MUTED,
                ));
        }
        Phase::Saving | Phase::Cancelling => {
            return row().size(w, h).child(card(w, h).center().child(label(
                if st.phase == Phase::Saving {
                    "Saving calibration…"
                } else {
                    "Stopping calibration…"
                },
                34.,
                700.,
                WHITE,
            )));
        }
        _ => return choices(s, w, h),
    }
    row().size(w, h).gap(16.).child(left).child(right)
}
