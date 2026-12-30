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

    let top_h = 100.;
    let clear_w = 166.;
    let input_oled = oled(t, inner_w - clear_w - 12., top_h)
        .padding(16.)
        .gap(4.)
        .child(
            row()
                .w_full()
                .child(label(osk.label.to_ascii_uppercase(), 15., 700., t.oled_dim))
                .child(spacer())
                .child(label("TAP OUTSIDE TO CANCEL", 14., 650., t.oled_dim)),
        )
        .child(
            row()
                .w_full()
                .center_y()
                .child(label(format!("{}|", osk.value), 32., 750., t.oled_ink).elide_middle()),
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
    let left_mod_label = match osk.symbols {
        1 => "#+=",
        2 => "123",
        _ => "Shift",
    };
    let left_mod_style = if (osk.shift && osk.symbols == 0) || osk.symbols == 2 {
        KeyStyle::Pressed
    } else {
        KeyStyle::Dark
    };
    let mut row2 = row().w_full().gap(gap).child(key_button(
        t,
        "osk-shift",
        left_mod_label,
        mod_w,
        key_h,
        left_mod_style,
        true,
        |s| {
            if let Some(o) = &mut s.osk {
                match o.symbols {
                    1 => o.symbols = 2,
                    2 => o.symbols = 1,
                    _ => o.shift = !o.shift,
                }
            }
        },
    ));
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
    row2 = row2.child(key_button(
        t,
        "osk-bsp",
        "⌫",
        mod_w,
        key_h,
        KeyStyle::Dark,
        true,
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
            .on_press(|_: &mut State, _: &mut Tx| {})
            .child(row().w_full().gap(12.).child(input_oled).child(clear_btn))
            .child(row0)
            .child(row1)
            .child(row2)
            .child(row3),
    )
}
