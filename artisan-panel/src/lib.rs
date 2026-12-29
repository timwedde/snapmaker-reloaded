#![forbid(unsafe_code)]

mod app;
mod dashboard;
mod metrics;
mod offscreen;
mod view;

pub use app::start;

#[cfg(target_os = "android")]
rune::android_main!(app::start);
