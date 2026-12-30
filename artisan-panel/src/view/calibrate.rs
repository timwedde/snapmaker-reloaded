use super::*;
use crate::machine::{Command, Mesh, Phase};

fn centered(child: El) -> El {
    row().w_full().grow(1.).center().child(child)
}

fn nozzles(phase: Phase, width: f32) -> El {
    let mut shape = Shape::new().view_box(320., 260.).line(
        [22., 228.],
        [298., 228.],
        8.,
        LineCap::Round,
        c(0x3a404d),
    );
    for (i, x) in [45., 170.].into_iter().enumerate() {
        let measured = phase == Phase::ZReady || (phase == Phase::MeasuringRight && i == 0);
        let active = (phase == Phase::MeasuringLeft && i == 0)
            || (phase == Phase::MeasuringRight && i == 1);
        let y = if active { 34. } else { 0. };
        let ink = c(if measured {
            GREEN
        } else if active {
            ORANGE
        } else {
            0x444a57
        });
        shape = shape
            .rounded_rect([x + 7., y + 12., 93., 74.], 8., ink)
            .rounded_rect([x, y + 94., 106., 32.], 4., ink)
            .rounded_rect([x + 43., y + 160., 20., 14.], 2., ink);
        for j in (0..40).step_by(2) {
            let d = j as f32;
            shape = shape.line(
                [x + d + 2., y + 126. + d],
                [x + 104. - d, y + 126. + d],
                4.,
                LineCap::Round,
                ink,
            );
        }
        let letter = if i == 0 {
            format!("M{} {}v30h18", x + 45., y + 34.)
        } else {
            format!(
                "M{} {}v-30h10a8 8 0 0 1 0 16h-10m10 0l10 14",
                x + 44.,
                y + 64.
            )
        };
        shape = shape.stroke_svg(&letter, 5., LineCap::Round, c(0x0b0c0e));
    }
    canvas(shape).size(width, width * 260. / 320.)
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
            [38., 132., 255.]
        } else {
            [255., 85., 25.]
        };
        [20., 184., 118.]
            .into_iter()
            .zip(end)
            .fold(0, |rgb, (a, b)| {
                (rgb << 8) | (a + (b - a) * t.abs() * 2.).clamp(0., 255.).round() as u32
            })
    }

    fn surface(&self) -> El {
        let Mesh { nx, ny, heights } = self.mesh;
        let project = |x: usize, y: usize| {
            let i = y * nx + x;
            let fx = x as f32 / (nx - 1) as f32;
            let fy = 1. - y as f32 / (ny - 1) as f32;
            let z = (heights[i] - self.low) / (self.high - self.low).max(0.05);
            [310. + (fx - fy) * 250., 160. + (fx + fy) * 130. - z * 110.]
        };
        let mut shape = Shape::new()
            .view_box(620., 470.)
            .fill(
                [[60., 290.], [310., 160.], [560., 290.], [310., 420.]],
                c(0x12141a),
            )
            .stroke_svg(
                "M60 290L310 160L560 290L310 420Z",
                2.5,
                LineCap::Round,
                c(0x3a404d),
            );
        for y in (0..ny - 1).rev() {
            for x in 0..nx - 1 {
                let avg = (heights[y * nx + x]
                    + heights[y * nx + x + 1]
                    + heights[(y + 1) * nx + x + 1]
                    + heights[(y + 1) * nx + x])
                    * 0.25;
                let quad = [
                    project(x, y),
                    project(x + 1, y),
                    project(x + 1, y + 1),
                    project(x, y + 1),
                ];
                shape = shape
                    .fill(quad, c(self.color(avg)))
                    .stroke([quad[0], quad[1], quad[2], quad[3], quad[0]], 1.6, c(0x0b0c0e));
            }
        }
        canvas(shape).size(620., 470.)
    }
}

fn grid(nx: usize, ny: usize, size: f32, points: &[usize], data: Option<&Heights>) -> El {
    let gap = if size < 260. { 4. } else { 5. };
    let side = (size - 16. + gap) / nx.max(ny) as f32 - gap;
    let mut board = col()
        .padding(8.)
        .gap(gap)
        .radius(12.)
        .fill(c(0x14171c))
        .border(1., c(0x2a2e38));
    for y in (0..ny).rev() {
        let mut line = row().gap(gap);
        for x in 0..nx {
            let i = y * nx + x;
            let (bg, content) = if let Some(data) = data {
                let v = data.mesh.heights[i];
                let value = format!("{v:.3}");
                let font = (side * 1.48 / value.len() as f32).min(24.);
                (data.color(v), label(value, font, 700., 0x0b0c0e))
            } else if points.contains(&i) {
                (GREEN, icon("M5 12L10 17L20 7", 24., 0x0b0c0e))
            } else {
                (0x1f232c, el().size(7., 7.).radius(3.5).fill(c(0x5e6573)))
            };
            line = line.child(
                row()
                    .size(side, side)
                    .center()
                    .radius((side / 8.).min(8.))
                    .fill(c(bg))
                    .child(content),
            );
        }
        board = board.child(line);
    }
    board
}

