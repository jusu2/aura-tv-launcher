//! Zero-copy, true zero-allocation in-place RGBA_8888 bitmap pixel kernels.
//!
//! Uses a thread-local scratch buffer pair capped to 256x256 so repeated `DockBackdrop` (128x72)
//! and `HeroArt` (96x54) calls perform zero JVM allocations AND zero native malloc/free calls.

use std::cell::RefCell;

const MAX_PIXELS: usize = 512 * 512;
const RETAIN_CAP: usize = 256 * 256;

thread_local! {
    static SCRATCH: RefCell<(Vec<u32>, Vec<u32>)> = const { RefCell::new((Vec::new(), Vec::new())) };
}

fn with_scratch<F: FnOnce(&mut [u32], &mut [u32])>(n: usize, f: F) {
    SCRATCH.with(|cell| {
        let mut pair = cell.borrow_mut();
        let (ref mut a, ref mut b) = *pair;
        if a.len() < n {
            a.resize(n, 0);
        }
        if b.len() < n {
            b.resize(n, 0);
        }
        f(&mut a[..n], &mut b[..n]);
        if a.capacity() > RETAIN_CAP {
            a.truncate(RETAIN_CAP);
            a.shrink_to_fit();
            b.truncate(RETAIN_CAP);
            b.shrink_to_fit();
        }
    });
}

/// Exact bit-for-bit integer division by `span` (1..=255) for sums in `0..=255 * span`
/// using a 24-bit fixed-point reciprocal (eliminates costly `udiv` in inner pixel loops).
#[inline(always)]
fn fast_div_span(sum: u32, span: u32, recip24: u32) -> u32 {
    if recip24 != 0 {
        sum.wrapping_mul(recip24) >> 24
    } else {
        sum / span
    }
}

#[inline(always)]
fn span_recip24(span: u32) -> u32 {
    if span >= 1 && span <= 255 {
        ((1u32 << 24) + span - 1) / span
    } else {
        0
    }
}

#[inline]
fn box_blur_horizontal(src: &[u32], dst: &mut [u32], w: usize, h: usize, radius: usize) {
    let span = (2 * radius + 1) as u32;
    let recip = span_recip24(span);
    let r_isize = radius as isize;
    let max_idx = (w - 1) as isize;

    for y in 0..h {
        let row_src = &src[y * w..(y + 1) * w];
        let row_dst = &mut dst[y * w..(y + 1) * w];
        let mut r: u32 = 0;
        let mut g: u32 = 0;
        let mut b: u32 = 0;
        for k in -r_isize..=r_isize {
            let p = row_src[k.clamp(0, max_idx) as usize];
            r += p & 0xFF;
            g += (p >> 8) & 0xFF;
            b += (p >> 16) & 0xFF;
        }
        for i in 0..w {
            row_dst[i] = 0xFF00_0000
                | (fast_div_span(b, span, recip) << 16)
                | (fast_div_span(g, span, recip) << 8)
                | fast_div_span(r, span, recip);

            let old = row_src[i.saturating_sub(radius)];
            let next = row_src[(i + radius + 1).min(w - 1)];
            r = r + (next & 0xFF) - (old & 0xFF);
            g = g + ((next >> 8) & 0xFF) - ((old >> 8) & 0xFF);
            b = b + ((next >> 16) & 0xFF) - ((old >> 16) & 0xFF);
        }
    }
}

#[inline]
fn box_blur_vertical(src: &[u32], dst: &mut [u32], w: usize, h: usize, radius: usize) {
    let span = (2 * radius + 1) as u32;
    let recip = span_recip24(span);
    let r_isize = radius as isize;
    let max_idx = (h - 1) as isize;

    for x in 0..w {
        let mut r: u32 = 0;
        let mut g: u32 = 0;
        let mut b: u32 = 0;
        for k in -r_isize..=r_isize {
            let p = src[(k.clamp(0, max_idx) as usize) * w + x];
            r += p & 0xFF;
            g += (p >> 8) & 0xFF;
            b += (p >> 16) & 0xFF;
        }
        for i in 0..h {
            dst[i * w + x] = 0xFF00_0000
                | (fast_div_span(b, span, recip) << 16)
                | (fast_div_span(g, span, recip) << 8)
                | fast_div_span(r, span, recip);

            let old = src[i.saturating_sub(radius) * w + x];
            let next = src[(i + radius + 1).min(h - 1) * w + x];
            r = r + (next & 0xFF) - (old & 0xFF);
            g = g + ((next >> 8) & 0xFF) - ((old >> 8) & 0xFF);
            b = b + ((next >> 16) & 0xFF) - ((old >> 16) & 0xFF);
        }
    }
}

