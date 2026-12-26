//! Zero-copy in-place RGBA_8888 bitmap pixel kernels (no JVM IntArray copies).
//!
//! Android `ANDROID_BITMAP_FORMAT_RGBA_8888` stores each pixel in byte order `[R, G, B, A]`
//! with premultiplied alpha. Opaque images (`DockBackdrop`, `HeroArt`) have `A = 0xFF`.

/// Separable sliding-window box blur pass operating on contiguous packed `[R, G, B, A]` u32 pixels.
#[inline]
fn box_blur_pass(src: &[u32], dst: &mut [u32], w: usize, h: usize, radius: usize, horizontal: bool) {
    if w == 0 || h == 0 || radius == 0 || src.len() < w * h || dst.len() < w * h {
        return;
    }
    let lines = if horizontal { h } else { w };
    let length = if horizontal { w } else { h };
    let span = (2 * radius + 1) as u32;
    let r_isize = radius as isize;
    let max_idx = (length - 1) as isize;

    for line in 0..lines {
        let mut r: u32 = 0;
        let mut g: u32 = 0;
        let mut b: u32 = 0;
        for k in -r_isize..=r_isize {
            let j = k.clamp(0, max_idx) as usize;
            let p = src[if horizontal { line * w + j } else { j * w + line }];
            r += p & 0xFF;
            g += (p >> 8) & 0xFF;
            b += (p >> 16) & 0xFF;
        }
        for i in 0..length {
            let out_idx = if horizontal { line * w + i } else { i * w + line };
            dst[out_idx] = 0xFF00_0000 | ((b / span) << 16) | ((g / span) << 8) | (r / span);

            let rem = i.saturating_sub(radius);
            let add = (i + radius + 1).min(length - 1);
            let old = src[if horizontal { line * w + rem } else { rem * w + line }];
            let next = src[if horizontal { line * w + add } else { add * w + line }];
            r = r + (next & 0xFF) - (old & 0xFF);
            g = g + ((next >> 8) & 0xFF) - ((old >> 8) & 0xFF);
            b = b + ((next >> 16) & 0xFF) - ((old >> 16) & 0xFF);
        }
    }
}

/// Copies strided RGBA_8888 bitmap rows into a contiguous packed u32 slice.
#[inline]
unsafe fn read_strided_rgba(base: *const u8, w: usize, h: usize, stride: usize, out: &mut [u32]) {
    for y in 0..h {
        let row = base.add(y * stride);
        let dst = &mut out[y * w..(y + 1) * w];
        for (x, slot) in dst.iter_mut().enumerate() {
            let p = row.add(x * 4);
            let r = *p as u32;
            let g = *p.add(1) as u32;
            let b = *p.add(2) as u32;
            let a = *p.add(3) as u32;
            *slot = (a << 24) | (b << 16) | (g << 8) | r;
        }
    }
}

/// Writes a contiguous packed u32 RGBA slice back into strided RGBA_8888 bitmap memory.
#[inline]
unsafe fn write_strided_rgba(base: *mut u8, w: usize, h: usize, stride: usize, src: &[u32]) {
    for y in 0..h {
        let row = base.add(y * stride);
        let line = &src[y * w..(y + 1) * w];
        for (x, &px) in line.iter().enumerate() {
            let p = row.add(x * 4);
            *p = (px & 0xFF) as u8;
            *p.add(1) = ((px >> 8) & 0xFF) as u8;
            *p.add(2) = ((px >> 16) & 0xFF) as u8;
            *p.add(3) = ((px >> 24) & 0xFF) as u8;
        }
    }
}

/// 3-pass separable box blur directly on locked Android RGBA_8888 bitmap memory.
/// Used by `DockBackdrop.create` (128x72) — zero JVM IntArray copy or allocation.
pub unsafe fn blur_bitmap_in_place(base: *mut u8, w: usize, h: usize, stride: usize, radius: usize) -> bool {
    if base.is_null() || w == 0 || h == 0 || radius == 0 || stride < w * 4 || w.saturating_mul(h) > 512 * 512 {
        return false;
    }
    let n = w * h;
    let mut a = vec![0u32; n];
    let mut b = vec![0u32; n];
    read_strided_rgba(base, w, h, stride, &mut a);
    for _ in 0..3 {
        box_blur_pass(&a, &mut b, w, h, radius, true);
        box_blur_pass(&b, &mut a, w, h, radius, false);
    }
    write_strided_rgba(base, w, h, stride, &a);
    true
}