fn choice_action(
    t: Theme,
    id: impl Into<String>,
    title: impl Into<String>,
    subtitle: impl Into<String>,
    w: f32,
    h: f32,
    style: KeyStyle,
    enabled: bool,
    action: impl Fn(&mut State) + 'static,
) -> El {
    let (_, _, _, ink, sub_ink) = style.colors(t, enabled);
    let box_el = key_box(
        t,
        w,
        h,
        style,
        enabled,
        col()
            .w_full()
            .h_full()
            .padding(20.)
            .gap(4.)
            .child(spacer())
            .child(label(title, 23., 800., ink))
            .child(label(subtitle, 15., 600., sub_ink))
            .child(spacer()),
    );
    if enabled {
        tap(box_el, id, action)
    } else {
        box_el
    }
}

fn choices(s: &State, t: Theme, w: f32, h: f32) -> El {
    let col_w = (w - 14.) / 2.;
    let oled_h = h - 112. - 14.;
    let ready = s.status.ready();

    let bed = col()
        .size(col_w, h)
        .gap(14.)
        .child(
            oled(t, col_w, oled_h)
                .gap(12.)
                .child(
                    row()
                        .w_full()
                        .child(mono("BED LEVELING + AUTO Z", 14., 600., t.oled_dim))
                        .child(spacer())
                        .child(mono(format!("{}×{}", s.grid, s.grid), 14., 600., t.oled_dim)),
                )
                .child(centered(grid(5, 5, 240., &[], None)))
                .child(
                    col()
                        .gap(4.)
                        .child(label("Heated bed leveling", 28., 750., t.oled_ink))
                        .child(mono(
                            "PROBES MESH, THEN CALIBRATES Z OFFSET",
                            13.,
                            600.,
                            t.oled_dim,
                        )),
                ),
        )
        .child(
            row()
                .size(col_w, 112.)
                .gap(12.)
                .child(choice_action(
                    t,
                    "setup-level",
                    "Set up leveling",
                    "Grid, bed temp & auto Z",
                    col_w - 186. - 12.,
                    112.,
                    KeyStyle::Green,
                    !s.status.busy,
                    |s| s.setup = true,
                ))
                .child(choice_action(
                    t,
                    "view-mesh",
                    "View mesh",
                    "Saved",
                    186.,
                    112.,
                    KeyStyle::Dark,
                    ready,
                    |s| {
                        s.surface = false;
                        s.send(Command::ReadMesh);
                    },
                )),
        );

    let z = col()
        .size(col_w, h)
        .gap(14.)
        .child(
            oled(t, col_w, oled_h)
                .gap(12.)
                .child(
                    row()
                        .w_full()
                        .child(mono("DUAL NOZZLE Z", 14., 600., t.oled_dim))
                        .child(spacer())
                        .child(mono("READY", 14., 600., GREEN)),
                )
                .child(centered(nozzles(Phase::Idle, 240.)))
                .child(
                    col()
                        .gap(4.)
                        .child(label("Z offset calibration", 28., 750., t.oled_ink))
                        .child(mono(
                            "MEASURE BOTH NOZZLES AUTOMATICALLY",
                            13.,
                            600.,
                            t.oled_dim,
                        )),
                ),
        )
        .child(choice_action(
            t,
            "auto-z",
            "Start automatic calibration",
            "Left & right nozzles",
            col_w,
            112.,
            KeyStyle::Blue,
            ready,
            |s| s.send(Command::CalibrateZ),
        ));

    row().size(w, h).gap(14.).child(bed).child(z)
}

fn save_actions(t: Theme, width: f32, text: &str, enabled: bool) -> El {
    row()
        .size(width, 120.)
        .gap(12.)
        .child(key_button(
            t,
            "discard",
            "Discard",
            160.,
            120.,
            KeyStyle::Normal,
            enabled,
            |s| s.send(Command::Cancel),
        ))
        .child(key_button(
            t,
            "save-cal",
            text,
            width - 172.,
            120.,
            KeyStyle::Green,
            enabled,
            |s| s.send(Command::Save),
        ))
}

