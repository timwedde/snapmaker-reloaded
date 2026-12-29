use super::*;
fn time(seconds: u32) -> String {
    let seconds = if seconds >= 3600 {
        seconds.saturating_add(30)
    } else {
        seconds
    };
    match seconds {
        0..60 => format!("{seconds}s"),
        60..3600 => format!("{} min", seconds / 60),
        _ => format!("{}h {:02}m", seconds / 3600, seconds % 3600 / 60),
    }
}
fn name(s: &State) -> String {
    let file = s.info.as_ref().map(|i| i.name.as_str()).unwrap_or("Print");
    file.rsplit_once('.').map_or(file, |(n, _)| n).to_string()
}
fn details(s: &State) -> String {
    let Some(i) = &s.info else {
        return String::new();
    };
    let parts = [
        i.seconds.map(time),
        i.grams.map(|g| format!("{g:.0} g")),
        i.material.clone(),
        i.nozzle.map(|t| format!("{t}° nozzle")),
        i.bed.map(|t| format!("{t}° bed")),
    ];
    parts
        .into_iter()
        .flatten()
        .collect::<Vec<_>>()
        .join("  ·  ")
}
fn preview(s: &State, w: f32, h: f32) -> El {
    let mut area = col().size(w, h).center().radius(18.).fill(c(0x141f32));
    if let Some(r) = s.ratio {
        let width = (w - 50.).min((h - 32.) * r);
        area = area.child(el().size(width, width / r).pixels(&s.preview))
    } else {
        area = area.gap(18.).child(icon(LAYERS, 84., ACCENT)).child(label(
            if s.info.is_some() {
                "No preview in file"
            } else if s.selected.is_some() {
                "Reading G-code…"
            } else {
                "Select a G-code file"
            },
            21.,
            550.,
            MUTED,
        ))
    }
    area
}
pub(super) fn files(s: &State) -> El {
    let pane = (CONTENT - 16.) / 2.;
    let inner = pane - 48.;
    let mut header = row()
        .w_full()
        .center_y()
        .gap(8.)
        .child(label("Files", 34., 750., WHITE))
        .child(spacer());
    for (usb, key) in [(false, "Local"), (true, "USB")] {
        if usb && !s.usb_available {
            continue;
        }
        header = header.child(button(
            key,
            key,
            100.,
            56.,
            if usb == s.usb { SELECTED } else { BG },
            true,
            move |s| s.browse(usb, Default::default()),
        ))
    }
    let mut path = row().w_full().h(64.).center_y();
    if s.dir.as_os_str().is_empty() {
        path = path.child(label("All files", 18., 500., MUTED))
    } else {
        path = tap(
            path.gap(12.)
                .child(icon("M14 5L7 12L14 19", 24., ACCENT))
                .child(
                    label(s.dir.display().to_string(), 19., 550., ACCENT)
                        .w(inner - 124.)
                        .elide_middle(),
                ),
            "up",
            |s| {
                let mut p = s.dir.clone();
                p.pop();
                s.browse(s.usb, p)
            },
        )
    }
    path = path.child(spacer()).child(label(
        if s.files.len() == 1 {
            "1 item".into()
        } else {
            format!("{} items", s.files.len())
        },
        17.,
        500.,
        MUTED,
    ));
    let mut list = col()
        .key(format!("entries-{}-{}", s.usb, s.dir.display()))
        .w_full()
        .h(594.)
        .gap(5.)
        .scroll(ScrollSpec::default());
    for (i, f) in s.files.iter().enumerate() {
        let active = Some(i) == s.selected;
        let mut item = row()
            .size(inner, 78.)
            .center_y()
            .gap(14.)
            .pl(14.)
            .radius(13.);
        if active {
            item = item.fill(c(SELECTED))
        }
        item = item
            .child(icon(
                if f.folder { FOLDER } else { LAYERS },
                26.,
                if active { ACCENT } else { MUTED },
            ))
            .child(
                label(&f.name, 21., 600., WHITE)
                    .w(inner - 68.)
                    .elide_middle(),
            );
        list = list.child(tap(item, format!("file-{i}"), move |s| s.select(i)));
    }
    if s.waiting_for_storage {
        list = list.child(label("Waiting for local storage…", 21., 500., MUTED))
    } else if s.files.is_empty() {
        list = list.child(label("No G-code files found", 21., 500., MUTED))
    }
    let left = card(pane, 768.).child(header).child(path).child(list);
    let mut right = col().size(pane, 768.).fill(c(PANEL)).radius(20.);
    if s.info.is_some() {
        right = right.child(preview(s, pane, 536.)).child(
            col()
                .padding(24.)
                .gap(18.)
                .child(label(name(s), 32., 700., WHITE).w(inner).elide_middle())
                .child(label(details(s), 18., 500., MUTED).w(inner).elide_middle())
                .child(button(
                    "start",
                    if s.status.read_only {
                        "Why are controls locked?"
                    } else if s.status.busy {
                        "Preparing…"
                    } else {
                        "Start print"
                    },
                    inner,
                    76.,
                    BLUE,
                    s.status.connected && !s.status.busy,
                    |s| {
                        if s.status.read_only {
                            s.error = Some("The controller did not confirm a clear, versioned fault report. Check for faults and install matching Reloaded controller firmware before using machine controls.".into());
                        } else {
                            s.modal = Some(Modal::Zone);
                        }
                    },
                )),
        );
    } else {
        right = right.child(preview(s, pane, 768.))
    }
    row().size(CONTENT, 768.).gap(16.).child(left).child(right)
}
pub(super) fn job(s: &State) -> El {
    use Phase::*;
    let st = &s.status;
    let done = matches!(st.phase, Complete | Stopped | Failed);
    let ready = st.ready();
    let title = match st.phase {
        Complete => "Print complete",
        Failed => "Print failed",
        Stopped => "Print stopped",
        Starting => "Starting",
        Heating => "Heating",
        Pausing => "Pausing",
        Paused => "Paused",
        Resuming => "Resuming",
        Stopping => "Stopping",
        _ => "Printing",
    };
    let mut left = col()
        .size(680., 768.)
        .fill(c(PANEL))
        .radius(20.)
        .child(preview(s, 680., 494.));
    let mut data = col()
        .padding(28.)
        .gap(18.)
        .child(
            row()
                .w_full()
                .center_y()
                .child(label(name(s), 31., 700., WHITE).w(484.).elide_middle())
                .child(spacer())
                .child(label(
                    format!("{:.0}%", st.progress * 100.),
                    34.,
                    700.,
                    ACCENT,
                )),
        )
        .child(
            el().size(624., 12.).radius(6.).fill(c(RAISED)).child(
                el().size(624. * st.progress, 12.)
                    .radius(6.)
                    .fill(c(ACCENT)),
            ),
        )
        .child(label(details(s), 19., 500., MUTED).w(624.).elide_middle());
    let mut times = row()
        .w_full()
        .center_y()
        .child(label(
            format!("Elapsed   {}", time(st.elapsed)),
            24.,
            600.,
            WHITE,
        ))
        .child(spacer());
    if !done && let Some(t) = s.info.as_ref().and_then(|i| i.seconds) {
        times = times.child(label(
            format!(
                "Est. left   {}",
                time((t as f32 * (1. - st.progress)) as u32)
            ),
            24.,
            600.,
            WHITE,
        ))
    }
    data = data.child(spacer()).child(times);
    left = left.child(data.grow(1.));
    let mut right = card(552., 768.).gap(16.).child(label(
        title,
        34.,
        750.,
        if st.phase == Complete { MINT } else { WHITE },
    ));
    let zone = if st.whole { "Whole bed" } else { "Inner bed" };
    if done {
        let i = s.info.as_ref();
        for (k, v) in [
            ("Print time", time(st.elapsed)),
            ("Bed zone", zone.into()),
            (
                "Material",
                i.and_then(|m| m.material.clone())
                    .unwrap_or_else(|| "—".into()),
            ),
            (
                "Estimated weight",
                i.and_then(|m| m.grams)
                    .map_or_else(|| "—".into(), |g| format!("{g:.1} g")),
            ),
            (
                "File layers",
                i.and_then(|m| m.layers)
                    .map_or_else(|| "—".into(), |n| n.to_string()),
            ),
        ] {
            right = right.child(
                row()
                    .w_full()
                    .h(76.)
                    .center_y()
                    .child(label(k, 20., 550., MUTED))
                    .child(spacer())
                    .child(label(v, 24., 650., WHITE).w(185.).elide_middle()),
            )
        }
        right = right
            .child(spacer())
            .child(button(
                "again",
                "Print again",
                504.,
                72.,
                RAISED,
                ready && s.info.is_some(),
                |s| {
                    s.send(Command::Finish);
                    s.modal = Some(Modal::Zone)
                },
            ))
            .child(button(
                "files",
                "Back to files",
                504.,
                72.,
                BLUE,
                ready,
                |s| s.send(Command::Finish),
            ));
    } else {
        let active = ready && matches!(st.phase, Printing | Paused);
        right = right.child(label(zone, 21., 550., MUTED));
        let adjustment = |name: &'static str, value: String| {
            row()
                .size(504., 102.)
                .padding(22.)
                .radius(14.)
                .center_y()
                .fill(c(RAISED))
                .child(label(name, 22., 600., WHITE))
                .child(spacer())
                .child(label(value, 24., 650., if active { WHITE } else { MUTED }))
        };
        for (i, name) in ["Left nozzle", "Right nozzle", "Bed"]
            .into_iter()
            .enumerate()
        {
            let target = match st.targets[i] {
                0 => "Off".into(),
                t => format!("{t}°"),
            };
            let e = adjustment(name, format!("{:.0}° / {target}", st.actual[i]));
            right = right.child(if active {
                tap(e, format!("temp-{i}"), move |s| s.edit_target(i))
            } else {
                e
            });
        }
        let tool = st.tool;
        let offset = adjustment(
            if tool == 0 {
                "Left Z offset"
            } else {
                "Right Z offset"
            },
            format!("{:+.2} mm", st.offsets[tool]),
        );
        right = right.child(if active {
            tap(offset, "offset", move |s| {
                s.modal = Some(Modal::Offset(tool))
            })
        } else {
            offset
        });
        let paused = st.phase == Paused;
        right = right.child(spacer()).child(
            row()
                .gap(12.)
                .child(button(
                    "stop",
                    "Stop",
                    154.,
                    78.,
                    RED,
                    st.connected && st.phase != Stopping,
                    |s| s.modal = Some(Modal::Stop),
                ))
                .child(button(
                    "pause",
                    if paused { "Resume" } else { "Pause" },
                    338.,
                    78.,
                    BLUE,
                    active,
                    move |s| {
                        s.send(if paused {
                            Command::Resume
                        } else {
                            Command::Pause
                        })
                    },
                )),
        );
    }
    row().size(1248., 768.).gap(16.).child(left).child(right)
}
