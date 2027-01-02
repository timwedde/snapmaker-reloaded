use super::*;
use crate::{
    app::{Modal, Selector},
    camera::{BRIGHTNESS, EXPOSURE, FLICKER, RESOLUTIONS, WHITE_BALANCE},
    view::settings::setting_row,
};

pub(super) const CAMERA_ICON: &str =
    "M23 19a2 2 0 0 1-2 2H3a2 2 0 0 1-2-2V8a2 2 0 0 1 2-2h4l2-3h6l2 3h4a2 2 0 0 1 2 2zM12 9a4 4 0 1 0 0 8a4 4 0 1 0 0-8";

fn light_is_on(s: &State) -> bool {
    s.pending_light
        .or(s.status.brightness)
        .unwrap_or(100)
        > 0
}

fn live_feed(s: &State, t: Theme, w: f32, h: f32) -> El {
    let mut stage = el()
        .size(w, h)
        .radius(10.)
        .fill(c(0x07080a))
        .border(1., c(0x1f232c));
    if let Some(ratio) = s.camera.ratio {
        let fw = w.min(h * ratio);
        let fh = fw / ratio;
        stage = stage.child(
            row()
                .size(w, h)
                .center()
                .child(el().size(fw, fh).pixels(&s.camera.frame)),
        );
    } else if let Some(err) = &s.camera.error {
        stage = stage.child(
            col()
                .size(w, h)
                .center()
                .gap(8.)
                .child(mono("CAMERA ERROR", 16., 700., ORANGE))
                .child(
                    label(err, 16., 550., t.oled_dim)
                        .w(w - 40.)
                        .max_lines(2),
                ),
        );
    } else {
        stage = stage.child(
            col()
                .size(w, h)
                .center()
                .gap(8.)
                .child(mono("STARTING CAMERA…", 16., 700., t.oled_dim)),
        );
    }
    let deg = s.camera.config.rotation_deg();
    if deg != 0 && s.camera.ratio.is_some() {
        stage = stage.child(
            row()
                .absolute(10., h - 34.)
                .padding(6.)
                .radius(8.)
                .fill(c(0x0b0c0e).alpha(0.78))
                .border(1., c(WHITE).alpha(0.12))
                .child(mono(format!("{deg}°"), 13., 700., t.oled_dim)),
        );
    }
    stage
}

fn preview_oled(s: &State, t: Theme, w: f32, h: f32, enlarged: bool) -> El {
    let inner_w = w - 40.;
    let stage_h = h - 68.;
    if !s.camera.connected {
        return oled(t, w, h)
            .gap(10.)
            .child(
                row()
                    .w(inner_w)
                    .child(mono("USB CAMERA", 15., 700., t.oled_dim))
                    .child(spacer())
                    .child(mono("NOT CONNECTED", 15., 600., t.oled_dim)),
            )
            .child(
                col()
                    .size(inner_w, stage_h)
                    .radius(10.)
                    .fill(c(0x07080a))
                    .border(1., c(0x1f232c))
                    .center()
                    .gap(10.)
                    .child(icon(CAMERA_ICON, 44., 0x6c727f))
                    .child(mono("NO CAMERA DETECTED", 16., 700., t.oled_ink))
                    .child(label(
                        "Plug a USB UVC camera into the side USB-A port",
                        16.,
                        550.,
                        t.oled_dim,
                    )),
            );
    }

    let (rw, rh, _) = s.camera.config.resolution_dims();
    let fps_txt = if s.camera.fps >= 1.0 {
        format!("{} FPS", s.camera.fps.round() as u32)
    } else {
        "30 FPS".into()
    };
    let night = !light_is_on(s);
    let right_txt = if s.camera.name.is_empty() {
        "USB CAMERA".into()
    } else {
        let upper = s.camera.name.to_uppercase();
        if night {
            format!("IR NIGHT · {upper}")
        } else if enlarged {
            format!("ENCLOSURE LIGHT ON · {upper}")
        } else {
            upper
        }
    };

    let stage = live_feed(s, t, inner_w, stage_h);
    let interactive_stage = if enlarged {
        tap(stage, "cam-stage-shrink", |s| {
            if s.modal == Some(Modal::CameraTune) {
                s.modal = None;
            } else {
                s.camera.full = false;
                s.camera.sync_config();
            }
        })
    } else {
        tap(stage, "cam-stage-enlarge", |s| {
            s.camera.full = true;
            s.camera.sync_config();
        })
    };

    oled(t, w, h)
        .gap(10.)
        .child(
            row()
                .w(inner_w)
                .child(status_dot(GREEN, format!("LIVE · {rw}×{rh} · {fps_txt}"), 15.))
                .child(spacer())
                .child(mono(right_txt, 15., 600., t.oled_dim).max_lines(1)),
        )
        .child(interactive_stage)
}

