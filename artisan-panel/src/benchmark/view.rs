use crate::app::{Page, SECONDS_PER_LAYER, State, TOTAL};
use crate::dashboard::{TARGETS, duration, wave};
use rune::tok::{TextStyle, motion};
use rune::{
    Color, Cx, El, LineCap, ScrollSpec, Shape, Tx, canvas, canvas_with_live, col, el, row, spacer,
    text,
};

const WHITE: u32 = 0xf2f6f7;
const MUTED: u32 = 0x9daeb6;
const MINT: u32 = 0x65e1be;
const PANEL: u32 = 0x192329;
const RAISED: u32 = 0x29373f;
const BG: u32 = 0x0d151a;
const GOLD: u32 = 0xffbd73;
const NOZZLE: &str = "M5 3H19V12L14 17H10L5 12ZM3 8H21M12 20V21";
const BED: &str = "M3 16H21M5 20H19M7 12C3 9 10 7 7 4M12 12C8 9 15 7 12 4M17 12C13 9 20 7 17 4";
const LIGHT: &str = "M9 18H15M10 22H14M9 15C9 12 5 12 5 8A7 7 0 0 1 19 8C19 12 15 12 15 15Z";
const PULSE: &str = "M2 12H7L10 4L14 20L17 12H22";
const LAYERS_ICON: &str = "M2 7L12 2L22 7L12 12ZM2 12L12 17L22 12M2 17L12 22L22 17";

fn c(rgb: u32) -> Color {
    Color::srgb(rgb)
}
fn label(value: impl Into<String>, size: f32, weight: f32, color: u32) -> El {
    text(value.into())
        .font(TextStyle::new(size, weight))
        .color(c(color))
}
fn icon(path: &str, size: f32, color: u32) -> El {
    canvas(
        Shape::new()
            .view_box(24., 24.)
            .stroke_svg(path, 1.8, LineCap::Round, c(color)),
    )
    .size(size, size)
}
fn card() -> El {
    col().fill(c(PANEL)).radius(24.)
}
fn button(key: &'static str) -> El {
    row()
        .key(key)
        .role("button")
        .center()
        .gap(12.)
        .radius(16.)
        .fill(c(RAISED))
        .press(c(WHITE).alpha(0.13))
        .press_scale(0.97)
}
pub fn view(s: &State, cx: &mut Cx<State>) -> El {
    let [t, r, b, l] = cx.safe_area();
    let (width, height) = cx.window_size();
    let w = width - l - r - 64.;
    let h = height - t - b - 140.;
    let left = w * 0.65;
    let mut header = row()
        .w_full()
        .h(68.)
        .center_y()
        .gap(16.)
        .child(icon(LAYERS_ICON, 40., MINT))
        .child(label("Artisan", 31., 750., WHITE))
        .child(el().w(1.).h(26.).fill(c(RAISED)))
        .child(label("Simulation", 20., 550., MUTED))
        .child(spacer());
    let running = s.scan.is_some() || s.worker.is_some();
    for (name, page) in [("Print", Page::Print), ("Activity", Page::Activity)] {
        let active = s.page == page;
        header = header.child(
            row()
                .key(name)
                .role("button")
                .center()
                .radius(16.)
                .on_press(move |s: &mut State, tx: &mut Tx| {
                    if !running {
                        tx.instant();
                        s.page = page
                    }
                })
                .size(145., 60.)
                .fill(c(if active { RAISED } else { BG }))
                .child(label(name, 22., 650., if active { WHITE } else { MUTED })),
        );
    }
    let test = if let Some(scan) = &s.scan {
        label("Stop  ·  00s", 20., 650., MINT).live_text(&scan.countdown)
    } else {
        label(
            if running { "Stop test" } else { "Benchmarks" },
            20.,
            650.,
            MINT,
        )
    };
    header = header.child(spacer()).child(
        button("benchmark")
            .on_press(|s: &mut State, tx: &mut Tx| {
                tx.instant();
                if s.test.is_some() || s.worker.is_some() {
                    s.stop()
                } else {
                    s.page = Page::Bench
                }
            })
            .size(244., 60.)
            .fill(c(0x153730))
            .child(icon(PULSE, 26., MINT))
            .child(test),
    );
    let body = if s.page == Page::Bench {
        benchmarks(s, w, h, cx.renderer_kind())
    } else {
        row()
            .key("dashboard")
            .w_full()
            .h(h)
            .gap(20.)
            .child(if s.page == Page::Activity {
                history(s, left, h)
            } else {
                job(s, left, h)
            })
            .child(controls(s, w - left - 20., h))
    };
    let mut root = col()
        .w_full()
        .h_full()
        .fill(c(BG))
        .pt(t + 24.)
        .pl(l + 32.)
        .pr(r + 32.)
        .pb(b + 28.)
        .gap(20.)
        .child(header)
        .child(body);
    if let Some(scan) = &s.scan {
        root = root.child(
            el().absolute(l + 32., t + 99.)
                .size(w, 3.)
                .origin(0., 0.5)
                .live_w_frac(&scan.progress)
                .fill(c(MINT)),
        );
    }
    root
}

