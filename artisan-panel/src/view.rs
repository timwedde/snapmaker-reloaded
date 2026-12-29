use crate::app::{LAYERS, SECONDS_PER_LAYER, State, TEST_SECONDS, TOTAL};
use rune::tok::{TextStyle, motion};
use rune::{Color, Cx, El, LineCap, ScrollSpec, Shape, canvas, col, el, row, spacer, text};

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
fn button(key: &'static str, action: fn(&mut State)) -> El {
    row()
        .key(key)
        .role("button")
        .center()
        .gap(12.)
        .radius(16.)
        .fill(c(RAISED))
        .press(c(WHITE).alpha(0.13))
        .press_scale(0.97)
        .on_press(action)
}
fn duration(seconds: u32) -> String {
    format!(
        "{}:{:02}:{:02}",
        seconds / 3600,
        seconds / 60 % 60,
        seconds % 60
    )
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
    for (name, selected, go) in [
        (
            "Print",
            !s.history,
            (|s: &mut State| s.history = false) as fn(&mut State),
        ),
        ("Activity", s.history, |s: &mut State| s.history = true),
    ] {
        header = header.child(
            button(name, go)
                .size(145., 60.)
                .fill(c(if selected { RAISED } else { BG }))
                .child(label(name, 22., 650., if selected { WHITE } else { MUTED })),
        );
    }
    let test = if s.test.is_some() {
        format!("Stop  ·  {:.0}s", (TEST_SECONDS - s.test_time).ceil())
    } else if let Some(fps) = s.fps {
        format!("{fps:.1} FPS  ·  Retry")
    } else {
        "Run 15s test".into()
    };
    header = header.child(spacer()).child(
        button("benchmark", |s| {
            if s.test.is_some() {
                s.test = None
            } else {
                s.run_test()
            }
        })
        .size(244., 60.)
        .fill(c(0x153730))
        .child(icon(PULSE, 26., MINT))
        .child(label(test, 20., 650., MINT)),
    );
    let body = row()
        .w_full()
        .h(h)
        .gap(20.)
        .child(if s.history {
            history(s, left, h)
        } else {
            job(s, left, h)
        })
        .child(controls(s, w - left - 20., h));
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
    if s.test.is_some() {
        root = root.child(
            el().absolute(l + 32., t + 99.)
                .size(w * s.test_time / TEST_SECONDS, 3.)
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
    let pct = s.elapsed as f32 / TOTAL as f32;
    let preview = (h - 282.).min(w * 0.48);
    let mut model = el().size(preview, preview * 0.85).pixels(&s.preview);
    if s.test.is_some() {
        let y = preview * (0.39 + 0.31 * (s.test_time * 3.0).sin());
        model = model.child(el().absolute(0., y).size(preview, 3.).fill(c(WHITE)));
    }
    let details = col()
        .gap(9.)
        .child(label(
            format!("{:.0}%", (pct * 100.).floor()),
            88.,
            700.,
            WHITE,
        ))
        .child(label("Time remaining", 20., 500., MUTED))
        .child(label(
            duration(((TOTAL - s.elapsed) * 100).div_ceil(s.speed)),
            38.,
            600.,
            WHITE,
        ));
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
                .child(label(
                    format!("Layer {} / {LAYERS}", s.layer()),
                    21.,
                    600.,
                    WHITE,
                ))
                .child(spacer())
                .child(label(
                    format!("{} elapsed", duration(s.elapsed)),
                    20.,
                    500.,
                    MUTED,
                )),
        )
        .child(el().h(16.))
        .child(
            el().size(bar, 12.).radius(6.).fill(c(RAISED)).child(
                el().key("progress")
                    .size(bar * pct, 12.)
                    .radius(6.)
                    .fill(c(accent))
                    .motion(motion::SNAPPY),
            ),
        )
        .child(el().h(32.))
        .child(
            row()
                .gap(16.)
                .w_full()
                .child(
                    button("pause", State::toggle)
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
                    button("speed", |s| {
                        s.speed = match s.speed {
                            100 => 150,
                            150 => 200,
                            200 => 50,
                            _ => 100,
                        }
                    })
                    .h(82.)
                    .grow(1.)
                    .child(label(
                        format!("Speed  {}%", s.speed),
                        23.,
                        650.,
                        WHITE,
                    )),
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
    for (i, (name, path, target, ink)) in [
        ("Left nozzle", NOZZLE, 210, GOLD),
        ("Right nozzle", NOZZLE, 150, 0xbaacff),
        ("Heated bed", BED, 60, 0x83c8ff),
    ]
    .into_iter()
    .enumerate()
    {
        let phase = s.elapsed as f32 * 0.14 + i as f32 * 2. + s.test_time * 4.;
        let temp = target as f32 + wave(phase);
        let line: Vec<_> = (0..=72)
            .map(|x| {
                let y = 17. - wave(phase + (x as f32 - 72.) * 0.27) * 10.;
                [x as f32 * 5., y]
            })
            .collect();
        let chart =
            canvas(Shape::new().view_box(360., 34.).stroke(line, 2.4, c(ink))).size(w - 56., 34.);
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
                        .child(label(format!("{temp:.1}°"), 26., 650., WHITE))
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
        button("light", |s| s.light = !s.light)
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
fn wave(t: f32) -> f32 {
    t.sin() * 0.7 + (t * 2.7).cos() * 0.25 + (t * 5.7).sin() * 0.13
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
