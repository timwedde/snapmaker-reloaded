use rune::{
    App, AppSpec, Color, CpuFirst, Cx, El, Image, ImageCache, ScrollSpec, TextEdit, Tx, col, el, row, spacer,
    text, text_input, time::Instant, tok::TextStyle,
};
use std::time::Duration;
use wasm_bindgen::prelude::*;

#[wasm_bindgen]
extern "C" {
    #[wasm_bindgen(js_name = forceCpu)]
    fn force_cpu() -> bool;
    #[wasm_bindgen(js_name = panelReady)]
    fn panel_ready(notify: &JsValue);
    #[wasm_bindgen(js_name = pickFile)]
    fn pick_file();
}

struct State {
    image: Option<(ImageCache, Image)>,
    paused: bool,
    standby: bool,
    elapsed: u32,
    next_tick: Option<Instant>,
    target: u16,
    actual: u16,
    edit: Option<TextEdit>,
    files: Vec<(String, String)>,
    upload: String,
    dragging: bool,
    uploading: bool,
    failed: bool,
}

impl State {
    fn new() -> Self {
        Self {
            image: None,
            paused: false,
            standby: false,
            elapsed: 0,
            next_tick: None,
            target: 210,
            actual: 210,
            edit: None,
            files: [
                ("Helix vase.gcode", "14.2 MB"),
                ("Cable clip.gcode", "3.8 MB"),
                ("Desk tray.gcode", "21.6 MB"),
            ]
            .map(|(name, size)| (name.into(), size.into()))
            .into(),
            upload: String::new(),
            dragging: false,
            uploading: false,
            failed: false,
        }
    }

    fn poll(&mut self, _: f64, tx: &mut Tx) -> bool {
        let now = Instant::now();
        if let Some(wait) = self.next_tick.and_then(|t| t.checked_duration_since(now)) {
            tx.wake_after(wait);
            return false;
        }
        let tick = Duration::from_secs(1);
        self.next_tick = Some(now + tick);
        tx.wake_after(tick);
        if !self.paused && self.elapsed < 2880 {
            self.elapsed += 1;
        }
        let desired = self.target.max(24);
        self.actual = desired.clamp(self.actual.saturating_sub(3), self.actual + 3);
        tx.instant();
        true
    }

    fn file_event(&mut self, event: &str, name: String, n: u32) {
        if event == "over" {
            self.dragging = n != 0;
            return;
        }
        self.dragging = false;
        self.uploading = event == "progress";
        self.failed = event == "error";
        self.upload = match event {
            "progress" => format!("Uploading · {n}%"),
            "done" => {
                let size = if n < 1000 {
                    format!("{n} B")
                } else if n < 1_000_000 {
                    format!("{:.1} KB", n as f32 / 1000.)
                } else {
                    format!("{:.1} MB", n as f32 / 1_000_000.)
                };
                self.files.insert(0, (name, size));
                "Upload complete".into()
            }
            _ => name,
        };
    }

    fn apply(&mut self, tx: &mut Tx) {
        if let Some(target) = self.edit.as_ref().and_then(valid_target) {
            self.target = target;
            self.edit = None;
            tx.focus("nozzle", true);
        }
    }
}

fn valid_target(edit: &TextEdit) -> Option<u16> {
    edit.text.parse().ok().filter(|v| *v <= 300)
}

const CHASSIS: u32 = 0xdcdbd5;
const INK: u32 = 0x17181a;
const DIM: u32 = 0x5e6066;
const KEY: u32 = 0xf4f3ee;
const OLED: u32 = 0x0b0c0e;
const WHITE: u32 = 0xf4f4f0;
const MUTED: u32 = 0x9aa0ad;
const ORANGE: u32 = 0xff5519;
const GREEN: u32 = 0x14b876;
const BLUE: u32 = 0x2684ff;
const DARK: u32 = 0x25262a;

