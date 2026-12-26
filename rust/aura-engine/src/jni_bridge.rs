//! Thin JNI entrypoints for `com.gathin.tvhome.RustCore`.
//! Pure Single Source of Truth: 8 surgical entrypoints, zero extra threads, zero EGL/GLES.

use crate::{color, pixel, telemetry};
use std::ffi::{c_char, c_void};

type JniEnv = *mut c_void;
type JClass = *mut c_void;
type JObject = *mut c_void;
type JString = *mut c_void;
type JLongArray = *mut c_void;

const ANDROID_BITMAP_FORMAT_RGB_565: i32 = 4;

extern "C" {
    fn aura_bitmap_lock(
        env: JniEnv,
        bitmap: JObject,
        allow_rgb565: i32,
        out_w: *mut u32,
        out_h: *mut u32,
        out_stride: *mut u32,
        out_format: *mut i32,
        out_pixels: *mut *mut c_void,
    ) -> i32;
    fn aura_bitmap_unlock(env: JniEnv, bitmap: JObject);
    fn aura_set_long_region(env: JniEnv, arr: JLongArray, len: i32, src: *const i64);
    fn aura_get_utf_chars(env: JniEnv, s: JString) -> *const c_char;
    fn aura_release_utf_chars(env: JniEnv, s: JString, chars: *const c_char);
}

struct BitmapLock {
    env: JniEnv,
    bitmap: JObject,
    w: usize,
    h: usize,
    stride: usize,
    is_rgb565: bool,
    pixels: *mut u8,
}

impl BitmapLock {
    unsafe fn acquire(env: JniEnv, bitmap: JObject, allow_rgb565: bool) -> Option<Self> {
        let mut w = 0u32;
        let mut h = 0u32;
        let mut stride = 0u32;
        let mut format = 0i32;
        let mut ptr: *mut c_void = std::ptr::null_mut();
        if aura_bitmap_lock(
            env,
            bitmap,
            i32::from(allow_rgb565),
            &mut w,
            &mut h,
            &mut stride,
            &mut format,
            &mut ptr,
        ) == 0
            || ptr.is_null()
        {
            return None;
        }
        Some(Self {
            env,
            bitmap,
            w: w as usize,
            h: h as usize,
            stride: stride as usize,
            is_rgb565: format == ANDROID_BITMAP_FORMAT_RGB_565,
            pixels: ptr as *mut u8,
        })
    }
}

impl Drop for BitmapLock {
    fn drop(&mut self) {
        unsafe { aura_bitmap_unlock(self.env, self.bitmap); }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_gathin_tvhome_RustCore_nativeBlurBitmapInPlace(
    env: JniEnv,
    _cls: JClass,
    bitmap: JObject,
    radius: i32,
) -> u8 {
    if radius <= 0 {
        return 0;
    }
    let Some(lock) = BitmapLock::acquire(env, bitmap, false) else {
        return 0;
    };
    u8::from(pixel::blur_bitmap_in_place(lock.pixels, lock.w, lock.h, lock.stride, radius as usize))
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_gathin_tvhome_RustCore_nativeHeroArtInPlace(
    env: JniEnv,
    _cls: JClass,
    bitmap: JObject,
    saturation: f32,
) -> u8 {
    let Some(lock) = BitmapLock::acquire(env, bitmap, false) else {
        return 0;
    };
    u8::from(pixel::hero_art_in_place(lock.pixels, lock.w, lock.h, lock.stride, saturation))
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_gathin_tvhome_RustCore_nativeFillMicroGrainInPlace(
    env: JniEnv,
    _cls: JClass,
    bitmap: JObject,
) -> u8 {
    let Some(lock) = BitmapLock::acquire(env, bitmap, false) else {
        return 0;
    };
    u8::from(pixel::fill_micro_grain_in_place(lock.pixels, lock.w, lock.h, lock.stride))
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_gathin_tvhome_RustCore_nativeExtractWallpaperAccent(
    env: JniEnv,
    _cls: JClass,
    bitmap: JObject,
) -> i32 {
    let Some(lock) = BitmapLock::acquire(env, bitmap, true) else {
        return color::DEFAULT_WALLPAPER_ACCENT as i32;
    };
    color::extract_wallpaper_accent(lock.pixels, lock.w, lock.h, lock.stride, lock.is_rgb565) as i32
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_gathin_tvhome_RustCore_nativeExtractDominantColor(
    env: JniEnv,
    _cls: JClass,
    bitmap: JObject,
    size: i32,
) -> i32 {
    let Some(lock) = BitmapLock::acquire(env, bitmap, false) else {
        return color::DEFAULT_ICON_FALLBACK as i32;
    };
    let n = (size.max(0) as usize).min(lock.w).min(lock.h);
    color::extract_dominant_color_rgba(lock.pixels, n, lock.stride) as i32
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_gathin_tvhome_RustCore_nativeExtractVividColor(
    env: JniEnv,
    _cls: JClass,
    bitmap: JObject,
    size: i32,
) -> i32 {
    let Some(lock) = BitmapLock::acquire(env, bitmap, false) else {
        return color::DEFAULT_BANNER_FALLBACK as i32;
    };
    let n = (size.max(0) as usize).min(lock.w).min(lock.h);
    color::extract_vivid_color_rgba(lock.pixels, n, lock.stride) as i32
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_gathin_tvhome_RustCore_nativeExtractIconPlate(
    env: JniEnv,
    _cls: JClass,
    bitmap: JObject,
    icon_share: f32,
) -> i64 {
    let Some(lock) = BitmapLock::acquire(env, bitmap, false) else {
        return 0;
    };
    color::extract_icon_plate_rgba(lock.pixels, lock.w, lock.h, lock.stride, icon_share)
}

#[no_mangle]
pub unsafe extern "C" fn Java_com_gathin_tvhome_RustCore_nativeSampleSystemStats(
    env: JniEnv,
    _cls: JClass,
    data_path: JString,
    skip_proc_stat: u8,
    out_longs: JLongArray,
) -> u8 {
    if out_longs.is_null() {
        return 0;
    }
    let path_ptr = if data_path.is_null() {
        std::ptr::null()
    } else {
        aura_get_utf_chars(env, data_path)
    };
    let res = telemetry::sample_system_stats(path_ptr, skip_proc_stat != 0);
    if !path_ptr.is_null() {
        aura_release_utf_chars(env, data_path, path_ptr);
    }
    aura_set_long_region(env, out_longs, 5, res.as_ptr());
    1
}
