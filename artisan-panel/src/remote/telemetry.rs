use crate::{machine::Phase, service::Snapshot};
use serde_json::{Value, json};

pub(super) fn print_stats(snapshot: &Snapshot, state: &str) -> Value {
    let s = &snapshot.status;
    let loaded = state != "standby";
    json!({"filename":snapshot.filename,"state":state,
        "message":s.error.as_deref().unwrap_or_default(),
        "print_duration":if loaded{s.elapsed}else{0},
        "total_duration":if loaded{s.total_elapsed.max(s.elapsed)}else{0},
        "filament_used":if loaded{s.filament_used.unwrap_or_default()}else{0.},
        "info":{"current_layer":s.current_layer.filter(|_|loaded),
        "total_layer":s.total_layers.filter(|_|loaded)}})
}

pub(super) fn virtual_sdcard(snapshot: &Snapshot, state: &str) -> Value {
    json!({"progress":if state=="standby"{0.}else{snapshot.status.progress},
        "is_active":state=="printing","file_path":(!snapshot.filename.is_empty()).then_some(&snapshot.filename)})
}

pub(super) fn gcode_move(snapshot: &Snapshot) -> Value {
    // HA Moonraker 1.16 reads this fallback directly as mm/s.
    let s = &snapshot.status;
    json!({"speed":s.feedrate.filter(|_|s.phase==Phase::Printing)})
}