pub(super) fn calibrate(s: &State, t: Theme, w: f32, h: f32) -> El {
    let st = &s.status;
    let ready = st.ready();
    let right_w = 454.;
    let left_w = w - right_w - 14.;

    match st.phase {
        Phase::Idle if !s.setup => choices(s, t, w, h),
        Phase::Idle | Phase::BedHeating | Phase::Probing => {
            let setup = st.phase == Phase::Idle;
            let n = if setup || st.grid == 0 {
                s.grid
            } else {
                st.grid
            };
            let left = oled(t, left_w, h)
                .gap(14.)
                .child(
                    row()
                        .w_full()
                        .child(label(
                            if setup {
                                "HEATED BED LEVELING"
                            } else {
                                "STEP 1/2 · BED LEVELING"
                            },
                            16.,
                            700.,
                            t.oled_dim,
                        ))
                        .child(spacer())
                        .child(label(format!("{n} × {n}"), 16., 700., t.oled_dim)),
                )
                .child(centered(grid(
                    n,
                    n,
                    470.,
                    if setup { &[] } else { &st.points },
                    None,
                )))
                .child(label(
                    if setup {
                        "AUTO Z CALIBRATION RUNS AFTER SAVING MESH".into()
                    } else if st.phase == Phase::BedHeating {
                        format!("HEATING BED TO {} °C · LEFT NOZZLE 150 °C", s.bed_temp)
                    } else {
                        format!("PROBING {} OF {} POINTS", st.points.len(), n * n)
                    },
                    16.,
                    650.,
                    t.oled_dim,
                ));

            let right = if setup {
                let g_w = (right_w - 24.) / 3.;
                let mut grids = row().size(right_w, 102.).gap(12.);
                for g in [3, 5, 9] {
                    grids = grids.child(key_button(
                        t,
                        format!("grid-{g}"),
                        format!("{g} × {g}"),
                        g_w,
                        102.,
                        if g == s.grid {
                            KeyStyle::Pressed
                        } else {
                            KeyStyle::Normal
                        },
                        true,
                        move |s| s.set_grid(g),
                    ));
                }
                let t_w = (right_w - 30.) / 4.;
                let mut temps = row().size(right_w, 102.).gap(10.);
                for deg in [50, 60, 70, 80] {
                    temps = temps.child(key_button(
                        t,
                        format!("level-{deg}"),
                        format!("{deg}°"),
                        t_w,
                        102.,
                        if deg == s.bed_temp {
                            KeyStyle::Pressed
                        } else {
                            KeyStyle::Normal
                        },
                        true,
                        move |s| s.set_bed_temp(deg),
                    ));
                }
                col()
                    .size(right_w, h)
                    .gap(14.)
                    .child(label("PROBE GRID", 15., 700., t.dim))
                    .child(grids)
                    .child(label("BED TEMPERATURE", 15., 700., t.dim))
                    .child(temps)
                    .child(
                        oled(t, right_w, 78.)
                            .padding(18.)
                            .child(
                                row()
                                    .w_full()
                                    .center_y()
                                    .child(label("LEFT NOZZLE", 15., 700., t.oled_dim))
                                    .child(spacer())
                                    .child(label("150 °C", 22., 800., ORANGE)),
                            ),
                    )
                    .child(spacer())
                    .child(
                        row()
                            .size(right_w, 120.)
                            .gap(12.)
                            .child(key_button(
                                t,
                                "level-back",
                                "Back",
                                144.,
                                120.,
                                KeyStyle::Normal,
                                true,
                                |s| s.setup = false,
                            ))
                            .child(key_button(
                                t,
                                "start-level",
                                "Heat & level bed",
                                right_w - 156.,
                                120.,
                                KeyStyle::Orange,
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
                    )
            } else {
                let mut status_oled = oled(t, right_w, h - 120. - 14.)
                    .gap(16.)
                    .child(
                        row()
                            .w_full()
                            .child(label(
                                if st.phase == Phase::BedHeating {
                                    "● HEATING"
                                } else {
                                    "● PROBING"
                                },
                                16.,
                                750.,
                                ORANGE,
                            ))
                            .child(spacer())
                            .child(label("STEP 1/2", 15., 700., t.oled_dim)),
                    )
                    .child(oled_rule(t));
                if st.phase == Phase::BedHeating {
                    let bed_tgt = if st.targets[2] == 0 {
                        s.bed_temp
                    } else {
                        st.targets[2]
                    };
                    status_oled = status_oled
                        .child(label("Warming up…", 32., 800., t.oled_ink))
                        .child(
                            row()
                                .w_full()
                                .h(64.)
                                .padding(16.)
                                .radius(12.)
                                .center_y()
                                .fill(c(t.oled_card))
                                .child(label("Bed", 21., 700., t.oled_ink))
                                .child(spacer())
                                .child(label(
                                    format!("{:.0} / {bed_tgt} °C", st.actual[2]),
                                    21.,
                                    750.,
                                    GREEN,
                                )),
                        )
                        .child(
                            row()
                                .w_full()
                                .h(64.)
                                .padding(16.)
                                .radius(12.)
                                .center_y()
                                .fill(c(t.oled_card))
                                .child(label("Left nozzle", 21., 700., t.oled_ink))
                                .child(spacer())
                                .child(label(
                                    format!("{:.0} / 150 °C", st.actual[0]),
                                    21.,
                                    750.,
                                    ORANGE,
                                )),
                        );
                } else {
                    status_oled = status_oled
                        .child(label("Measuring bed…", 32., 800., t.oled_ink))
                        .child(label(
                            format!("{} of {} points measured", st.points.len(), n * n),
                            20.,
                            600.,
                            t.oled_dim,
                        ));
                }
                col()
                    .size(right_w, h)
                    .gap(14.)
                    .child(status_oled)
                    .child(key_button(
                        t,
                        "stop-cal",
                        "Stop leveling",
                        right_w,
                        120.,
                        KeyStyle::Danger,
                        st.connected,
                        |s| s.send(Command::Cancel),
                    ))
            };
            row().size(w, h).gap(14.).child(left).child(right)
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
            let left = oled(t, left_w, h)
                .gap(14.)
                .child(
                    row()
                        .w_full()
                        .child(label("AUTOMATIC Z CALIBRATION", 16., 700., t.oled_dim))
                        .child(spacer())
                        .child(label("DUAL FDM", 15., 700., t.oled_dim)),
                )
                .child(centered(nozzles(st.phase, 360.)))
                .child(label(
                    [
                        "● MEASURING LEFT NOZZLE…",
                        "● MEASURING RIGHT NOZZLE…",
                        "● BOTH NOZZLES MEASURED",
                    ][current],
                    18.,
                    700.,
                    if done { GREEN } else { ORANGE },
                ));

            let mut status_oled = oled(t, right_w, h - 120. - 14.)
                .gap(16.)
                .child(
                    row()
                        .w_full()
                        .child(label("STATUS", 15., 700., t.oled_dim))
                        .child(spacer())
                        .child(label(
                            if done { "DONE" } else { "RUNNING" },
                            15.,
                            700.,
                            if done { GREEN } else { ORANGE },
                        )),
                )
                .child(oled_rule(t));
            for (i, name) in ["Left nozzle", "Right nozzle"].into_iter().enumerate() {
                let (state_txt, ink) = if i < current {
                    ("MEASURED ✓", GREEN)
                } else if i == current {
                    ("MEASURING…", ORANGE)
                } else {
                    ("WAITING", t.oled_dim)
                };
                status_oled = status_oled.child(
                    row()
                        .w_full()
                        .h(68.)
                        .padding(18.)
                        .radius(12.)
                        .center_y()
                        .fill(c(t.oled_card))
                        .child(label(name, 22., 700., t.oled_ink))
                        .child(spacer())
                        .child(label(state_txt, 17., 700., ink)),
                );
            }
            let right = col()
                .size(right_w, h)
                .gap(14.)
                .child(status_oled)
                .child(if done {
                    save_actions(t, right_w, "Save calibration", ready)
                } else {
                    key_button(
                        t,
                        "stop-z",
                        "Cancel after step",
                        right_w,
                        120.,
                        KeyStyle::Danger,
                        st.connected,
                        |s| s.send(Command::Cancel),
                    )
                });
            row().size(w, h).gap(14.).child(left).child(right)
        }
        Phase::MeshReady | Phase::SavedMesh => {
            let saved = st.phase == Phase::SavedMesh;
            let mesh = st.mesh.as_ref().filter(|m| {
                m.nx > 1
                    && m.ny > 1
                    && m.heights.len() == m.nx * m.ny
                    && m.heights.iter().all(|v| v.is_finite())
            });
            let mut left = oled(t, left_w, h).gap(12.);
            let mut right = col().size(right_w, h).gap(14.);

            if let Some(m) = mesh {
                let low = m.heights.iter().copied().fold(f32::INFINITY, f32::min);
                let high = m.heights.iter().copied().fold(f32::NEG_INFINITY, f32::max);
                let data = Heights { mesh: m, low, high };
                left = left
                    .child(
                        row()
                            .w_full()
                            .child(label(
                                format!("BED MESH · {}×{}", m.nx, m.ny),
                                16.,
                                700.,
                                t.oled_dim,
                            ))
                            .child(spacer())
                            .child(label(format!("{} °C", s.bed_temp), 16., 700., t.oled_dim)),
                    )
                    .child(centered(if s.surface {
                        data.surface()
                    } else {
                        grid(m.nx, m.ny, 480., &[], Some(&data))
                    }))
                    .child(
                        row()
                            .w_full()
                            .child(label("UNITS: MM", 15., 650., t.oled_dim))
                            .child(spacer())
                            .child(label(
                                if s.surface {
                                    "HEIGHT EXAGGERATED"
                                } else {
                                    "FRONT EDGE ↓"
                                },
                                15.,
                                650.,
                                t.oled_dim,
                            )),
                    );

                let half = (right_w - 12.) / 2.;
                let mode_bar = row()
                    .size(right_w, 92.)
                    .gap(12.)
                    .child(key_button(
                        t,
                        "mesh-2d",
                        "Heights",
                        half,
                        92.,
                        if !s.surface {
                            KeyStyle::Pressed
                        } else {
                            KeyStyle::Normal
                        },
                        true,
                        |s| s.surface = false,
                    ))
                    .child(key_button(
                        t,
                        "mesh-3d",
                        "3D",
                        half,
                        92.,
                        if s.surface {
                            KeyStyle::Pressed
                        } else {
                            KeyStyle::Normal
                        },
                        true,
                        |s| s.surface = true,
                    ));

                let stats_oled = oled(t, right_w, h - 92. - 120. - 28.)
                    .gap(16.)
                    .child(
                        row()
                            .w_full()
                            .child(label(
                                if saved {
                                    "SAVED MESH"
                                } else {
                                    "● LEVELING COMPLETE"
                                },
                                16.,
                                750.,
                                GREEN,
                            ))
                            .child(spacer())
                            .child(label(format!("{}×{}", m.nx, m.ny), 15., 700., t.oled_dim)),
                    )
                    .child(oled_rule(t))
                    .child(
                        row()
                            .w_full()
                            .center_y()
                            .child(label("Range", 21., 600., t.oled_dim))
                            .child(spacer())
                            .child(label(format!("{:.3} mm", high - low), 30., 800., t.oled_ink)),
                    )
                    .child(oled_rule(t))
                    .child(
                        row()
                            .w_full()
                            .center_y()
                            .child(label("Lowest", 21., 600., t.oled_dim))
                            .child(spacer())
                            .child(label(format!("{low:.3} mm"), 24., 750., BLUE)),
                    )
                    .child(
                        row()
                            .w_full()
                            .center_y()
                            .child(label("Highest", 21., 600., t.oled_dim))
                            .child(spacer())
                            .child(label(format!("{high:.3} mm"), 24., 750., ORANGE)),
                    );

                right = right.child(mode_bar).child(stats_oled);
            } else {
                left = left
                    .child(label("BED MESH", 16., 700., t.oled_dim))
                    .child(centered(label("Mesh unavailable", 24., 650., t.oled_dim)));
                right = right.child(oled(t, right_w, h - 120. - 14.).child(label(
                    "No mesh data returned.",
                    20.,
                    600.,
                    t.oled_dim,
                )));
            }

            right = right.child(if saved {
                key_button(
                    t,
                    "mesh-back",
                    "Back",
                    right_w,
                    120.,
                    KeyStyle::Dark,
                    ready,
                    |s| s.send(Command::Finish),
                )
            } else if mesh.is_some() {
                save_actions(t, right_w, "Save mesh", ready)
            } else {
                key_button(
                    t,
                    "mesh-discard",
                    "Discard",
                    right_w,
                    120.,
                    KeyStyle::Danger,
                    st.connected,
                    |s| s.send(Command::Cancel),
                )
            });

            row().size(w, h).gap(14.).child(left).child(right)
        }
        Phase::Unconfirmed => oled(t, w, h)
            .center()
            .gap(18.)
            .child(label("Calibration exit unconfirmed", 34., 750., ORANGE))
            .child(label(
                "Check the printer before restarting the panel.",
                22.,
                550.,
                t.oled_dim,
            )),
        Phase::Saving | Phase::Cancelling => oled(t, w, h).center().child(label(
            if st.phase == Phase::Saving {
                "Saving calibration…"
            } else {
                "Stopping calibration…"
            },
            34.,
            750.,
            t.oled_ink,
        )),
        _ => choices(s, t, w, h),
    }
}
