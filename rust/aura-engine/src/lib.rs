//! Aura TV Launcher — Zero-dependency, zero-EGL, zero-thread, true 0-alloc Rust native core.
//!
//! Owns the 3 real native-metal hot paths as Single Source of Truth (no Kotlin duplicate code):
//! 1. `pixel`     — In-place `AndroidBitmap_lockPixels` image filters & grain baker (`thread_local!` 0-alloc).
//! 2. `color`     — Zero-copy `RGBA_8888` / `RGB_565` direct-stride color & icon-plate analysis.
//! 3. `telemetry` — Zero-allocation Linux POSIX `/proc/stat`, `cpuidle`, `/proc/meminfo`, `statvfs` sampler.

pub mod color;
pub mod pixel;
pub mod telemetry;

#[cfg(target_os = "android")]
mod jni_bridge;
