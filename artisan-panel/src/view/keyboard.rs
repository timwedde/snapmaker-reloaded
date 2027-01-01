use super::*;
use crate::app::HoldAction;

fn osk_key(
    t: Theme,
    id: impl Into<String>,
    title: impl Into<String>,
    font_size: f32,
    w: f32,
    h: f32,
    style: KeyStyle,
    enabled: bool,
    action: impl Fn(&mut State) + 'static,
) -> El {
    let (_, _, _, ink, _) = style.colors(t, enabled);
    let box_el = key_box_with(
        t,
        w,
        h,
        13.,
        5.,
        style,
        enabled,
        true,
        row().center().child(label(title, font_size, 750., ink)),
    );
    if enabled {
        tap(box_el, id, action)
    } else {
        box_el
    }
}

pub(super) fn keyboard(s: &State, t: Theme) -> Option<El> {
    let osk = s.osk.as_ref()?;
    let deck_w = FULL_W;
    let inner_w = deck_w - 36.;
    let rows: [&[&str]; 3] = match osk.symbols {
        2 => [
            &["[", "]", "{", "}", "#", "%", "^", "*", "+", "="],
            &["_", "\\", "|", "~", "<", ">", "$", "&", "@", "."],
            &[",", "?", "!", "'", "\"", "-", "/"],
        ],
        1 => [
            &["1", "2", "3", "4", "5", "6", "7", "8", "9", "0"],
            &["-", "/", ":", ";", "(", ")", "_", "&", "@", "."],
            &[",", "?", "!", "'", "\"", "+", "="],
        ],
        _ => [
            &["q", "w", "e", "r", "t", "y", "u", "i", "o", "p"],
            &["a", "s", "d", "f", "g", "h", "j", "k", "l"],
            &["z", "x", "c", "v", "b", "n", "m"],
        ],
    };

    let ch = |raw: &str| -> String {
        if osk.shift && osk.symbols == 0 {
            raw.to_ascii_uppercase()
        } else {
            raw.to_owned()
        }
    };

    let shown = if osk.secret {
        "•".repeat(osk.value.chars().count())
    } else {
        osk.value.clone()
    };

    let wifi = osk.field == crate::app::OskField::Wifi;
    let limit = if wifi { 63 } else { 36 };
    let top_h = 104.;
    let clear_w = 166.;
    let input_w = inner_w - (clear_w + 12.) * if wifi { 2. } else { 1. };
    let input_oled = oled(t, input_w, top_h)
        .padding(16.)
        .gap(4.)
        .child(
            row()
                .w_full()
                .child(
                    mono(osk.label.to_ascii_uppercase(), 14., 600., t.oled_dim)
                        .w(input_w - 254.)
                        .max_lines(1),
                )
                .child(spacer())
                .child(mono("TAP OUTSIDE TO CANCEL", 13., 600., t.oled_dim)),
        )
        .child(
            row()
                .w_full()
                .center_y()
                .gap(4.)
                .child(
                    mono(shown, 32., 700., t.oled_ink)
                        .max_w(input_w - 50.)
                        .max_lines(1)
                        .elide_head(),
                )
                .child(el().size(3., 34.).radius(1.5).fill(c(ORANGE))),
        );

    let mut top = row().w_full().gap(12.).child(input_oled);
    if wifi {
        let face = col()
            .w_full()
            .h_full()
            .padding(16.)
            .child(row().size(28., 28.).center().child(dot(if osk.secret {
                0x66676b
            } else {
                ORANGE
            })))
            .child(spacer())
            .child(label("Show", 23., 750., t.dark_ink));
        top = top.child(tap(
            key_box(t, clear_w, top_h, KeyStyle::Dark, true, face),
            "osk-show",
            |s| {
                if let Some(o) = &mut s.osk {
                    o.secret = !o.secret;
                }
            },
        ));
    }
    let clear_btn = hold_key(
        s,
        t,
        "osk-clear",
        HoldAction::ClearOsk,
        "HOLD",
        "Clear",
        None,
        clear_w,
        top_h,
        KeyStyle::Dark,
        !osk.value.is_empty(),
    );

    let key_h = 78.;
    let gap = 9.;

    let build_row = |keys: &[&str], pad_x: f32| -> El {
        let avail = inner_w - pad_x * 2.;
        let kw = (avail - gap * (keys.len() as f32 - 1.)) / keys.len() as f32;
        let mut r = row().w_full().center_y().gap(gap).px(pad_x);
        for &k in keys {
            let text_val = ch(k);
            let insert = text_val.clone();
            r = r.child(osk_key(
                t,
                format!("osk-{k}-{}", osk.symbols),
                text_val,
                27.,
                kw,
                key_h,
                KeyStyle::Normal,
                true,
                move |s| {
                    if let Some(o) = &mut s.osk
                        && o.value.len() < limit
                    {
                        o.value.push_str(&insert);
                        if o.shift && o.symbols == 0 {
                            o.shift = false;
                        }
                    }
                },
            ));
        }
        r
    };

    let row0 = build_row(rows[0], 0.);
    let row1 = build_row(rows[1], if osk.symbols == 0 { 38. } else { 0. });

    // Row 2: [Shift / #+= / 123] + 7 keys + [Backspace]
    let mod_w = 152.;
    let r2_keys = rows[2];
    let r2_kw = (inner_w - mod_w * 2. - gap * (r2_keys.len() as f32 + 1.)) / r2_keys.len() as f32;
    let left_mod_style = if (osk.shift && osk.symbols == 0) || osk.symbols == 2 {
        KeyStyle::Pressed
    } else {
        KeyStyle::Dark
    };
    let (_, _, _, lm_ink, _) = left_mod_style.colors(t, true);
    let left_mod_face = match osk.symbols {
        1 => row().center().child(label("#+=", 22., 750., lm_ink)),
        2 => row().center().child(label("123", 22., 750., lm_ink)),
        _ => row()
            .center()
            .child(icon("M12 4L4 13H9V20H15V13H20Z", 26., lm_ink)),
    };
    let left_mod = tap(
        key_box_with(
            t,
            mod_w,
            key_h,
            13.,
            5.,
            left_mod_style,
            true,
            true,
            left_mod_face,
        ),
        "osk-shift",
        |s| {
            if let Some(o) = &mut s.osk {
                match o.symbols {
                    1 => o.symbols = 2,
                    2 => o.symbols = 1,
                    _ => o.shift = !o.shift,
                }
            }
        },
    );
    let mut row2 = row().w_full().gap(gap).child(left_mod);
    for &k in r2_keys {
        let text_val = ch(k);
        let insert = text_val.clone();
        row2 = row2.child(osk_key(
            t,
            format!("osk2-{k}-{}", osk.symbols),
            text_val,
            27.,
            r2_kw,
            key_h,
            KeyStyle::Normal,
            true,
            move |s| {
                if let Some(o) = &mut s.osk
                    && o.value.len() < limit
                {
                    o.value.push_str(&insert);
                    if o.shift && o.symbols == 0 {
                        o.shift = false;
                    }
                }
            },
        ));
    }
    let (_, _, _, bsp_ink, _) = KeyStyle::Dark.colors(t, true);
    row2 = row2.child(tap(
        key_box_with(
            t,
            mod_w,
            key_h,
            13.,
            5.,
            KeyStyle::Dark,
            true,
            true,
            row().center().child(label("⌫", 28., 750., bsp_ink)),
        ),
        "osk-bsp",
        |s| {
            if let Some(o) = &mut s.osk {
                o.value.pop();
            }
        },
    ));

    // Row 3: [123 / ABC] + [Space] + [Done]
    let sym_w = 186.;
    let done_w = 248.;
    let space_w = inner_w - sym_w - done_w - gap * 2.;
    let row3 = row()
        .w_full()
        .gap(gap)
        .child(osk_key(
            t,
            "osk-sym",
            if osk.symbols > 0 { "ABC" } else { "123" },
            23.,
            sym_w,
            key_h,
            KeyStyle::Dark,
            true,
            |s| {
                if let Some(o) = &mut s.osk {
                    o.symbols = if o.symbols > 0 { 0 } else { 1 };
                }
            },
        ))
        .child(osk_key(
            t,
            "osk-space",
            "Space",
            23.,
            space_w,
            key_h,
            KeyStyle::Normal,
            true,
            move |s| {
                if let Some(o) = &mut s.osk
                    && o.value.len() < limit
                {
                    o.value.push(' ');
                }
            },
        ))
        .child(osk_key(
            t,
            "osk-done",
            if wifi { "Connect" } else { "Done" },
            23.,
            done_w,
            key_h,
            KeyStyle::Orange,
            if wifi {
                (8..=63).contains(&osk.value.len())
            } else {
                !osk.value.trim().is_empty()
            },
            State::commit_osk,
        ));

    Some(
        col()
            .w(deck_w)
            .padding(18.)
            .gap(12.)
            .radius(22.)
            .fill(c(t.chassis))
            .border(2., c(t.oled_bezel))
            .shadow(20., 60., c(0x000000).alpha(0.60))
            .on_press(|_: &mut State, _: &mut Tx| {})
            .child(top.child(clear_btn))
            .child(row0)
            .child(row1)
            .child(row2)
            .child(row3),
    )
}
