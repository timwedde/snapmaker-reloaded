use super::*;
pub(super) mod options;
use crate::{
    app::{HoldAction, Modal, OskField},
    machine::{Command, Phase},
};
use std::time::{Duration, SystemTime};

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

#[allow(unsafe_code)]
fn finish_time(remaining_secs: u32) -> Option<String> {
    use std::time::UNIX_EPOCH;
    let now = SystemTime::now();
    let now_secs = now.duration_since(UNIX_EPOCH).ok()?.as_secs();
    // Skip if the device clock is unsynced (before 2024-01-01 UTC).
    if now_secs < 1_704_067_200 {
        return None;
    }
    let finish_secs = now
        .checked_add(Duration::from_secs(u64::from(remaining_secs)))?
        .duration_since(UNIX_EPOCH)
        .ok()?
        .as_secs();
    let now_t = now_secs as libc::time_t;
    let fin_t = finish_secs as libc::time_t;
    let mut now_tm: libc::tm = unsafe { std::mem::zeroed() };
    let mut fin_tm: libc::tm = unsafe { std::mem::zeroed() };
    unsafe {
        if libc::localtime_r(&now_t, &mut now_tm).is_null()
            || libc::localtime_r(&fin_t, &mut fin_tm).is_null()
        {
            return None;
        }
    }
    if now_tm.tm_year == fin_tm.tm_year && now_tm.tm_yday == fin_tm.tm_yday {
        Some(format!("{:02}:{:02}", fin_tm.tm_hour, fin_tm.tm_min))
    } else {
        const DAYS: [&str; 7] = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];
        let day = DAYS.get(fin_tm.tm_wday as usize).copied().unwrap_or("");
        Some(format!("{day} {:02}:{:02}", fin_tm.tm_hour, fin_tm.tm_min))
    }
}

fn format_size(bytes: u64) -> String {
    if bytes >= 1024 * 1024 {
        format!("{:.1} MB", bytes as f64 / (1024. * 1024.))
    } else if bytes >= 1024 {
        format!("{:.0} KB", bytes as f64 / 1024.)
    } else if bytes > 0 {
        format!("{bytes} B")
    } else {
        "—".into()
    }
}

fn format_modified(modified: Option<SystemTime>) -> String {
    let Some(ts) = modified else {
        return String::new();
    };
    let Ok(age) = SystemTime::now().duration_since(ts) else {
        return "JUST NOW".into();
    };
    let secs = age.as_secs();
    if secs < 60 {
        "JUST NOW".into()
    } else if secs < 3600 {
        format!("{}M AGO", secs / 60)
    } else if secs < 86_400 {
        format!("{}H AGO", secs / 3600)
    } else {
        format!("{}D AGO", secs / 86_400)
    }
}

fn strip_ext(raw: &str) -> &str {
    raw.rsplit_once('.').map_or(raw, |(n, _)| n)
}

fn display_name(s: &State) -> String {
    let file = s.info.as_ref().map(|i| i.name.as_str()).unwrap_or("Print");
    strip_ext(file).to_owned()
}

fn preview_box(s: &State, t: Theme, w: f32, h: f32) -> El {
    let mut area = col().size(w, h).center();
    if let Some(r) = s.ratio {
        let width = (w - 24.).min((h - 16.) * r);
        area = area.child(el().size(width, width / r).pixels(&s.preview));
    } else if s.info.is_some() || s.previous_info.is_some() || s.selected.is_none() {
        area = area.gap(14.).child(icon(LAYERS, 76., ORANGE)).child(label(
            if s.selected.is_some() {
                "No preview in file"
            } else {
                "Select a G-code file"
            },
            19.,
            550.,
            t.oled_dim,
        ));
    }
    area
}

fn metric_col(w: f32, k: &str, v: impl Into<String>, k_rgb: u32, v_rgb: u32) -> El {
    col()
        .w(w)
        .gap(4.)
        .child(mono(k, 12., 600., k_rgb))
        .child(mono(v, 20., 700., v_rgb).w(w).max_lines(1))
}

