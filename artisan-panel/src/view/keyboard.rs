use super::*;
use crate::app::HoldAction;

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

    let top_h = 100.;
    let clear_w = 166.;
    let input_oled = oled(t, inner_w - clear_w - 12., top_h)
        .padding(16.)
        .gap(4.)
        .child(
            row()
                .w_full()
                .child(mono(osk.label.to_ascii_uppercase(), 14., 600., t.oled_dim))
                .child(spacer())
                .child(mono("TAP OUTSIDE TO CANCEL", 13., 600., t.oled_dim)),
        )
        .child(
            row()
                .w_full()
                .center_y()
                .gap(4.)
                .child(label(shown, 32., 750., t.oled_ink).elide_middle())
                .child(el().size(3., 34.).radius(1.5).fill(c(ORANGE))),
        );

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
            r = r.child(key_button(
                t,
                format!("osk-{k}-{}", osk.symbols),
                text_val,
                kw,
                key_h,
                KeyStyle::Normal,
                true,
                move |s| {
                    if let Some(o) = &mut s.osk
                        && o.value.len() < 36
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
        key_box(t, mod_w, key_h, left_mod_style, true, left_mod_face),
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
        row2 = row2.child(key_button(
            t,
            format!("osk2-{k}-{}", osk.symbols),
            text_val,
            r2_kw,
            key_h,
            KeyStyle::Normal,
            true,
            move |s| {
                if let Some(o) = &mut s.osk
                    && o.value.len() < 36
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
        key_box(
            t,
            mod_w,
            key_h,
            KeyStyle::Dark,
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
        .child(key_button(
            t,
            "osk-sym",
            if osk.symbols > 0 { "ABC" } else { "123" },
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
        .child(key_button(
            t,
            "osk-space",
            "Space",
            space_w,
            key_h,
            KeyStyle::Normal,
            true,
            |s| {
                if let Some(o) = &mut s.osk
                    && o.value.len() < 36
                {
                    o.value.push(' ');
                }
            },
        ))
        .child(key_button(
            t,
            "osk-done",
            "Done",
            done_w,
            key_h,
            KeyStyle::Orange,
            !osk.value.trim().is_empty(),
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
            .child(row().w_full().gap(12.).child(input_oled).child(clear_btn))
            .child(row0)
            .child(row1)
            .child(row2)
            .child(row3),
    )
}
