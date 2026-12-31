use super::Api;
use crate::{machine::Phase, service::Snapshot};
use axum::{Json, Router, routing::get};
use rustix::time::{ClockId, clock_gettime};
use serde_json::{Value, json};
use std::{
    sync::Mutex,
    time::{Duration, Instant},
};
use sysinfo::{MemoryRefreshKind, System};

pub(super) fn routes() -> Router<Api> {
    Router::new().route(
        "/machine/system_info",
        get(async || Json(json!({"result":info()}))),
    )
}

#[derive(Clone, Copy)]
struct Sample {
    time: Instant,
    load: Option<f64>,
    cpu_seconds: f64,
    total: Option<u64>,
    available: Option<u64>,
}

// A single sample serves all subscribers, even while the motion reports are busy.
fn sample() -> Sample {
    static CACHE: Mutex<Option<Sample>> = Mutex::new(None);
    let mut cache = CACHE.lock().unwrap();
    if let Some(last) = *cache
        && last.time.elapsed() < Duration::from_secs(4)
    {
        return last;
    }
    let memory = System::new().ok().and_then(|mut host| {
        host.refresh_memory_specifics(MemoryRefreshKind::nothing().with_ram());
        // Klipper and Moonraker both use Linux /proc/meminfo units (KiB).
        let total = host.total_memory() / 1024;
        let available = host.available_memory() / 1024;
        (total > 0 && available <= total).then_some((total, available))
    });
    let cpu = clock_gettime(ClockId::ProcessCPUTime);
    // Android restricts /proc/loadavg. sysinfo exposes the same 1-minute load in Q16.
    #[cfg(target_os = "android")]
    let load = Some(rustix::system::sysinfo().loads[0] as f64 / 65536.);
    #[cfg(not(target_os = "android"))]
    let load = System::load_average().ok().map(|load| load.one);
    let next = Sample {
        time: Instant::now(),
        cpu_seconds: cpu.tv_sec as f64 + cpu.tv_nsec as f64 * 1e-9,
        load,
        total: memory.map(|m| m.0),
        available: memory.map(|m| m.1),
    };
    *cache = Some(next);
    next
}

pub(super) fn info() -> Value {
    json!({"system_info":{
        "cpu_info":{
            "cpu_count":std::thread::available_parallelism().ok(),
            "bits":format!("{}bit",usize::BITS),
            "processor":std::env::consts::ARCH,
            "total_memory":sample().total,
            "memory_units":"kB"
        },
        "distribution":{"name":std::env::consts::OS},
        "available_services":[]
    }})
}

pub(super) fn stats() -> Value {
    let host = sample();
    json!({"sysload":host.load,"cputime":host.cpu_seconds,"memavail":host.available})
}

pub(super) fn idle_timeout(snapshot: &Snapshot) -> Value {
    use Phase::*;
    let s = &snapshot.status;
    let state = match s.phase {
        Starting | Heating | Printing | Pausing | Stopping => "Printing",
        Paused | Resuming => "Paused",
        Complete => "Complete",
        Standby | Waking => "Standby",
        Idle if s.connected && !s.read_only => "Ready",
        _ => "Idle",
    };
    json!({"state":state,"idle_timeout": snapshot.idle_minutes*60,"printing_time":s.elapsed})
}
