#![deny(unsafe_code)]

mod app;
#[cfg(all(target_os = "android", feature = "machine"))]
#[allow(unsafe_code)]
mod boot_video;
#[cfg(feature = "machine")]
mod calibration;
mod camera;
#[cfg(feature = "machine")]
mod controller;
mod faults;
#[cfg(feature = "machine")]
mod firmware;
#[cfg(feature = "machine")]
mod flash;
mod gcode;
mod history;
mod machine;
#[cfg(feature = "machine")]
#[allow(unsafe_code)]
mod sacp;
mod remote;
mod service;
mod settings;
mod sound;
#[cfg(not(feature = "machine"))]
mod simulator;
#[cfg(any(target_os = "android", all(test, not(feature = "machine"))))]
mod trees;
mod view;
mod wifi;

pub use app::start;
#[cfg(target_os = "android")]
#[allow(unsafe_code)]
mod gles;
