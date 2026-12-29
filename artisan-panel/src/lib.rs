#![deny(unsafe_code)]

mod app;
mod dashboard;
mod metrics;
mod offscreen;
mod view;

pub use app::start;

#[cfg(all(target_os = "android", not(feature = "gles-bench")))]
rune::android_main!(app::start);

#[cfg(all(target_os = "android", feature = "gles-bench"))]
#[allow(unsafe_code)]
mod gles;