fn job(s: &State, w: f32, h: f32) -> El {
    let done = s.elapsed == TOTAL;
    let (status, accent) = if done {
        ("Complete", MINT)
    } else if s.paused {
        ("Paused", GOLD)
    } else {
        ("Printing", MINT)
    };
    let bar = w - 72.;
    let data = &s.dashboard;
    let preview = (h - 282.).min(w * 0.48);
    let mut model = el().size(preview, preview * 0.85).pixels(&s.preview);
    if let Some(scan) = &s.scan {
        scan.preview_width.set(preview);
        model = model.child(
            el().absolute(0., preview * 0.39)
                .live_offset(&scan.offset)
                .size(preview, 3.)
                .fill(c(WHITE)),
        );
    }
    let details = col()
        .gap(9.)
        .child(label("100%", 88., 700., WHITE).live_text(&data.percent))
        .child(label("Time remaining", 20., 500., MUTED))
        .child(label("0:00:00", 38., 600., WHITE).live_text(&data.remaining));
    let pause = if done {
        "Print again"
    } else if s.paused {
        "Resume"
    } else {
        "Pause"
    };
    card()
        .key("job")
        .size(w, h)
        .padding(36.)
        .child(
            row()
                .w_full()
                .center_y()
                .child(label("Helix vase", 36., 700., WHITE))
                .child(spacer())
                .child(
                    row()
                        .gap(10.)
                        .center_y()
                        .child(el().size(12., 12.).radius(6.).fill(c(accent)))
                        .child(label(status, 22., 600., accent)),
                ),
        )
        .child(label(
            "PLA    /    0.20 mm    /    0.4 mm nozzle",
            19.,
            500.,
            MUTED,
        ))
        .child(
            row()
                .w_full()
                .grow(1.)
                .center_y()
                .gap(32.)
                .child(model)
                .child(details),
        )
        .child(
            row()
                .center_y()
                .w_full()
                .child(label("Layer 000 / 600", 21., 600., WHITE).live_text(&data.layer))
                .child(spacer())
                .child(label("0:00:00 elapsed", 20., 500., MUTED).live_text(&data.elapsed)),
        )
        .child(el().h(16.))
        .child(
            el().size(bar, 12.).radius(6.).fill(c(RAISED)).child(
                el().key("progress")
                    .size(bar, 12.)
                    .origin(0., 0.5)
                    .live_w_frac(&data.progress)
                    .radius(6.)
                    .fill(c(accent)),
            ),
        )
        .child(el().h(32.))
        .child(
            row()
                .gap(16.)
                .w_full()
                .child(
                    button("pause")
                        .on_press(State::toggle)
                        .h(82.)
                        .grow(1.)
                        .fill(c(accent))
                        .child(icon(
                            if s.paused {
                                "M6 3L20 12L6 21Z"
                            } else {
                                "M7 4V20M17 4V20"
                            },
                            27.,
                            BG,
                        ))
                        .child(label(pause, 25., 700., BG)),
                )
                .child(
                    button("speed")
                        .on_press(State::cycle_speed)
                        .h(82.)
                        .grow(1.)
                        .child(label(format!("Speed  {}%", s.speed), 23., 650., WHITE)),
                ),
        )
}