fn bright_index(s: &State) -> usize {
    match s.selector_preview {
        Some((Selector::CamBright, i)) => i,
        _ => usize::from(s.camera.config.brightness),
    }
    .min(BRIGHTNESS.len() - 1)
}

fn exp_index(s: &State) -> usize {
    match s.selector_preview {
        Some((Selector::CamExp, i)) => i,
        _ => usize::from(s.camera.config.exposure),
    }
    .min(EXPOSURE.len() - 1)
}

fn wb_index(s: &State) -> usize {
    match s.selector_preview {
        Some((Selector::CamWb, i)) => i,
        _ => usize::from(s.camera.config.white_balance),
    }
    .min(WHITE_BALANCE.len() - 1)
}

fn tune_row(t: Theme, w: f32, h: f32, title: &str, subtitle: &str, right: El) -> El {
    key_box_with(
        t,
        w,
        h,
        16.,
        4.,
        KeyStyle::Normal,
        true,
        false,
        row()
            .padding(16.)
            .center_y()
            .child(
                col()
                    .gap(3.)
                    .child(label(title, 21., 750., t.ink))
                    .child(label(subtitle, 15., 550., t.dim)),
            )
            .child(spacer())
            .child(right),
    )
}

fn tune_controls(s: &State, t: Theme, w: f32, row_h: f32, btn_h: f32) -> El {
    let b = BRIGHTNESS[bright_index(s)];
    let b_sign = if b >= 0 { "+" } else { "" };
    let exp_sub = EXPOSURE[exp_index(s)].2;
    let wb_sub = WHITE_BALANCE[wb_index(s)].2;
    let half = (w - 12.) / 2.;
    col()
        .w(w)
        .gap(10.)
        .child(tune_row(
            t,
            w,
            row_h,
            "Brightness",
            &format!("UVC brightness ({b_sign}{b})"),
            selector(s, t, Selector::CamBright),
        ))
        .child(tune_row(
            t,
            w,
            row_h,
            "Exposure",
            exp_sub,
            selector(s, t, Selector::CamExp),
        ))
        .child(tune_row(
            t,
            w,
            row_h,
            "White balance",
            wb_sub,
            selector(s, t, Selector::CamWb),
        ))
        .child(
            row()
                .w(w)
                .gap(12.)
                .child(key_button(
                    t,
                    "cam-reset",
                    "Reset defaults",
                    half,
                    btn_h,
                    KeyStyle::Normal,
                    true,
                    |s| s.reset_camera_tuning(),
                ))
                .child(key_button(
                    t,
                    "cam-tune-done",
                    "Done",
                    half,
                    btn_h,
                    KeyStyle::Orange,
                    true,
                    |s| s.modal = None,
                )),
        )
}

pub(super) fn settings_rows(s: &State, t: Theme, right_w: f32, mut rows: El) -> El {
    rows = rows.child(preview_oled(s, t, right_w, 326., false));
    if !s.camera.connected {
        return rows;
    }
    let res_idx = match s.selector_preview {
        Some((Selector::CamRes, i)) => i,
        _ => usize::from(s.camera.config.resolution),
    }
    .min(RESOLUTIONS.len() - 1);
    let (rw, rh, _) = RESOLUTIONS[res_idx];
    let fl_idx = match s.selector_preview {
        Some((Selector::CamFlicker, i)) => i,
        _ => usize::from(s.camera.config.flicker),
    }
    .min(FLICKER.len() - 1);

    rows = rows
        .child(setting_row(
            t,
            right_w,
            "Rotation",
            "Match camera mounting orientation",
            false,
            selector(s, t, Selector::CamRotate),
        ))
        .child(setting_row(
            t,
            right_w,
            "Resolution",
            &format!("MJPEG · {rw}×{rh} @ 30 fps"),
            false,
            selector(s, t, Selector::CamRes),
        ))
        .child(setting_row(
            t,
            right_w,
            "Anti-flicker",
            &format!("Power line frequency · {}", FLICKER[fl_idx]),
            false,
            selector(s, t, Selector::CamFlicker),
        ))
        .child(tap(
            setting_row(
                t,
                right_w,
                "Image tuning",
                &s.camera.config.tuning_summary(),
                true,
                label("ADJUST →", 16., 700., BLUE),
            ),
            "open-cam-tune",
            |s| s.modal = Some(Modal::CameraTune),
        ));
    rows
}