/// Rec.709 saturation boost + 3-pass box blur directly on locked Android RGBA_8888 bitmap memory.
/// Used by `HeroArt.from` (96x54) — zero JVM IntArray copy or allocation.
pub unsafe fn hero_art_in_place(base: *mut u8, w: usize, h: usize, stride: usize, saturation: f32) -> bool {
    if base.is_null() || w == 0 || h == 0 || stride < w * 4 || w.saturating_mul(h) > 512 * 512 {
        return false;
    }
    let n = w * h;
    let mut a = vec![0u32; n];
    let mut b = vec![0u32; n];
    read_strided_rgba(base, w, h, stride, &mut a);

    for px in &mut a {
        let r = (*px & 0xFF) as f32;
        let g = ((*px >> 8) & 0xFF) as f32;
        let bl = ((*px >> 16) & 0xFF) as f32;
        let lum = 0.2126 * r + 0.7152 * g + 0.0722 * bl;
        let nr = (lum + (r - lum) * saturation).round().clamp(0.0, 255.0) as u32;
        let ng = (lum + (g - lum) * saturation).round().clamp(0.0, 255.0) as u32;
        let nb = (lum + (bl - lum) * saturation).round().clamp(0.0, 255.0) as u32;
        *px = 0xFF00_0000 | (nb << 16) | (ng << 8) | nr;
    }

    for _ in 0..3 {
        box_blur_pass(&a, &mut b, w, h, 2, true);
        box_blur_pass(&b, &mut a, w, h, 2, false);
    }
    write_strided_rgba(base, w, h, stride, &a);
    true
}

/// Generates deterministic dual-polarity micro-grain directly into premultiplied RGBA_8888 bitmap memory.
/// Matches `OpticalGlass.buildGrainPixels` bit-for-bit without allocating a 16 KB JVM IntArray.
pub unsafe fn fill_micro_grain_in_place(base: *mut u8, w: usize, h: usize, stride: usize) -> bool {
    if base.is_null() || w == 0 || h == 0 || stride < w * 4 {
        return false;
    }
    let mut s: u32 = 0x6A09_E667;
    for y in 0..h {
        let row = base.add(y * stride);
        for x in 0..w {
            s ^= s << 13;
            s ^= s >> 17;
            s ^= s << 5;
            let v = s & 0xFF;
            let p = row.add(x * 4);
            if v < 92 {
                // Premultiplied white frost crystal: RGB = 255 * alpha / 255 = alpha.
                let a = (3 + (v % 6)) as u8;
                *p = a;
                *p.add(1) = a;
                *p.add(2) = a;
                *p.add(3) = a;
            } else if v < 180 {
                // Premultiplied dark micro-shadow: RGB = 0, A = 2..6.
                let a = (2 + (v % 5)) as u8;
                *p = 0;
                *p.add(1) = 0;
                *p.add(2) = 0;
                *p.add(3) = a;
            } else {
                *p = 0;
                *p.add(1) = 0;
                *p.add(2) = 0;
                *p.add(3) = 0;
            }
        }
    }
    true
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn blur_preserves_solid_rgba_and_smooths_impulse() {
        let mut buf = vec![0u8; 16 * 16 * 4];
        for px in buf.chunks_exact_mut(4) {
            px.copy_from_slice(&[0x33, 0x66, 0x99, 0xFF]);
        }
        unsafe { assert!(blur_bitmap_in_place(buf.as_mut_ptr(), 16, 16, 16 * 4, 2)); }
        for px in buf.chunks_exact(4) {
            assert_eq!(px, &[0x33, 0x66, 0x99, 0xFF]);
        }

        // Sharp white impulse on black background diffuses symmetrically.
        buf.fill(0);
        for px in buf.chunks_exact_mut(4) { px[3] = 0xFF; }
        let center = (8 * 16 + 8) * 4;
        buf[center..center + 4].copy_from_slice(&[255, 255, 255, 255]);
        unsafe { assert!(blur_bitmap_in_place(buf.as_mut_ptr(), 16, 16, 16 * 4, 2)); }
        assert!(buf[center] > 0 && buf[center] < 255);
        assert_eq!(buf[center + 3], 255);
    }

    #[test]
    fn hero_art_boosts_saturation_and_keeps_opaque_alpha() {
        let mut buf = vec![0u8; 8 * 8 * 4];
        for px in buf.chunks_exact_mut(4) {
            px.copy_from_slice(&[180, 120, 100, 255]);
        }
        unsafe { assert!(hero_art_in_place(buf.as_mut_ptr(), 8, 8, 8 * 4, 1.7)); }
        assert!(buf[0] > 180);
        assert!(buf[2] < 100);
        assert_eq!(buf[3], 255);
    }

    #[test]
    fn micro_grain_populates_premultiplied_frost_and_shadow() {
        let mut buf = vec![0u8; 64 * 64 * 4];
        unsafe { assert!(fill_micro_grain_in_place(buf.as_mut_ptr(), 64, 64, 64 * 4)); }
        let mut white_cnt = 0usize;
        let mut dark_cnt = 0usize;
        for px in buf.chunks_exact(4) {
            if px[3] > 0 && px[0] == px[3] { white_cnt += 1; }
            else if px[3] > 0 && px[0] == 0 { dark_cnt += 1; }
        }
        assert!(white_cnt > 1000 && dark_cnt > 1000);
    }
}
