//! Aura TV Launcher — Zero-dependency, zero-EGL, zero-GC Rust native core.
//!
//! Offloads Aura's real CPU/memory-intensive subsystems cleanly to native ARM machine code:
//! 1. Zero-copy in-place AndroidBitmap pixel processing (DockBackdrop blur, HeroArt, OpticalGlass grain).
//! 2. Zero-copy native Bitmap color & icon plate extraction (ColorEngine).
//! 3. Zero-allocation Linux POSIX /proc + /sys + statvfs system telemetry (SystemStatsMonitor).
//! 4. Native f64/f32 lunisolar calendar, NOAA sunrise/sunset, and sky gradient math (Lunar/Sun/Sky).

pub mod astro;
pub mod color;
pub mod pixel;
pub mod telemetry;

#[cfg(target_os = "android")]
mod jni_bridge;