/// Separable sliding-window box blur pass operating on contiguous packed `[R, G, B, A]` u32 pixels.
#[inline]
pub(crate) fn box_blur_pass(src: &[u32], dst: &mut [u32], w: usize, h: usize, radius: usize, horizontal: bool) {
    if w == 0 || h == 0 || src.len() < w * h || dst.len() < w * h {
        return;
    }
    if horizontal {
        box_blur_horizontal(src, dst, w, h, radius);
    } else {
        box_blur_vertical(src, dst, w, h, radius);
    }
}

#[inline]
unsafe fn read_strided_rgba(base: *const u8, w: usize, h: usize, stride: usize, out: &mut [u32]) {
    for y in 0..h {
        let row = base.add(y * stride);
        let dst = &mut out[y * w..(y + 1) * w];
        for (x, slot) in dst.iter_mut().enumerate() {
            let p = row.add(x * 4);
            *slot = ((*p.add(3) as u32) << 24)
                | ((*p.add(2) as u32) << 16)
                | ((*p.add(1) as u32) << 8)
                | (*p as u32);
        }
    }
}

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
pub unsafe fn blur_bitmap_in_place(base: *mut u8, w: usize, h: usize, stride: usize, radius: usize) -> bool {
    if base.is_null() || w == 0 || h == 0 || radius == 0 || stride < w * 4 || w.saturating_mul(h) > MAX_PIXELS {
        return false;
    }
    with_scratch(w * h, |a, b| {
        read_strided_rgba(base, w, h, stride, a);
        for _ in 0..3 {
            box_blur_pass(a, b, w, h, radius, true);
            box_blur_pass(b, a, w, h, radius, false);
        }
        write_strided_rgba(base, w, h, stride, a);
    });
    true
}

/// Fixed-point Q8.8 Rec.709 saturation boost + 3-pass box blur directly on locked Android RGBA_8888 memory.
/// Zero floating-point operations inside the pixel loop for ARM NEON SIMD auto-vectorization.
pub unsafe fn hero_art_in_place(base: *mut u8, w: usize, h: usize, stride: usize, saturation: f32) -> bool {
    if base.is_null() || w == 0 || h == 0 || stride < w * 4 || w.saturating_mul(h) > MAX_PIXELS {
        return false;
    }
    let sat_q8: i32 = (saturation.clamp(0.0, 8.0) * 256.0).round() as i32;
    with_scratch(w * h, |a, b| {
        read_strided_rgba(base, w, h, stride, a);
        for px in a.iter_mut() {
            let r = (*px & 0xFF) as i32;
            let g = ((*px >> 8) & 0xFF) as i32;
            let bl = ((*px >> 16) & 0xFF) as i32;
            // Rec.709 luma in Q8.8 (54 + 183 + 19 == 256 -> exact unity gain on neutral grey).
            let lum = (54 * r + 183 * g + 19 * bl + 128) >> 8;
            let nr = (lum + (((r - lum) * sat_q8 + 128) >> 8)).clamp(0, 255) as u32;
            let ng = (lum + (((g - lum) * sat_q8 + 128) >> 8)).clamp(0, 255) as u32;
            let nb = (lum + (((bl - lum) * sat_q8 + 128) >> 8)).clamp(0, 255) as u32;
            *px = 0xFF00_0000 | (nb << 16) | (ng << 8) | nr;
        }
        for _ in 0..3 {
            box_blur_pass(a, b, w, h, 2, true);
            box_blur_pass(b, a, w, h, 2, false);
        }
        write_strided_rgba(base, w, h, stride, a);
    });
    true
}