pub(super) fn fullscreen(s: &State, t: Theme, w: f32, h: f32) -> El {
    let pad = 20.;
    let inner_w = w - pad * 2.;
    let bar_h = 84.;
    let oled_h = h - pad * 2. - bar_h - 14.;
    let key_w = (inner_w - 28.) / 3.;
    let light_on = light_is_on(s);
    let light_style = if light_on {
        KeyStyle::Pressed
    } else {
        KeyStyle::Normal
    };
    let (_, _, _, l_ink, _) = light_style.colors(t, s.status.ready() && s.status.has_light);

    let rot_key = tap(
        key_box(
            t,
            key_w,
            bar_h,
            KeyStyle::Normal,
            true,
            row()
                .padding(22.)
                .center_y()
                .child(label("Rotate", 23., 750., t.ink))
                .child(spacer())
                .child(mono(format!("{}°", s.camera.config.rotation_deg()), 18., 700., t.dim)),
        ),
        "cam-full-rot",
        |s| s.cycle_camera_rotation(),
    );
    let light_enabled = s.status.ready() && s.status.has_light;
    let light_box = key_box(
        t,
        key_w,
        bar_h,
        light_style,
        light_enabled,
        row()
            .padding(22.)
            .center_y()
            .child(label("Enclosure light", 23., 750., l_ink))
            .child(spacer())
            .child(dot(if light_on { ORANGE } else { 0x8d8c84 })),
    );
    let light_key = if light_enabled {
        tap(light_box, "cam-full-light", |s| s.toggle_camera_light())
    } else {
        light_box
    };
    let tune_key = tap(
        key_box(
            t,
            key_w,
            bar_h,
            KeyStyle::Normal,
            true,
            row()
                .padding(22.)
                .center_y()
                .child(label("Image tuning", 23., 750., t.ink))
                .child(spacer())
                .child(mono("→", 20., 700., t.dim)),
        ),
        "cam-full-tune",
        |s| s.modal = Some(Modal::CameraTune),
    );

    let mut overlay = el()
        .key(format!("cam-fullscreen-{}", s.dark))
        .absolute(0., 0.)
        .size(w, h)
        .fill(c(t.chassis))
        .child(
            col()
                .absolute(pad, pad)
                .size(inner_w, h - pad * 2.)
                .gap(14.)
                .child(preview_oled(s, t, inner_w, oled_h, true))
                .child(
                    row()
                        .w(inner_w)
                        .gap(14.)
                        .child(rot_key)
                        .child(light_key)
                        .child(tune_key),
                ),
        );

    if s.modal == Some(Modal::CameraTune) {
        let sheet_w = inner_w;
        let sheet_inner = sheet_w - 36.;
        let sheet_h = 352.;
        let sheet = col()
            .key("cam-tune-sheet")
            .absolute(pad, h - pad - sheet_h)
            .size(sheet_w, sheet_h)
            .padding(16.)
            .radius(22.)
            .fill(c(t.chassis))
            .border(2., c(t.oled_bezel))
            .shadow(16., 40., c(0x000000).alpha(0.55))
            .on_press(|_: &mut State, _: &mut Tx| {})
            .child(tune_controls(s, t, sheet_inner, 74., 66.))
            .transition(Transition::offset(0., 380.));
        overlay = overlay.child(sheet);
    }

    overlay
}

pub(super) fn tune_dialog(s: &State, t: Theme) -> El {
    let w = 820.;
    let inner = w - 48.;
    dialogs::dialog_shell(t, w)
        .child(
            oled(t, inner, 240.)
                .gap(10.)
                .child(
                    row()
                        .w(inner - 40.)
                        .child(mono("UVC IMAGE CONTROLS", 15., 700., GREEN))
                        .child(spacer())
                        .child(mono(
                            if s.camera.name.is_empty() {
                                "USB CAMERA".into()
                            } else {
                                s.camera.name.to_uppercase()
                            },
                            15.,
                            600.,
                            t.oled_dim,
                        )),
                )
                .child(live_feed(s, t, inner - 40., 176.)),
        )
        .child(tune_controls(s, t, inner, 84., 74.))
}

pub(super) fn print_preview(s: &State, t: Theme, w: f32, h: f32) -> El {
    tap(live_feed(s, t, w, h), "print-cam-enlarge", |s| {
        s.camera.full = true;
        s.camera.sync_config();
    })
}
