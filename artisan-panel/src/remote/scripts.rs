//! Translate only the single commands emitted by Home Assistant's Moonraker
//! entities. Script text never crosses the printer service boundary.
use super::{Api, ApiError, controls};
use crate::service::Control;
use axum::{
    Json,
    extract::{FromRequest, Request, State},
    http::StatusCode,
};
use serde::Deserialize;
use serde_json::{Value, json};

pub(super) fn help() -> Value {
    json!({"G28":"Home all axes", "M104":"Set T0 or T1 nozzle temperature",
        "M140":"Set bed temperature", "SET_LED":"Set enclosure brightness"})
}

pub(super) fn emergency() -> ApiError {
    ApiError::new(
        StatusCode::NOT_IMPLEMENTED,
        "Remote emergency stop is unsupported. Use the physical emergency stop on the printer.",
    )
}

#[derive(Deserialize)]
#[serde(deny_unknown_fields)]
pub(super) struct Script {
    script: String,
}

pub(super) async fn post(
    State(api): State<Api>,
    request: Request,
) -> Result<Json<Value>, ApiError> {
    controls::execute(&api, async {
        let Json(params) = Json::<Script>::from_request(request, &api)
            .await
            .map_err(|_| ApiError::bad_request("Expected a single script parameter"))?;
        operation(&api, params)
    })
    .await
    .map(Json)
}

pub(super) async fn run(api: &Api, params: Script) -> Result<Value, ApiError> {
    let control = operation(api, params)?;
    controls::execute(api, async { Ok(control) }).await
}

fn operation(api: &Api, params: Script) -> Result<Control, ApiError> {
    let operation = parse(&params.script)?;
    if let Control::Target { heater, celsius } = operation {
        let whole = api.printer.status.borrow().status.whole;
        let max = crate::machine::temperature_limit(heater, whole)
            .ok_or_else(|| ApiError::bad_request("Unknown heater"))?;
        if celsius > max {
            return Err(ApiError::new(
                StatusCode::BAD_REQUEST,
                format!("Temperature exceeds the current heater limit of {max} °C"),
            ));
        }
    }
    Ok(operation)
}

fn parse(script: &str) -> Result<Control, ApiError> {
    let invalid = || ApiError::bad_request("Unsupported printer command or arguments");
    if script.len() > 160 || !script.bytes().all(|b| b.is_ascii_graphic() || b == b' ') {
        return Err(invalid());
    }
    let parts: Vec<_> = script.split_ascii_whitespace().collect();
    match parts.as_slice() {
        ["G28"] => Ok(Control::Home {}),
        ["G28", "X" | "Y" | "Z"] => Err(ApiError::bad_request(
            "Individual axis homing is unsupported on the dual FDM head. Use Home all axes.",
        )),
        ["M104", "T0", s] => target(0, s),
        ["M104", "T1", s] => target(1, s),
        ["M140", s] => target(2, s),
        ["M112"] => Err(emergency()),
        [
            "SET_LED",
            "LED=\"enclosure\"",
            r,
            g,
            b,
            w,
            "SYNC=0",
            "TRANSMIT=1",
        ] => {
            let channel = |s: &str, prefix: &str| {
                let v = s.strip_prefix(prefix).ok_or_else(invalid)?;
                let (whole, frac) = v.split_once('.').unwrap_or((v, "0"));
                if !matches!(whole, "0" | "1")
                    || !(1..=2).contains(&frac.len())
                    || !frac.bytes().all(|b| b.is_ascii_digit())
                {
                    return Err(invalid());
                }
                let pct = frac.parse::<u8>().map_err(|_| invalid())?
                    * if frac.len() == 1 { 10 } else { 1 };
                match whole {
                    "0" => Ok(pct),
                    "1" if pct == 0 => Ok(100),
                    _ => Err(invalid()),
                }
            };
            let white = channel(w, "WHITE=")?;
            let rgb = [
                channel(r, "RED=")?,
                channel(g, "GREEN=")?,
                channel(b, "BLUE=")?,
            ];
            // HA starts from equal RGBW when off, and preserves white-only
            // telemetry when dimming. This is a single-channel light.
            if rgb != [0; 3] && rgb != [white; 3] {
                return Err(invalid());
            }
            let brightness = if white == 0 {
                0
            } else {
                ((white + 10) / 20).max(1) * 20
            };
            Ok(Control::Light { brightness })
        }
        _ => Err(invalid()),
    }
}

fn target(heater: usize, s: &str) -> Result<Control, ApiError> {
    let invalid = || ApiError::bad_request("Expected a whole-degree target");
    let value = s.strip_prefix('S').ok_or_else(invalid)?;
    let whole = value.strip_suffix(".0").unwrap_or(value);
    if !(1..=3).contains(&whole.len()) || !whole.bytes().all(|b| b.is_ascii_digit()) {
        return Err(invalid());
    }
    Ok(Control::Target {
        heater,
        celsius: whole.parse().map_err(|_| invalid())?,
    })
}

#[test]
fn ha_commands_are_bounded_and_cannot_chain_or_select_other_outputs() {
    assert!(matches!(
        parse("M104 T1 S215.0"),
        Ok(Control::Target {
            heater: 1,
            celsius: 215
        })
    ));
    assert!(matches!(
        parse("M140 S0.0"),
        Ok(Control::Target {
            heater: 2,
            celsius: 0
        })
    ));
    let light = |rgb: &str, white: &str| {
        format!(
            r#"SET_LED LED="enclosure" RED={rgb} GREEN={rgb} BLUE={rgb} WHITE={white} SYNC=0 TRANSMIT=1"#
        )
    };
    for (rgb, w, expected) in [
        ("0.0", "0.0", 0),
        ("0.01", "0.01", 20),
        ("0.0", "0.74", 80),
        ("1.0", "1.0", 100),
    ] {
        assert!(
            matches!(parse(&light(rgb,w)), Ok(Control::Light{brightness}) if brightness==expected)
        );
    }
    for script in [
        "G28 X",
        "G28\nM140 S80",
        "M104 T0 S210 ; comment",
        "M104 T0 S210.1",
        "M104 T2 S0",
        "M220 S110",
        "M112",
        &light("1", "0"),
        &light("0", "1.1"),
        &light("0", "0").replace("enclosure", "fan"),
    ] {
        assert!(parse(script).is_err());
    }
}
