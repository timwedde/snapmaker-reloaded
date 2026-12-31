use super::*;
use crate::wifi::Request;

fn signal(bars: u8, color: u32) -> El {
    let mut icon = row().size(36., 24.).items_end().gap(4.);
    for i in 1..=4 {
        icon = icon.child(
            el().size(6., 6. * f32::from(i))
                .radius(2.)
                .fill(c(color).alpha(if i <= bars { 1. } else { 0.2 })),
        );
    }
    icon
}

pub(super) fn rows(s: &State, t: Theme, w: f32, mut rows: El) -> El {
    let status = &s.wifi.status;
    let enabled = !status.switching && !status.joining;
    let on = status.enabled;
    let sub = if status.switching {
        "Switching…"
    } else if status.joining {
        "Connecting…"
    } else if on {
        "Wireless network"
    } else {
        "Wireless radio off"
    };
    let toggle = settings::setting_row(
        t,
        w,
        "Wi-Fi",
        sub,
        enabled,
        settings::switch_pill(t, "wifi", on),
    );
    rows = rows.child(if enabled {
        tap(toggle, "wifi-toggle", move |s| {
            s.wifi.request(Request::Toggle { enabled: !on })
        })
    } else {
        toggle.key("wifi-toggle")
    });
    if !status.error.is_empty() {
        rows = rows.child(
            label(&status.error, 18., 650., t.red)
                .key("wifi-error")
                .w(w)
                .wrap_anywhere(),
        );
    }
    if !on {
        return rows;
    }
    rows = rows.child(
        row()
            .key("wifi-heading")
            .w_full()
            .h(54.)
            .center_y()
            .child(mono("NETWORKS", 16., 700., t.dim))
            .child(spacer())
            .child(key_button(
                t,
                "wifi-refresh",
                if status.scanning {
                    "Scanning…"
                } else {
                    "Refresh"
                },
                160.,
                54.,
                KeyStyle::Normal,
                enabled && !status.scanning,
                |s| s.wifi.request(Request::Scan),
            )),
    );
    if status.networks.is_empty() && status.connected.is_none() && !status.scanning {
        rows = rows.child(label("No networks found", 20., 600., t.dim).key("wifi-empty"));
    }
    for ap in status.connected.iter().chain(&status.networks) {
        let connected = s.wifi.connected(ap);
        let sub = if connected {
            format!("Connected · {}", status.ip)
        } else if ap.id >= 0 {
            format!("Saved · {}", ap.security)
        } else if !ap.supported() {
            format!("{} · Unsupported", ap.security)
        } else {
            ap.security.clone()
        };
        let mut title = row().center_y().gap(8.).child(
            label(&ap.ssid, 22., 750., t.ink)
                .max_w(w - 154.)
                .elide_middle(),
        );
        if connected {
            title = title.child(icon("M5 12L10 17L20 7", 24., GREEN));
        }
        let active = enabled && ap.supported();
        let face = key_box_with(
            t,
            w,
            92.,
            16.,
            4.,
            KeyStyle::Normal,
            true,
            active,
            row()
                .padding(20.)
                .center_y()
                .child(
                    col()
                        .gap(4.)
                        .child(title)
                        .child(label(sub, 16., 550., t.dim)),
                )
                .child(spacer())
                .child(signal(ap.bars, if connected { GREEN } else { t.ink })),
        );
        let id = format!("wifi-{}-{}", ap.security, ap.ssid);
        rows = rows.child(if active {
            let ap = ap.clone();
            tap(face, id, move |s| s.select_network(ap.clone()))
        } else {
            face.key(id)
        });
    }
    rows
}

pub(super) fn dialog(s: &State, t: Theme) -> Option<El> {
    let ap = s.wifi.selected.as_ref()?;
    let status = &s.wifi.status;
    let current = s.wifi.connected(ap);
    let failed = !status.error.is_empty();
    let message = if status.joining {
        "Connecting…"
    } else if failed {
        &status.error
    } else if current {
        &status.ip
    } else if ap.id >= 0 {
        "Saved network"
    } else {
        "Open network"
    };
    let mut shell = dialogs::dialog_shell(t, 660.).child(
        oled(t, 612., 194.)
            .gap(18.)
            .child(
                row()
                    .w_full()
                    .center_y()
                    .child(mono(ap.security.to_uppercase(), 16., 700., t.oled_dim))
                    .child(spacer())
                    .child(signal(ap.bars, t.oled_ink)),
            )
            .child(
                label(&ap.ssid, 32., 750., t.oled_ink)
                    .w(560.)
                    .elide_middle(),
            )
            .child(
                label(message, 21., 650., if current { GREEN } else { ORANGE })
                    .w(560.)
                    .wrap_anywhere(),
            ),
    );
    if !status.joining {
        let mut actions = row().gap(14.);
        let width = if ap.id >= 0 && !current { 299. } else { 612. };
        if ap.id >= 0 {
            actions = actions.child(hold_key(
                s,
                t,
                "forget-network",
                HoldAction::ForgetWifi,
                "HOLD",
                "Forget network",
                None,
                width,
                104.,
                KeyStyle::Stop,
                true,
            ));
        }
        if !current {
            let password = failed && ap.personal();
            actions = actions.child(key_button(
                t,
                "wifi-connect",
                if failed { "Try again" } else { "Connect" },
                width,
                104.,
                KeyStyle::Orange,
                true,
                move |s| {
                    if password {
                        s.wifi_password()
                    } else {
                        s.connect_wifi("")
                    }
                },
            ));
        }
        shell = shell.child(actions);
    }
    Some(shell)
}