// Adapted from the panel's view.rs. Its Theme and key_box_with are private to the APK.
fn c(rgb: u32) -> Color {
    Color::srgb(rgb)
}
fn label(t: impl Into<String>, size: f32, weight: f32, rgb: u32) -> El {
    text(t.into())
        .font(TextStyle::new(size, weight).features("'tnum' 1"))
        .color(c(rgb))
}
fn mono(t: impl Into<String>, size: f32, rgb: u32) -> El {
    text(t.into())
        .font(TextStyle::new(size, 700.).mono().tracking(0.5))
        .color(c(rgb))
}
fn dot(rgb: u32) -> El {
    el().size(10., 10.).radius(5.).fill(c(rgb))
}

fn button(id: &str, title: &str, w: f32, h: f32, bg: u32, light: Option<u32>) -> El {
    let (edge, border, fg) = match bg {
        DARK => (0x111214, 0x17181b, WHITE),
        ORANGE => (0xb83407, 0xd9410d, 0xffffff),
        _ => (0xb3b1a8, 0xc5c3ba, INK),
    };
    let mut face = col()
        .absolute(0., 0.)
        .size(w, h - 4.)
        .radius(13.)
        .fill(c(bg))
        .border(1.5, c(border))
        .group_press()
        .press_offset(0., 3.)
        .press_brightness(0.97);
    let font = ((w - 16.) / 6.5).clamp(11., 17.);
    face = if let Some(rgb) = light {
        face.padding(if w < 145. { 8. } else { 14. })
            .child(dot(rgb))
            .child(spacer())
            .child(label(title, font, 750., fg))
    } else {
        face.center().child(label(title, 16., 750., fg))
    };
    el().key(id)
        .role("button")
        .label(title)
        .focusable(true)
        .press_on_return()
        .focus_ring(3., 2., c(BLUE))
        .size(w, h)
        .radius(13.)
        .press_group()
        .child(el().absolute(0., 3.).size(w, h - 3.).radius(13.).fill(c(edge)))
        .child(face)
}