fn controls(s: &State, w: f32, h: f32) -> El {
    let mut temps = card()
        .w_full()
        .h(h - 136.)
        .padding(28.)
        .gap(12.)
        .child(label("Temperatures", 26., 650., WHITE));
    for (i, (name, path, ink)) in [
        ("Left nozzle", NOZZLE, GOLD),
        ("Right nozzle", NOZZLE, 0xbaacff),
        ("Heated bed", BED, 0x83c8ff),
    ]
    .into_iter()
    .enumerate()
    {
        let target = TARGETS[i];
        let phase = s.dashboard.phase.clone();
        let chart = canvas_with_live(&s.dashboard.charts, move |_, _, shape| {
            let t = phase.get() + i as f32 * 2.;
            let line = (0..=72)
                .map(|x| {
                    let y = 17. - wave(t + (x as f32 - 72.) * 0.27) * 10.;
                    [x as f32 * 5., y]
                })
                .collect::<Vec<_>>();
            shape.view_box(360., 34.).stroke(line, 2.4, c(ink))
        })
        .size(w - 56., 34.);
        temps = temps.child(el().w_full().h(1.).fill(c(RAISED))).child(
            col()
                .grow(1.)
                .w_full()
                .center()
                .gap(14.)
                .child(
                    row()
                        .w_full()
                        .center_y()
                        .gap(10.)
                        .child(icon(path, 27., ink))
                        .child(label(name, 20., 550., WHITE))
                        .child(spacer())
                        .child(
                            label(
                                if target < 100 { "00.0°" } else { "000.0°" },
                                26.,
                                650.,
                                WHITE,
                            )
                            .live_text(&s.dashboard.temperatures[i]),
                        )
                        .child(label(format!("/ {target}°"), 18., 500., MUTED)),
                )
                .child(chart),
        );
    }
    let toggle = el()
        .size(70., 40.)
        .radius(20.)
        .fill(c(if s.light { MINT } else { RAISED }))
        .child(
            el().key("thumb")
                .absolute(if s.light { 34. } else { 4. }, 4.)
                .size(32., 32.)
                .radius(16.)
                .fill(c(if s.light { BG } else { WHITE }))
                .motion(motion::SNAPPY),
        );
    col().size(w, h).gap(20.).child(temps).child(
        button("light")
            .on_press(|s: &mut State| s.light = !s.light)
            .w_full()
            .h(116.)
            .px(28.)
            .radius(24.)
            .fill(c(PANEL))
            .child(icon(LIGHT, 30., if s.light { MINT } else { MUTED }))
            .child(label("Enclosure light", 21., 600., WHITE))
            .child(spacer())
            .child(toggle),
    )
}

fn history(s: &State, w: f32, h: f32) -> El {
    let mut list = col()
        .key("layers")
        .w_full()
        .grow(1.)
        .min_h(0.)
        .scroll(ScrollSpec::default());
    for n in (1..=s.layer()).rev().take(40) {
        list = list.child(
            row()
                .key(format!("layer-{n}"))
                .w_full()
                .h(74.)
                .center_y()
                .gap(18.)
                .child(icon(
                    LAYERS_ICON,
                    24.,
                    if n == s.layer() { MINT } else { MUTED },
                ))
                .child(label(format!("Layer {n}"), 22., 600., WHITE))
                .child(spacer())
                .child(label(
                    format!("Z  {:.1} mm", n as f32 * 0.2),
                    20.,
                    500.,
                    MUTED,
                ))
                .child(spacer())
                .child(label(
                    duration((n - 1) * SECONDS_PER_LAYER),
                    20.,
                    550.,
                    WHITE,
                )),
        );
    }
    card()
        .key("history")
        .size(w, h)
        .padding(32.)
        .gap(18.)
        .child(label("Recent layers", 32., 700., WHITE))
        .child(label(
            "Height and start time in the simulated print",
            19.,
            500.,
            MUTED,
        ))
        .child(list)
}

