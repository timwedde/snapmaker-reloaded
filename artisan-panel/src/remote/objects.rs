use super::ApiError;
use crate::{
    machine::{Phase, Status},
    service::Snapshot,
};
use serde_json::{Value, json};
use std::collections::BTreeMap;

pub const NAMES: &[&str] = &[
    "webhooks",
    "print_stats",
    "virtual_sdcard",
    "display_status",
    "pause_resume",
    "toolhead",
    "extruder",
    "extruder1",
    "heater_bed",
    "artisan",
];

pub type Selection = BTreeMap<String, Option<Vec<String>>>;

pub fn selection(params: &Value) -> Result<Selection, ApiError> {
    serde_json::from_value(params["objects"].clone())
        .map_err(|_| ApiError::bad_request("Expected objects with field lists or null"))
}

pub fn connection(s: &Status) -> (&'static str, &str) {
    if !s.connected {
        ("disconnected", "Controller disconnected")
    } else if matches!(s.phase, Phase::Standby | Phase::Waking) {
        ("shutdown", "Printer in standby")
    } else if s.read_only || s.phase == Phase::Failed {
        ("error", s.error.as_deref().unwrap_or("Printer unavailable"))
    } else {
        ("ready", "Printer is ready")
    }
}

// Build only requested objects. Unknown objects and fields are omitted like Klipper.
pub fn read(snapshot: &Snapshot, selection: &Selection) -> Value {
    use Phase::*;
    let s = &snapshot.status;
    let print_state = match s.phase {
        Starting | Heating | Printing | Pausing | Stopping => "printing",
        Paused | Resuming => "paused",
        Complete => "complete",
        Stopped => "cancelled",
        Failed => "error",
        _ => "standby",
    };
    let mut result = json!({});
    for (name, fields) in selection {
        let mut object = match name.as_str() {
            "webhooks" => {
                let (state, message) = connection(s);
                json!({"state":state,"state_message":message})
            }
            "print_stats" => json!({"filename":snapshot.filename,"state":print_state,
                "print_duration":s.elapsed,"total_duration":s.elapsed,"message":s.error.as_deref().unwrap_or_default()}),
            "virtual_sdcard" => json!({"progress":s.progress,"is_active":print_state=="printing",
                "file_path":(!snapshot.filename.is_empty()).then_some(&snapshot.filename)}),
            "display_status" => json!({"progress":s.progress,"message":s.error}),
            "pause_resume" => json!({"is_paused":print_state=="paused"}),
            "toolhead" => {
                json!({"position":s.xyz.map(|[x,y,z]| [x,y,z,0.]),"homed_axes":if s.xyz.is_some() {"xyz"} else {""},
                "extruder":if s.tool==0 {"extruder"} else {"extruder1"}})
            }
            "extruder" | "extruder1" | "heater_bed" => {
                let i = match name.as_str() {
                    "extruder" => 0,
                    "extruder1" => 1,
                    _ => 2,
                };
                json!({"temperature":s.actual[i],"target":s.targets[i]})
            }
            "artisan" => json!({"phase":s.phase,"controls_ready":snapshot.controls_ready,
                "mesh_available":s.saved_mesh.is_some(),"has_light":s.has_light,
                "whole_bed":s.whole,"outer_bed_temperature":s.outer_bed,
                "auto_standby":snapshot.auto_standby,"z_offsets":s.offsets,
                "usb":snapshot.usb,"estimated_time":snapshot.estimated_time,
                "brightness":s.brightness,"busy":s.busy,"read_only":s.read_only}),
            _ => continue,
        };
        if let Some(fields) = fields {
            object
                .as_object_mut()
                .unwrap()
                .retain(|field, _| fields.contains(field));
        }
        result[name] = object;
    }
    result
}

// A subscription delta contains individual changed fields, including changes to null.
pub fn delta(previous: &mut Value, next: Value) -> Option<Value> {
    let mut out = json!({});
    for (name, object) in next.as_object().unwrap() {
        for (field, value) in object.as_object().unwrap() {
            if previous[name].get(field) != Some(value) {
                out[name][field] = value.clone();
            }
        }
    }
    *previous = next;
    (!out.as_object().unwrap().is_empty()).then_some(out)
}