fn job(s: &State, w: f32) -> El {
    let phone = w < 488.;
    let pad = if phone { 14. } else { 20. };
    let inner = w - pad * 2.;
    let status = if s.elapsed == 2880 {
        "COMPLETE"
    } else if s.paused {
        "PAUSED"
    } else {
        "PRINTING"
    };
    let accent = if s.paused { BLUE } else { ORANGE };
    let pct = (64. + s.elapsed as f32 / 80.).min(100.);
    let preview_size = if phone { 134. } else { (inner * 0.42).min(260.) };
    let mut preview = el().size(preview_size, preview_size);
    if let Some((_, image)) = &s.image {
        preview = preview.pixels(image.pixels());
    }
    let right = if phone { inner } else { inner - preview_size - 18. };
    let progress = col()
        .w(right)
        .gap(8.)
        .child(label("Helix vase.gcode", if phone { 19. } else { 22. }, 750., WHITE))
        .child(mono(format!("{}%", pct as u32), if phone { 44. } else { 60. }, WHITE))
        .child(
            el().size(right, 10.)
                .radius(5.)
                .fill(c(0x23262d))
                .child(el().size(right * pct / 100., 10.).radius(5.).fill(c(accent))),
        )
        .child(
            row()
                .w_full()
                .center_y()
                .child(label(format!("{} min left", 48 - s.elapsed / 60), 15., 700., WHITE))
                .child(spacer())
                .child(mono("PLA · 84 g", 12., MUTED)),
        );
    let middle = if phone {
        col().center().gap(8.)
    } else {
        row().center_y().gap(18.)
    };
    let mut telemetry = row().w(inner).gap(6.);
    let actual = if s.actual == s.target && s.target >= 100 && s.elapsed % 5 == 4 {
        s.actual - 1
    } else {
        s.actual
    };
    for (name, now, target, color) in [
        ("LEFT NOZZLE", actual, s.target, ORANGE),
        ("RIGHT NOZZLE", 24, 0, MUTED),
        ("BED", 60, 60, GREEN),
    ] {
        let goal = if target == 0 {
            "Off".into()
        } else {
            format!("{target}°")
        };
        telemetry = telemetry.child(
            col()
                .w((inner - 12.) / 3.)
                .gap(6.)
                .child(mono(name, if phone { 10. } else { 12. }, color))
                .child(
                    row()
                        .center_y()
                        .gap(3.)
                        .child(mono(format!("{now}°"), if phone { 16. } else { 20. }, WHITE))
                        .child(mono(format!("/ {goal}"), if phone { 11. } else { 14. }, MUTED)),
                ),
        );
    }
    let display = col()
        .w(w)
        .gap(18.)
        .padding(pad)
        .radius(18.)
        .fill(c(OLED))
        .border(2., c(0xb5b3aa))
        .child(
            row()
                .w_full()
                .center_y()
                .gap(8.)
                .child(dot(accent))
                .child(mono(status, 13., accent))
                .child(spacer())
                .child(mono("INNER BED", 13., MUTED)),
        )
        .child(middle.w(inner).child(preview).child(progress))
        .child(el().size(inner, 1.).fill(c(0x303339)))
        .child(telemetry);
    let bw = (w - 20.) / 3.;
    let buttons = row()
        .w(w)
        .gap(10.)
        .child(
            button(
                "pause",
                if s.paused { "Resume" } else { "Pause" },
                bw,
                84.,
                DARK,
                Some(if s.paused { GREEN } else { WHITE }),
            )
            .disabled(s.elapsed == 2880)
            .on_press(|s: &mut State| s.paused = !s.paused),
        )
        .child(button("nozzle", "Set nozzle", bw, 84., ORANGE, Some(WHITE)).on_press(
            |s: &mut State, tx: &mut Tx| {
                let mut edit = TextEdit::new(s.target.to_string());
                edit.set_selection(0, edit.text.len());
                s.edit = Some(edit);
                tx.focus("target", true);
            },
        ))
        .child(
            button(
                "standby",
                "Auto standby",
                bw,
                84.,
                KEY,
                Some(if s.standby { ORANGE } else { 0x95948c }),
            )
            .role("switch")
            .checked(s.standby)
            .on_press(|s: &mut State| s.standby = !s.standby),
        );
    col().w(w).gap(14.).child(display).child(buttons)
}

fn files(s: &State, w: f32) -> El {
    let ink = if s.failed { 0xb02c1a } else { DIM };
    let hint = if s.dragging {
        "Release to upload"
    } else if s.upload.is_empty() {
        "Drop a .gcode file here"
    } else {
        &s.upload
    };
    let mut list = col()
        .w(w)
        .gap(12.)
        .child(
            row()
                .w(w)
                .center_y()
                .child(label("Files", 25., 800., INK))
                .child(spacer())
                .child(
                    button("browse", "Browse", 116., 48., ORANGE, None)
                        .disabled(s.uploading)
                        .on_press(|_: &mut State| pick_file()),
                ),
        )
        .child(
            col()
                .w(w)
                .h(104.)
                .gap(6.)
                .center()
                .radius(13.)
                .fill(c(if s.dragging { 0xffdfce } else { 0xd0cfc8 }))
                .border(2., c(if s.dragging { ORANGE } else { 0xbfbdb4 }))
                .child(label(hint, 16., 700., ink))
                .child(mono("G-CODE · 64 MiB MAX", 12., DIM)),
        );
    for (name, size) in &s.files {
        list = list.child(
            row()
                .w(w)
                .h(67.)
                .padding(14.)
                .center_y()
                .gap(10.)
                .fill(c(KEY))
                .radius(13.)
                .border(1.5, c(0xc5c3ba))
                .shadow(3., 0., c(0xb3b1a8))
                .child(label(name, 16., 700., INK).grow(1.).min_w(0.).elide_middle())
                .child(mono(size, 13., DIM)),
        );
    }
    list
}