fn file_tile(s: &State, t: Theme, i: usize, tile_w: f32) -> El {
    let generation = s.tile_gen;
    let tile_h = 172.;
    let entry = &s.files[i];
    let checked = s.batch_sel.binary_search(&i).is_ok();
    let sel = if s.batch_mode {
        checked
    } else {
        Some(i) == s.selected
    };
    let style = if sel {
        KeyStyle::Pressed
    } else {
        KeyStyle::Normal
    };
    let enabled = !(s.batch_mode && entry.folder);
    let (_, _, _, ink, sub_ink) = style.colors(t, enabled);

    let tile_info = s.tiles.get(&i);
    let thumb_w = tile_w - 24.;
    let thumb_h = 94.;
    let thumb_inner = if let Some((px, ratio)) = tile_info.and_then(|ti| ti.thumb.as_ref()) {
        let tw = (thumb_w - 8.).min((thumb_h - 8.) * *ratio);
        el().size(tw, tw / *ratio).pixels(px)
    } else {
        icon(
            if entry.folder { FOLDER } else { LAYERS },
            42.,
            if entry.folder {
                BLUE
            } else if sel {
                ORANGE
            } else {
                t.oled_dim
            },
        )
    };
    let mut thumb = el()
        .size(thumb_w, thumb_h)
        .radius(10.)
        .fill(c(t.tile_thumb))
        .child(row().w_full().h_full().center().child(thumb_inner));
    if s.batch_mode && !entry.folder {
        thumb = thumb.child(
            row()
                .absolute(thumb_w - 36., 8.)
                .size(28., 28.)
                .radius(7.)
                .center()
                .fill(c(if checked { ORANGE } else { 0x1a1d24 }))
                .border(2., c(if checked { ORANGE } else { 0x6b7280 }))
                .child(label(if checked { "✓" } else { "" }, 17., 800., WHITE)),
        );
    }

    let meta_text = if entry.folder {
        match entry.children {
            Some(1) => "FOLDER · 1 FILE".into(),
            Some(n) => format!("FOLDER · {n} FILES"),
            None => "FOLDER".into(),
        }
    } else if let Some(ti) = tile_info {
        match (ti.seconds, ti.material.as_deref()) {
            (Some(sec), Some(mat)) => format!("{} · {mat}", time(sec)),
            (Some(sec), None) => time(sec),
            (None, Some(mat)) => mat.to_owned(),
            (None, None) => format_size(entry.size),
        }
    } else {
        format_size(entry.size)
    };
    let text_w = if !s.batch_mode && sel {
        tile_w - 48.
    } else {
        tile_w - 24.
    };
    let mut footer = row()
        .w(tile_w - 24.)
        .center_y()
        .child(
            col()
                .w(text_w)
                .gap(2.)
                .child(
                    label(strip_ext(&entry.name), 18., 750., ink)
                        .w(text_w)
                        .max_lines(1),
                )
                .child(
                    mono(meta_text, 12., 600., sub_ink)
                        .w(text_w)
                        .max_lines(1),
                ),
        )
        .child(spacer());
    if !s.batch_mode && sel {
        footer = footer.child(dot(ORANGE));
    }

    let face = col().padding(12.).gap(8.).child(thumb).child(footer);
    let mut tile = key_box(t, tile_w, tile_h, style, enabled, face);
    if enabled {
        tile = tap(tile, format!("file-{generation}-{i}"), move |s| {
            if generation != s.tile_gen {
                return;
            }
            if s.batch_mode {
                s.toggle_batch_item(i);
            } else {
                s.select(i);
            }
        });
        if !s.batch_mode && !entry.folder {
            tile = tile
                .long_press_delay(Duration::from_millis(420))
                .on_long_press(move |s: &mut State, _, tx: &mut Tx| {
                    if generation != s.tile_gen {
                        return;
                    }
                    s.enter_batch(i);
                    tx.instant();
                });
        }
    }
    tile
}

