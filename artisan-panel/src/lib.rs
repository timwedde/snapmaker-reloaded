#![deny(unsafe_code)]

#[cfg(feature = "benchmark")]
#[path = "benchmark/app.rs"]
mod app;
#[cfg(feature = "benchmark")]
#[path = "benchmark/dashboard.rs"]
mod dashboard;
#[cfg(feature = "benchmark")]
#[path = "benchmark/metrics.rs"]
mod metrics;
#[cfg(feature = "benchmark")]
#[path = "benchmark/offscreen.rs"]
mod offscreen;
#[cfg(feature = "benchmark")]
#[path = "benchmark/view.rs"]
mod view;

#[cfg(not(feature = "benchmark"))]
mod app;
#[cfg(all(not(feature = "benchmark"), feature = "machine"))]
mod calibration;
#[cfg(all(not(feature = "benchmark"), feature = "machine"))]
mod controller;
#[cfg(not(feature = "benchmark"))]
mod gcode;
#[cfg(not(feature = "benchmark"))]
mod machine;
#[cfg(all(not(feature = "benchmark"), feature = "machine"))]
#[allow(unsafe_code)]
mod sacp;
#[cfg(all(not(feature = "benchmark"), not(feature = "machine")))]
mod simulator;
#[cfg(not(feature = "benchmark"))]
mod view;

pub use app::start;
#[cfg(target_os = "android")]
#[allow(unsafe_code)]
mod gles;