fn view(s: &State, cx: &mut Cx<State>) -> El {
    let (w, h) = cx.window_size();
    let pad = if w < 520. { 12. } else { 16. };
    let width = (w - 2. * pad).max(240.);
    let header = row()
        .w(width)
        .h(44.)
        .center_y()
        .child(label("Artisan A400", 25., 800., INK))
        .child(spacer())
        .child(dot(GREEN))
        .child(mono("  ONLINE", 12., INK));
    let dashboard = if w >= 900. {
        let left = ((width - 16.) * 0.6).floor();
        row()
            .w(width)
            .gap(16.)
            .child(job(s, left))
            .child(files(s, width - left - 16.))
    } else {
        col().w(width).gap(20.).child(job(s, width)).child(files(s, width))
    };
    let mut root = el().w_full().h_full().fill(c(CHASSIS)).child(
        col()
            .w_full()
            .h_full()
            .scroll(ScrollSpec::default())
            .padding(pad)
            .gap(16.)
            .child(header)
            .child(dashboard),
    );
    if let Some(edit) = &s.edit {
        let dw = width.min(410.);
        let valid = valid_target(edit).is_some();
        let dialog = col()
            .key("dialog")
            .role("dialog")
            .label("Set nozzle")
            .absolute((w - dw) / 2., ((h - 270.) / 2.).max(0.))
            .w(dw)
            .padding(20.)
            .gap(15.)
            .radius(18.)
            .fill(c(CHASSIS))
            .modal(true, |s: &mut State| s.edit = None)
            .child(label("Left nozzle target", 23., 750., INK))
            .child(
                text_input(edit, TextStyle::new(28., 700.).mono())
                    .key("target")
                    .label("Left nozzle target")
                    .input_mode(rune::InputMode::Numeric)
                    .size(dw - 40., 60.)
                    .padding(12.)
                    .radius(10.)
                    .fill(c(OLED))
                    .color(c(WHITE))
                    .focus_ring(3., 2., c(BLUE))
                    .on_edit(|s: &mut State| s.edit.as_mut().unwrap())
                    .on_submit(State::apply),
            )
            .child(label(
                if valid {
                    "0–300 °C · 0 turns heating off"
                } else {
                    "Enter a whole number from 0 to 300."
                },
                15.,
                600.,
                if valid { DIM } else { 0xb02c1a },
            ))
            .child(
                row()
                    .gap(12.)
                    .child(
                        button("cancel", "Cancel", (dw - 52.) / 2., 54., KEY, None)
                            .on_press(|s: &mut State| s.edit = None),
                    )
                    .child(
                        button(
                            "apply",
                            "Apply",
                            (dw - 52.) / 2.,
                            54.,
                            if valid { ORANGE } else { 0xd0cfc8 },
                            None,
                        )
                        .disabled(!valid)
                        .on_press(State::apply),
                    ),
            );
        root = root
            .child(el().absolute(0., 0.).size(w, h).fill(c(0x08090b).alpha(0.75)))
            .child(dialog);
    }
    root
}

#[wasm_bindgen(start)]
pub fn start() {
    let mut spec = AppSpec::new("Artisan A400", (1000., 700.), State::new, view);
    spec.poll = Some(State::poll);
    spec.fonts = &[include_bytes!("../../../../assets/IBMPlexMono-Bold.ttf")];
    spec.families = ("Inter", "IBM Plex Mono");
    spec.setup = Some(|s, waker| {
        let cache = ImageCache::new(waker);
        let image = cache.file("helix.png", 260., 1.);
        s.image = Some((cache, image));
    });
    let app = App::new(spec).cpu_first(if force_cpu() { CpuFirst::Only } else { CpuFirst::Auto });
    let handle = app.handle();
    app.on_ready(move |_| {
        let handle = handle.clone();
        let callback = Closure::<dyn Fn(String, String, u32)>::new(move |event: String, name: String, n: u32| {
            handle.update(move |s, tx| {
                s.file_event(&event, name, n);
                tx.instant();
            });
        });
        panel_ready(&callback.into_js_value());
    })
    .run();
}