pub(super) fn files(s: &State, t: Theme) -> El {
    let left_w = 586.;
    let right_w = FULL_W - left_w - 14.;
    let generation = s.tile_gen;

    // Top bar of left pane
    let top_bar = if s.batch_mode {
        let files_count = s.file_indices().len();
        let all_selected = files_count > 0 && s.batch_sel.len() == files_count;
        row().size(left_w, 74.).child(key_button(
            t,
            "batch-all",
            if all_selected {
                "Clear all"
            } else {
                "Select all"
            },
            left_w,
            74.,
            KeyStyle::Normal,
            files_count > 0,
            State::toggle_batch_all,
        ))
    } else if !s.dir.as_os_str().is_empty() {
        let dir_text = s.dir.display().to_string();
        let src = if s.usb { "USB" } else { "Local" };
        let back = key_box(
            t,
            left_w,
            74.,
            KeyStyle::Dark,
            true,
            row()
                .padding(20.)
                .center_y()
                .child(label(format!("← {src}"), 22., 750., t.dark_ink))
                .child(spacer())
                .child(
                    label(dir_text, 16., 600., t.oled_dim)
                        .w(left_w - 180.)
                        .max_lines(1),
                ),
        );
        row().size(left_w, 74.).child(tap(back, "dir-up", |s| {
            let mut p = s.dir.clone();
            p.pop();
            s.browse(s.usb, p);
        }))
    } else {
        let mut bar = row().size(left_w, 74.).gap(12.);
        let btn_w = if s.usb_available {
            (left_w - 12.) / 2.
        } else {
            left_w
        };
        for (usb, name, dot_rgb) in [(false, "Local", ORANGE), (true, "USB", BLUE)] {
            if usb && !s.usb_available {
                continue;
            }
            let active = usb == s.usb;
            let style = if active {
                KeyStyle::Pressed
            } else {
                KeyStyle::Normal
            };
            let (_, _, _, ink, _) = style.colors(t, true);
            let item = key_box(
                t,
                btn_w,
                74.,
                style,
                true,
                row()
                    .padding(20.)
                    .center_y()
                    .child(label(name, 22., 750., ink))
                    .child(spacer())
                    .child(dot(if active { dot_rgb } else { 0x8d8c84 })),
            );
            bar = bar.child(tap(item, format!("src-{name}"), move |s| {
                s.browse(usb, Default::default());
            }));
        }
        bar
    };

    // 2-column grid of chunky physical file tiles
    let grid_h = BODY_H - 74. - 14.;

    let mut grid = col()
        .key(format!("entries-{}-{}", s.usb, s.dir.display()))
        .size(left_w, grid_h)
        .gap(12.)
        .scroll(ScrollSpec::default());

    if s.waiting_for_storage || s.listing_files() {
        grid = grid.child(oled(t, left_w, 160.).center().child(label(
            if s.waiting_for_storage {
                "Waiting for local storage…"
            } else {
                "Loading files…"
            },
            20.,
            600.,
            t.oled_dim,
        )));
    } else if s.files.is_empty() {
        grid = grid.child(oled(t, left_w, 160.).center().child(label(
            "No G-code files found",
            20.,
            600.,
            t.oled_dim,
        )));
    } else {
        grid = grid.child(
            col()
                .key("file-rows")
                .no_scroll_anchor()
                .w_full()
                .gap(12.)
                .virtual_rows(
                    s.files.len().div_ceil(2),
                    172.,
                    |s: &State, r| s.files[2 * r].name.as_str().into(),
                    move |s: &State, r| {
                        let mut line = row().size(left_w, 172.).gap(12.);
                        for i in 2 * r..(2 * r + 2).min(s.files.len()) {
                            line = line.child(file_tile(s, t, i, (left_w - 12.) / 2.));
                        }
                        line
                    },
                )
                .virtual_rows_version(generation)
                .on_visible_rows(move |s: &mut State, rows| {
                    if generation == s.tile_gen {
                        s.request_tiles(2 * rows.start..(2 * rows.end).min(s.files.len()));
                    }
                    false
                }),
        );
    }

    let left = col()
        .size(left_w, BODY_H)
        .gap(14.)
        .child(top_bar)
        .child(grid);

    // Right pane: Batch selection mode OR Normal preview + zone + hold-to-print
    let deleted = s.hold_completed(HoldAction::DeleteSelected);
    let right = if s.batch_mode || deleted {
        let chosen = &s.batch_sel;
        let has_rename = chosen.len() == 1;
        let rename_h = if has_rename { 82. + 14. } else { 0. };
        let oled_h = BODY_H - 124. - 14. - rename_h;
        let mut sel_list = col()
            .size(right_w - 44., oled_h - 90.)
            .gap(10.)
            .scroll(ScrollSpec::default());
        if chosen.is_empty() {
            sel_list = sel_list.child(label(
                "Tap files on the left to select them.",
                18.,
                550.,
                t.oled_dim,
            ));
        } else {
            sel_list = sel_list.child(col().key("selected-files").w_full().gap(10.).virtual_rows(
                chosen.len(),
                54.,
                |s: &State, r| s.files[s.batch_sel[r]].name.as_str().into(),
                move |s: &State, r| {
                    let entry = &s.files[s.batch_sel[r]];
                    row()
                        .w(right_w - 44.)
                        .h(54.)
                        .padding(14.)
                        .radius(10.)
                        .center_y()
                        .fill(c(t.oled_card))
                        .child(
                            label(strip_ext(&entry.name), 19., 700., t.oled_ink)
                                .w(right_w - 170.)
                                .max_lines(1),
                        )
                        .child(spacer())
                        .child(label(format_size(entry.size), 15., 600., t.oled_dim))
                },
            ));
        }
        let mut pane = col().size(right_w, BODY_H).gap(14.).child(
            oled(t, right_w, oled_h)
                .gap(14.)
                .child(
                    row()
                        .w_full()
                        .child(label("SELECTION", 16., 700., t.oled_dim))
                        .child(spacer())
                        .child(label(
                            format!("{} SELECTED", chosen.len()),
                            16.,
                            700.,
                            ORANGE,
                        )),
                )
                .child(oled_rule(t))
                .child(sel_list),
        );
        if let &[idx] = chosen.as_slice() {
            let entry = &s.files[idx];
            let current = strip_ext(&entry.name).to_owned();
            let rename_box = key_box(
                t,
                right_w,
                82.,
                KeyStyle::Normal,
                true,
                row()
                    .padding(20.)
                    .center_y()
                    .child(
                        label(format!("Rename {current}"), 21., 750., t.ink)
                            .w(right_w - 130.)
                            .max_lines(1),
                    )
                    .child(spacer())
                    .child(label("EDIT →", 16., 700., BLUE)),
            );
            pane = pane.child(tap(rename_box, "batch-rename", move |s| {
                if generation != s.tile_gen || s.batch_sel != [idx] {
                    return;
                }
                s.open_osk(OskField::RenameFile(idx), "Rename file", current.clone());
            }));
        }
        let del_w = right_w - 224. - 14.;
        let del_title = if deleted {
            "Delete".into()
        } else if chosen.len() == 1 {
            "Delete file".into()
        } else {
            format!("Delete {} files", chosen.len())
        };
        pane.child(
            row()
                .size(right_w, 124.)
                .gap(14.)
                .child(key_button(
                    t,
                    "batch-done",
                    "Done",
                    224.,
                    124.,
                    KeyStyle::Dark,
                    true,
                    State::exit_batch,
                ))
                .child(if chosen.is_empty() && !deleted {
                    key_button(
                        t,
                        "batch-empty",
                        "Select files",
                        del_w,
                        124.,
                        KeyStyle::Normal,
                        false,
                        |_| {},
                    )
                } else {
                    hold_key(
                        s,
                        t,
                        "batch-delete",
                        HoldAction::DeleteSelected,
                        "HOLD",
                        del_title,
                        None,
                        del_w,
                        124.,
                        KeyStyle::Stop,
                        !deleted,
                    )
                }),
        )
    } else if let Some(entry) = s.selected.and_then(|i| s.files.get(i)) {
        // Reserve the same panel and controls even for the first read.
        let initial;
        let info = if let Some(info) = s.info.as_ref().or(s.previous_info.as_ref()) {
            info
        } else {
            initial = crate::gcode::Info {
                name: entry.name.clone(),
                revision: (entry.size, entry.modified),
                ..Default::default()
            };
            &initial
        };
        let oled_h = BODY_H - 124. - 14.;
        let size_str = format_size(info.revision.0);
        let mod_str = format_modified(info.revision.1);
        let mat = info.material.as_deref().unwrap_or("FDM");
        let head_right = if s.info.is_none() && s.previous_info.is_none() {
            String::new()
        } else if info.dual {
            format!("{mat} · DUAL NOZZLE")
        } else {
            format!("{mat} · SINGLE NOZZLE")
        };
        let noz_str = match (info.dual, info.nozzle, info.nozzle_right) {
            (true, Some(l), Some(r)) => format!("{l}°/{r}°"),
            (_, Some(n), _) => format!("{n}°"),
            _ => "—".into(),
        };
        let bed_str = info.bed.map_or_else(|| "—".into(), |b| format!("{b}°"));
        let col_w = (right_w - 44. - 36.) / 4.;

        let preview_oled = oled(t, right_w, oled_h)
            .gap(10.)
            .child(
                row()
                    .w_full()
                    .child(
                        mono(strip_ext(&info.name).to_ascii_uppercase(), 14., 600., t.oled_dim)
                            .w(right_w - 280.)
                            .max_lines(1),
                    )
                    .child(spacer())
                    .child(mono(head_right, 14., 600., t.oled_dim)),
            )
            .child(preview_box(s, t, right_w - 44., oled_h - 178.))
            .child(
                row()
                    .w_full()
                    .child(mono(size_str, 13., 600., t.oled_dim))
                    .child(spacer())
                    .child(mono(
                        if mod_str.is_empty() {
                            String::new()
                        } else {
                            format!("MODIFIED {mod_str}")
                        },
                        13.,
                        600.,
                        t.oled_dim,
                    )),
            )
            .child(oled_rule(t))
            .child(
                row()
                    .w_full()
                    .gap(12.)
                    .child(metric_col(
                        col_w,
                        "TIME",
                        info.seconds.map_or_else(|| "—".into(), time),
                        t.oled_dim,
                        t.oled_ink,
                    ))
                    .child(metric_col(
                        col_w,
                        "WEIGHT",
                        info.grams
                            .map_or_else(|| "—".into(), |g| format!("{g:.0} g")),
                        BLUE,
                        t.oled_ink,
                    ))
                    .child(metric_col(col_w, "NOZZLE", noz_str, ORANGE, t.oled_ink))
                    .child(metric_col(col_w, "BED", bed_str, GREEN, t.oled_ink)),
            );

        let whole_limited = info.bed.is_some_and(|b| b > 80);
        let whole = !whole_limited && s.whole_bed;
        let zone_w = 224.;
        let print_w = right_w - zone_w - 14.;
        let zone_box = key_box(
            t,
            zone_w,
            124.,
            KeyStyle::Normal,
            !whole_limited,
            col()
                .padding(16.)
                .child(
                    row()
                        .w_full()
                        .center_y()
                        .child(dot(if whole { GREEN } else { BLUE }))
                        .child(spacer())
                        .child(label(
                            if whole { "≤ 80°" } else { "≤ 110°" },
                            15.,
                            700.,
                            if whole { GREEN } else { BLUE },
                        )),
                )
                .child(spacer())
                .child(label(
                    if whole { "Whole bed" } else { "Inner bed" },
                    22.,
                    750.,
                    t.ink,
                ))
                .child(label(
                    if whole_limited {
                        "Inner required"
                    } else {
                        "Bed zone"
                    },
                    15.,
                    600.,
                    t.dim,
                )),
        );
        let zone_btn = if whole_limited || s.preview_pending() {
            zone_box
        } else {
            tap(zone_box, "toggle-zone", State::toggle_whole_bed)
        };

        let start_title = if s.show_loading() {
            "Reading G-code…"
        } else if s.status.read_only {
            "Controls locked"
        } else if s.status.busy && !s.hold_completed(HoldAction::StartPrint) {
            "Preparing…"
        } else {
            "Hold to print"
        };
        let start_btn = hold_key(
            s,
            t,
            "hold-start-print",
            HoldAction::StartPrint,
            "HOLD",
            start_title,
            None,
            print_w,
            124.,
            KeyStyle::Orange,
            s.status.connected && !s.status.busy && !s.show_loading(),
        );

        col()
            .size(right_w, BODY_H)
            .gap(14.)
            .child(preview_oled)
            .child(
                row()
                    .size(right_w, 124.)
                    .gap(14.)
                    .child(zone_btn)
                    .child(start_btn),
            )
    } else {
        oled(t, right_w, BODY_H)
            .center()
            .child(preview_box(s, t, right_w - 44., BODY_H - 44.))
    };

    row().size(FULL_W, BODY_H).gap(14.).child(left).child(right)
}