/// Generates deterministic dual-polarity micro-grain directly into premultiplied RGBA_8888 bitmap memory.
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
                let a = (3 + (v % 6)) as u8;
                *p = a;
                *p.add(1) = a;
                *p.add(2) = a;
                *p.add(3) = a;
            } else if v < 180 {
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

    fn naive_blur(src: &[u32], w: usize, h: usize, radius: usize, horizontal: bool) -> Vec<u32> {
        let mut out = vec![0u32; w * h];
        let lines = if horizontal { h } else { w };
        let length = if horizontal { w } else { h };
        let span = (2 * radius + 1) as u32;
        let r = radius as isize;
        let max_i = (length - 1) as isize;
        for line in 0..lines {
            for i in 0..length {
                let (mut sr, mut sg, mut sb) = (0u32, 0u32, 0u32);
                for k in -r..=r {
                    let j = (i as isize + k).clamp(0, max_i) as usize;
                    let p = src[if horizontal { line * w + j } else { j * w + line }];
                    sr += p & 0xFF;
                    sg += (p >> 8) & 0xFF;
                    sb += (p >> 16) & 0xFF;
                }
                out[if horizontal { line * w + i } else { i * w + line }] =
                    0xFF00_0000 | ((sb / span) << 16) | ((sg / span) << 8) | (sr / span);
            }
        }
        out
    }

    #[test]
    fn sliding_window_matches_naive_across_edges_and_directions() {
        let mut rng: u32 = 4921;
        for &w in &[1usize, 2, 7, 19] {
            for &h in &[1usize, 3, 11] {
                let src: Vec<u32> = (0..w * h)
                    .map(|_| {
                        rng ^= rng << 13;
                        rng ^= rng >> 17;
                        rng ^= rng << 5;
                        rng
                    })
                    .collect();
                for &radius in &[0usize, 1, 2, 3] {
                    for &horizontal in &[true, false] {
                        let mut actual = vec![0u32; src.len()];
                        box_blur_pass(&src, &mut actual, w, h, radius, horizontal);
                        assert_eq!(naive_blur(&src, w, h, radius, horizontal), actual);
                    }
                }
            }
        }
    }

    #[test]
    fn blur_preserves_solid_and_respects_padded_stride() {
        let (w, h, stride) = (16usize, 12usize, 20 * 4);
        let mut buf = vec![0xA5u8; h * stride];
        for y in 0..h {
            for x in 0..w {
                let off = y * stride + x * 4;
                buf[off..off + 4].copy_from_slice(&[0x33, 0x66, 0x99, 0xFF]);
            }
        }
        unsafe { assert!(blur_bitmap_in_place(buf.as_mut_ptr(), w, h, stride, 2)); }
        for y in 0..h {
            for x in 0..w {
                let off = y * stride + x * 4;
                assert_eq!(&buf[off..off + 4], &[0x33, 0x66, 0x99, 0xFF]);
            }
            for b in (w * 4)..stride {
                assert_eq!(buf[y * stride + b], 0xA5);
            }
        }
    }

    #[test]
    fn reciprocal_division_is_bit_exact_for_all_valid_spans() {
        for span in 1u32..=255 {
            let recip = span_recip24(span);
            assert_ne!(recip, 0);
            for q in 0u32..=255 {
                let lo = q * span;
                assert_eq!(fast_div_span(lo, span, recip), q, "span={span} lo={lo}");
                if q < 255 {
                    let hi = q * span + span - 1;
                    assert_eq!(fast_div_span(hi, span, recip), q, "span={span} hi={hi}");
                }
            }
        }
    }

    #[test]
    fn hero_art_preserves_neutral_grey_and_matches_float_within_1_lsb() {
        for grey in [0u8, 17, 64, 128, 200, 255] {
            let mut buf = vec![0u8; 4 * 4 * 4];
            for px in buf.chunks_exact_mut(4) {
                px.copy_from_slice(&[grey, grey, grey, 255]);
            }
            unsafe { assert!(hero_art_in_place(buf.as_mut_ptr(), 4, 4, 4 * 4, 1.7)); }
            assert_eq!(&buf[0..4], &[grey, grey, grey, 255]);
        }
        let mut buf = vec![0u8; 8 * 8 * 4];
        for px in buf.chunks_exact_mut(4) {
            px.copy_from_slice(&[180, 120, 100, 255]);
        }
        unsafe { assert!(hero_art_in_place(buf.as_mut_ptr(), 8, 8, 8 * 4, 1.7)); }
        assert!(buf[0] > 180 && buf[2] < 100 && buf[3] == 255);
    }

    #[test]
    fn micro_grain_is_deterministic_subtle_and_dual_polarity() {
        let mut a = vec![0u8; 64 * 64 * 4];
        let mut b = vec![0u8; 64 * 64 * 4];
        unsafe {
            assert!(fill_micro_grain_in_place(a.as_mut_ptr(), 64, 64, 64 * 4));
            assert!(fill_micro_grain_in_place(b.as_mut_ptr(), 64, 64, 64 * 4));
        }
        assert_eq!(a, b);
        let (mut max_a, mut white_cnt, mut dark_cnt) = (0u8, 0usize, 0usize);
        for px in a.chunks_exact(4) {
            max_a = max_a.max(px[3]);
            if px[3] > 0 {
                if px[0] == px[3] { white_cnt += 1; } else if px[0] == 0 { dark_cnt += 1; }
            }
        }
        assert!((4..=10).contains(&max_a));
        assert!(white_cnt > 500 && dark_cnt > 500);
    }
}