fn benchmarks(s: &State, w: f32, h: f32, renderer: rune::RendererKind) -> El {
    let width = (w - 20.) / 2.;
    let mut body = row().w_full().gap(20.).grow(1.);
    for (screen, title, report, accent) in [
        (true, "On screen", s.screen.as_ref(), MINT),
        (false, "Offscreen", s.offscreen.as_ref(), GOLD),
    ] {
        let mut panel = card().w(width).h(h - 58.).padding(28.);
        let subtitle = if screen {
            report
                .and_then(|r| r.hz)
                .map_or("Display paced".into(), |hz| {
                    format!("Display target  ·  {hz:.1} Hz")
                })
        } else {
            "Uncapped  ·  1280 × 800".into()
        };
        let fps = report.map_or("—".into(), |r| format!("{:.1}", r.fps));
        panel = panel
            .child(label(title, 29., 700., WHITE))
            .child(label(subtitle, 19., 500., MUTED))
            .child(
                row()
                    .center_y()
                    .gap(14.)
                    .grow(1.)
                    .child(label(fps, 55., 700., accent))
                    .child(label("FPS", 23., 600., accent))
                    .child(spacer())
                    .child(label(
                        report.map_or(String::new(), |r| format!("{} frames", r.frames)),
                        18.,
                        500.,
                        MUTED,
                    )),
            );
        let ms = |v: Option<f64>| {
            v.map_or_else(
                || {
                    if report.is_some() {
                        "Unavailable".into()
                    } else {
                        "—".into()
                    }
                },
                |v| format!("{v:.2} ms"),
            )
        };
        let gpu_label = match report {
            Some(r) if r.gpu_count > 0 => format!("GPU mean  ·  {} samples", r.gpu_count),
            _ => "GPU mean".to_string(),
        };
        for (name, val) in [
            ("CPU mean", ms(report.and_then(|r| r.cpu))),
            (gpu_label.as_str(), ms(report.and_then(|r| r.gpu))),
            ("Frame interval P95", ms(report.and_then(|r| r.p95))),
            ("Frame interval P99", ms(report.and_then(|r| r.p99))),
            (
                "Missed refreshes (est.)",
                if !screen {
                    "N/A".into()
                } else {
                    report
                        .and_then(|r| r.missed)
                        .map_or("—".into(), |n| n.to_string())
                },
            ),
        ] {
            panel = panel.child(el().w_full().h(1.).fill(c(RAISED))).child(
                row()
                    .w_full()
                    .grow(1.)
                    .center_y()
                    .child(label(name, 20., 500., MUTED))
                    .child(spacer())
                    .child(label(val, 22., 600., WHITE)),
            );
        }
        let action = if let Some(worker) = &s.worker {
            let msg = if screen {
                "Waiting".into()
            } else {
                format!("Running  ·  {}s", worker.started.elapsed().as_secs())
            };
            row()
                .center()
                .fill(c(RAISED))
                .radius(16.)
                .child(label(msg, 21., 600., MUTED))
        } else {
            let start = if screen {
                button("screen").on_press(|s: &mut State, tx: &mut Tx| {
                    tx.instant();
                    s.run_test();
                })
            } else {
                button("offscreen").on_press(move |s: &mut State, tx: &mut Tx| {
                    tx.instant();
                    s.run_offscreen(renderer)
                })
            };
            start
                .fill(c(accent))
                .child(icon(PULSE, 26., BG))
                .child(label("Run 15s test", 22., 700., BG))
        };
        body = body.child(panel.child(el().h(12.)).child(action.w_full().h(68.)));
    }
    let stages = s.screen.as_ref().and_then(|r| {
        let update = r.update?;
        let encode = r.cpu? - update;
        let rest = r.after_paint?;
        let backend=if cfg!(target_os="android"){"OpenGL ES 3.0"}else{"CPU rendering"};
        Some(format!(
            "{backend}  ·  On-screen means     Update {update:.2} ms     Draw {encode:.2} ms     After draw {rest:.2} ms"
        ))
    });
    let message = s.error.as_deref().unwrap_or(match renderer {
        rune::RendererKind::Cpu => stages
            .as_deref()
            .unwrap_or("CPU rendering for both tests. GPU timing is unavailable."),
        #[cfg(target_os = "android")]
        rune::RendererKind::Gpu => stages.as_deref().unwrap_or(
            "OpenGL ES 3.0  ·  CPU mean includes draw submission. GPU timestamps unavailable.",
        ),
        #[cfg(not(target_os = "android"))]
        rune::RendererKind::Gpu => {
            "GPU rendering. Offscreen GPU time is sampled separately after the throughput run."
        }
        _ => "Unsupported renderer",
    });
    col()
        .key("results")
        .size(w, h)
        .gap(16.)
        .child(body)
        .child(label(
            message,
            18.,
            500.,
            if s.error.is_some() { GOLD } else { MUTED },
        ))
}