pub(super) fn job(s: &State, t: Theme, phase: Phase) -> El {
    use Phase::*;
    let st = &s.status;
    let done = matches!(phase, Complete | Stopped | Failed);
    let ready = st.ready() && s.feedback_phase().is_none();
    let dual = s.info.as_ref().is_some_and(|i| i.dual) || (st.targets[0] > 0 && st.targets[1] > 0);
    let active_noz = st.tool.min(1);
    let zone = if st.whole { "WHOLE BED" } else { "INNER BED" };

    let title = match phase {
        Complete => "PRINT COMPLETE",
        Failed => "PRINT FAILED",
        Stopped => "PRINT STOPPED",
        Starting => "STARTING",
        Heating => "HEATING",
        Pausing => "PAUSING",
        Paused => "PAUSED",
        Resuming => "RESUMING",
        Stopping => "STOPPING",
        _ => "PRINTING",
    };

    let pct = (st.progress * 100.).clamp(0., 100.);

    if phase == Complete && (s.auto_standby || s.standby_seconds == Some(0)) {
        return options::cooldown(s, t);
    }
    if done {
        let ok = phase == Complete;
        let accent = if ok { GREEN } else { ORANGE };
        let oled_h = FULL_H - 168. - 16.;
        let info = s.info.as_ref();
        let right_col = col()
            .w(FULL_W - 500. - 72.)
            .gap(14.)
            .child(label(format!("{title} · {pct:.0}%"), 44., 800., accent))
            .child(label(display_name(s), 28., 750., t.oled_ink).w_full().max_lines(1))
            .child(oled_rule(t))
            .child(
                row()
                    .w_full()
                    .gap(20.)
                    .child(metric_col(
                        260.,
                        "PRINT TIME",
                        time(st.elapsed),
                        t.oled_dim,
                        t.oled_ink,
                    ))
                    .child(metric_col(260., "BED ZONE", zone, t.oled_dim, t.oled_ink)),
            )
            .child(
                row()
                    .w_full()
                    .gap(20.)
                    .child(metric_col(
                        260.,
                        "MATERIAL",
                        info.and_then(|m| m.material.clone())
                            .unwrap_or_else(|| "—".into()),
                        t.oled_dim,
                        t.oled_ink,
                    ))
                    .child(metric_col(
                        260.,
                        "WEIGHT",
                        info.and_then(|m| m.grams)
                            .map_or_else(|| "—".into(), |g| format!("{g:.0} g")),
                        t.oled_dim,
                        t.oled_ink,
                    )),
            );

        let top = oled(t, FULL_W, oled_h)
            .gap(16.)
            .child(
                row()
                    .w_full()
                    .h(24.)
                    .center_y()
                    .child(
                        row()
                            .center_y()
                            .gap(8.)
                            .child(
                                el().size(9., 9.)
                                    .radius(if ok { 4.5 } else { 2. })
                                    .fill(c(accent)),
                            )
                            .child(mono(title, 15., 700., accent)),
                    )
                    .child(spacer())
                    .child(mono(display_name(s), 15., 600., t.oled_dim)),
            )
            .child(
                row()
                    .w_full()
                    .grow(1.)
                    .center_y()
                    .gap(28.)
                    .child(preview_box(s, t, 460., oled_h - 90.))
                    .child(right_col),
            );

        let btn_w = (FULL_W - 14.) / 2.;
        let (_, _, _, back_ink, _) = KeyStyle::Orange.colors(t, ready);
        let back_box = key_box(
            t,
            btn_w,
            168.,
            KeyStyle::Orange,
            ready,
            col()
                .w_full()
                .h_full()
                .padding(20.)
                .child(ring(back_ink))
                .child(spacer())
                .child(label("Back to files", 30., 800., back_ink)),
        );
        let back_btn = if ready {
            tap(back_box, "back-to-files", |s| s.send(Command::Finish))
        } else {
            back_box
        };
        return col().size(FULL_W, FULL_H).gap(16.).child(top).child(
            row()
                .size(FULL_W, 168.)
                .gap(14.)
                .child(hold_key(
                    s,
                    t,
                    "hold-print-again",
                    HoldAction::PrintAgain,
                    "HOLD",
                    "Hold to print again",
                    None,
                    btn_w,
                    168.,
                    KeyStyle::Normal,
                    ready && s.info.is_some(),
                ))
                .child(back_btn),
        );
    }

    // Active print: full-width OLED cockpit + unified 5-key bottom deck
    let deck_h = 224.;
    let oled_h = FULL_H - deck_h - 16.;
    let paused = phase == Paused;
    let active = ready && matches!(phase, Printing | Paused);
    let accent = if paused { BLUE } else { ORANGE };

    let rem_secs = crate::machine::remaining_seconds(
        s.info.as_ref().and_then(|i| i.seconds),
        st.elapsed,
        st.progress,
    );
    let rem_text = rem_secs
        .map(|sec| format!("{} left", time(sec)))
        .unwrap_or_else(|| "—".into());
    let elapsed_text = match rem_secs.filter(|_| !paused).and_then(finish_time) {
        Some(done) => format!("Elapsed {} · Done {done}", time(st.elapsed)),
        None => format!("Elapsed {}", time(st.elapsed)),
    };

    let bar_w = FULL_W - 480. - 76.;
    let m_w = (bar_w - 36.) / 4.;
    let z_readout = if dual {
        format!("{:+.2} / {:+.2}", st.offsets[0], st.offsets[1])
    } else {
        format!("{:+.2} mm", st.offsets[active_noz])
    };
    let fmt_t = |i: usize| -> String {
        let goal = match st.targets[i] {
            0 => "Off".into(),
            v => format!("{v}°"),
        };
        format!("{:.0}°/{goal}", st.actual[i])
    };

    let temp_col = |k: &str, i: usize, k_rgb: u32| -> El {
        let goal = match st.targets[i] {
            0 => "/Off".into(),
            v => format!("/{v}"),
        };
        col().w(m_w).gap(4.).child(mono(k, 12., 600., k_rgb)).child(
            row()
                .w(m_w)
                .items_baseline()
                .child(mono(format!("{:.0}°", st.actual[i]), 19., 700., t.oled_ink))
                .child(mono(goal, 19., 400., t.oled_dim)),
        )
    };

    let telemetry = col()
        .w(bar_w)
        .gap(16.)
        .child(
            row()
                .w_full()
                .items_end()
                .child(mono(format!("{pct:.0}%"), 76., 700., t.oled_ink))
                .child(spacer())
                .child(
                    col()
                        .items_end()
                        .pb(10.)
                        .gap(4.)
                        .child(mono(rem_text, 24., 700., t.oled_ink))
                        .child(mono(elapsed_text, 15., 600., t.oled_dim)),
                ),
        )
        .child(
            el().size(bar_w, 16.).radius(5.).fill(c(0x1d2026)).child(
                el().key("job-bar-fill")
                    .size(bar_w * st.progress.clamp(0., 1.), 16.)
                    .radius(5.)
                    .fill(c(accent)),
            ),
        )
        .child(
            row()
                .w_full()
                .gap(12.)
                .child(temp_col(
                    "LEFT NOZ",
                    0,
                    if dual || active_noz == 0 {
                        ORANGE
                    } else {
                        t.oled_dim
                    },
                ))
                .child(temp_col(
                    "RIGHT NOZ",
                    1,
                    if dual || active_noz == 1 {
                        ORANGE
                    } else {
                        t.oled_dim
                    },
                ))
                .child(temp_col("BED", 2, GREEN))
                .child(metric_col(
                    m_w,
                    if dual { "Z L / R" } else { "Z OFFSET" },
                    z_readout,
                    BLUE,
                    t.oled_ink,
                )),
        );

    let mut top = oled(t, FULL_W, oled_h)
        .gap(14.)
        .child(
            row()
                .key("job-top-bar")
                .w_full()
                .h(24.)
                .center_y()
                .child(status_dot(accent, format!("{title} · {zone}"), 15.).key("job-status-badge"))
                .child(spacer())
                .child(mono(
                    format!(
                        "{} · {}",
                        display_name(s),
                        if dual {
                            "DUAL NOZZLE"
                        } else if active_noz == 0 {
                            "LEFT NOZZLE"
                        } else {
                            "RIGHT NOZZLE"
                        }
                    ),
                    14.,
                    600.,
                    t.oled_dim,
                )),
        )
        .child(
            row()
                .w_full()
                .grow(1.)
                .center_y()
                .gap(28.)
                .child(options::preview(s, t, oled_h - 86.))
                .child(telemetry),
        );

    if s.auto_standby {
        top = top.child(options::badge().absolute(FULL_W - 404., oled_h - 90.));
    }
    let stop_w = 196.;
    let key_w = (FULL_W - stop_w - 14. * 4.) / 4.;

    let param_key = |id: &str,
                     title_txt: &str,
                     sub_txt: String,
                     style: KeyStyle,
                     enabled: bool,
                     action: Box<dyn Fn(&mut State)>|
     -> El {
        let (_, _, _, ink, sub_ink) = style.colors(t, enabled);
        let box_el = key_box(
            t,
            key_w,
            deck_h,
            style,
            enabled,
            col()
                .padding(18.)
                .child(ring(ink))
                .child(spacer())
                .child(label(title_txt, 22., 750., ink))
                .child(
                    mono(sub_txt, 15., 600., sub_ink)
                        .w(key_w - 36.)
                        .max_lines(1),
                ),
        );
        if enabled {
            tap(box_el, id, move |s| action(s))
        } else {
            box_el
        }
    };

    let noz_title = if dual {
        "Nozzles"
    } else if active_noz == 0 {
        "Left nozzle"
    } else {
        "Right nozzle"
    };
    let noz_sub = if dual {
        format!("L {:.0}° · R {:.0}°", st.actual[0], st.actual[1])
    } else {
        fmt_t(active_noz)
    };
    let z_sub = if dual {
        format!("L {:+.2} · R {:+.2}", st.offsets[0], st.offsets[1])
    } else {
        format!("{:+.2} mm", st.offsets[active_noz])
    };

    let pause_btn = if paused {
        let pause_style = KeyStyle::Dark;
        let (_, _, _, p_ink, p_sub) = pause_style.colors(t, active);
        let pause_box = key_box(
            t,
            key_w,
            deck_h,
            pause_style,
            active,
            col()
                .padding(18.)
                .child(dot(GREEN))
                .child(spacer())
                .child(label("Resume", 28., 800., p_ink))
                .child(label("Continue", 16., 600., p_sub)),
        );
        if active {
            tap(pause_box, "job-pause", |s| s.send(Command::Resume))
        } else {
            pause_box
        }
    } else {
        hold_key(
            s,
            t,
            "job-pause",
            HoldAction::PausePrint,
            "HOLD",
            "Pause",
            Some("Pause print".into()),
            key_w,
            deck_h,
            KeyStyle::Dark,
            active,
        )
    };

    let deck = row()
        .size(FULL_W, deck_h)
        .gap(14.)
        .child(param_key(
            "job-nozzle",
            noz_title,
            noz_sub,
            KeyStyle::Orange,
            active,
            Box::new(move |s| s.edit_target(active_noz)),
        ))
        .child(param_key(
            "job-bed",
            "Bed",
            fmt_t(2),
            KeyStyle::Green,
            active,
            Box::new(|s| s.edit_target(2)),
        ))
        .child(param_key(
            "job-z",
            "Z offset",
            z_sub,
            KeyStyle::Blue,
            active,
            Box::new(move |s| s.modal = Some(Modal::Offset(active_noz))),
        ))
        .child(pause_btn)
        .child(hold_key(
            s,
            t,
            "job-stop",
            HoldAction::StopPrint,
            "HOLD",
            "Stop",
            Some("End job".into()),
            stop_w,
            deck_h,
            KeyStyle::Stop,
            st.connected && phase != Stopping,
        ));

    col().size(FULL_W, FULL_H).gap(16.).child(top).child(deck)
}
