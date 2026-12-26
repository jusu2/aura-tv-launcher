//! Zero-copy native color & icon plate analysis operating directly on locked Android Bitmaps.
//! Supports both `RGBA_8888` and `RGB_565` natively without intermediate conversion copies.

pub const DEFAULT_WALLPAPER_ACCENT: u32 = 0xFF64_D2FF;
pub const DEFAULT_ICON_FALLBACK: u32 = 0xFF6E_6E73;
pub const DEFAULT_BANNER_FALLBACK: u32 = 0xFF44_4444;
const HUE_BINS: usize = 12;

/// Un-premultiplies a raw RGBA_8888 pixel into straight `(r, g, b, a)`.
#[inline]
unsafe fn load_rgba_unpremul(base: *const u8, stride: usize, x: usize, y: usize) -> (u8, u8, u8, u8) {
    let p = base.add(y * stride + x * 4);
    let r = *p;
    let g = *p.add(1);
    let b = *p.add(2);
    let a = *p.add(3);
    if a == 255 || a == 0 {
        return (r, g, b, a);
    }
    let a32 = a as u32;
    (
        ((r as u32 * 255 + (a32 >> 1)) / a32).min(255) as u8,
        ((g as u32 * 255 + (a32 >> 1)) / a32).min(255) as u8,
        ((b as u32 * 255 + (a32 >> 1)) / a32).min(255) as u8,
        a,
    )
}

/// Unpacks a little-endian RGB_565 pixel into opaque `(r, g, b, 255)`.
#[inline]
unsafe fn load_rgb565(base: *const u8, stride: usize, x: usize, y: usize) -> (u8, u8, u8, u8) {
    let p = base.add(y * stride + x * 2);
    let v = u16::from_le_bytes([*p, *p.add(1)]);
    let r5 = ((v >> 11) & 0x1F) as u8;
    let g6 = ((v >> 5) & 0x3F) as u8;
    let b5 = (v & 0x1F) as u8;
    ((r5 << 3) | (r5 >> 2), (g6 << 2) | (g6 >> 4), (b5 << 3) | (b5 >> 2), 255)
}

#[inline]
fn rgb_to_hsv(r: u8, g: u8, b: u8) -> (f32, f32, f32) {
    let rf = r as f32 / 255.0;
    let gf = g as f32 / 255.0;
    let bf = b as f32 / 255.0;
    let max = rf.max(gf.max(bf));
    let min = rf.min(gf.min(bf));
    let delta = max - min;
    let h = if delta <= 1e-6 {
        0.0
    } else if (max - rf).abs() <= 1e-6 {
        60.0 * (((gf - bf) / delta).rem_euclid(6.0))
    } else if (max - gf).abs() <= 1e-6 {
        60.0 * (((bf - rf) / delta) + 2.0)
    } else {
        60.0 * (((rf - gf) / delta) + 4.0)
    };
    let s = if max <= 1e-6 { 0.0 } else { delta / max };
    (h, s, max)
}

#[inline]
fn hsv_to_argb(h: f32, s: f32, v: f32) -> u32 {
    let c = v * s;
    let hh = h.rem_euclid(360.0) / 60.0;
    let x = c * (1.0 - (hh % 2.0 - 1.0).abs());
    let (r1, g1, b1) = match hh as i32 {
        0 => (c, x, 0.0),
        1 => (x, c, 0.0),
        2 => (0.0, c, x),
        3 => (0.0, x, c),
        4 => (x, 0.0, c),
        _ => (c, 0.0, x),
    };
    let m = v - c;
    let r = ((r1 + m) * 255.0).round().clamp(0.0, 255.0) as u32;
    let g = ((g1 + m) * 255.0).round().clamp(0.0, 255.0) as u32;
    let b = ((b1 + m) * 255.0).round().clamp(0.0, 255.0) as u32;
    0xFF00_0000 | (r << 16) | (g << 8) | b
}

#[inline]
fn clamp_ch(v: f32) -> u32 {
    v.round().clamp(0.0, 255.0) as u32
}

#[inline]
fn mix_rgb(a: u32, b: u32, t: f32) -> u32 {
    let ar = ((a >> 16) & 0xFF) as f32;
    let ag = ((a >> 8) & 0xFF) as f32;
    let ab = (a & 0xFF) as f32;
    let br = ((b >> 16) & 0xFF) as f32;
    let bg = ((b >> 8) & 0xFF) as f32;
    let bb = (b & 0xFF) as f32;
    0xFF00_0000
        | (clamp_ch(ar + (br - ar) * t) << 16)
        | (clamp_ch(ag + (bg - ag) * t) << 8)
        | clamp_ch(ab + (bb - ab) * t)
}

#[inline]
fn pick_hue_bin(
    bin_w: &[f32; HUE_BINS],
    bin_r: &[f32; HUE_BINS],
    bin_g: &[f32; HUE_BINS],
    bin_b: &[f32; HUE_BINS],
    min_weight: f32,
) -> Option<(u8, u8, u8)> {
    let mut best = 0usize;
    for i in 1..HUE_BINS {
        if bin_w[i] > bin_w[best] {
            best = i;
        }
    }
    let w = bin_w[best];
    if w < min_weight {
        return None;
    }
    Some((
        clamp_ch(bin_r[best] / w) as u8,
        clamp_ch(bin_g[best] / w) as u8,
        clamp_ch(bin_b[best] / w) as u8,
    ))
}

/// Zero-copy 24x16 grid sampling over the top-left 65% x 55% of a locked wallpaper Bitmap.
/// Supports both `RGBA_8888` (`is_rgb565 = false`) and `RGB_565` (`is_rgb565 = true`) natively.
pub unsafe fn extract_wallpaper_accent(base: *const u8, w: usize, h: usize, stride: usize, is_rgb565: bool) -> u32 {
    let bpp = if is_rgb565 { 2 } else { 4 };
    if base.is_null() || w == 0 || h == 0 || stride < w * bpp {
        return DEFAULT_WALLPAPER_ACCENT;
    }
    let sample_w = ((w as f32 * 0.65) as usize).max(1);
    let sample_h = ((h as f32 * 0.55) as usize).max(1);

    let mut bin_w = [0.0f32; HUE_BINS];
    let mut bin_r = [0.0f32; HUE_BINS];
    let mut bin_g = [0.0f32; HUE_BINS];
    let mut bin_b = [0.0f32; HUE_BINS];

    for gy in 0..16usize {
        let py = (sample_h * gy / 15).min(h - 1);
        for gx in 0..24usize {
            let px = (sample_w * gx / 23).min(w - 1);
            let (r, g, b, a) = if is_rgb565 {
                load_rgb565(base, stride, px, py)
            } else {
                load_rgba_unpremul(base, stride, px, py)
            };
            if a < 128 {
                continue;
            }
            let (hue, sat, val) = rgb_to_hsv(r, g, b);
            if sat < 0.18 || val < 0.18 || (val > 0.94 && sat < 0.22) {
                continue;
            }
            let weight = sat * sat * val;
            let bin = (((hue / 30.0) as usize) % HUE_BINS).min(HUE_BINS - 1);
            bin_w[bin] += weight;
            bin_r[bin] += r as f32 * weight;
            bin_g[bin] += g as f32 * weight;
            bin_b[bin] += b as f32 * weight;
        }
    }

    match pick_hue_bin(&bin_w, &bin_r, &bin_g, &bin_b, 0.6) {
        Some((r, g, b)) => {
            let (hue, sat, val) = rgb_to_hsv(r, g, b);
            hsv_to_argb(hue, sat.clamp(0.58, 0.82), val.max(0.88))
        }
        None => DEFAULT_WALLPAPER_ACCENT,
    }
}

/// Zero-copy 12-bin dominant icon accent over a locked rasterized RGBA_8888 icon bitmap.
pub unsafe fn extract_dominant_color_rgba(base: *const u8, size: usize, stride: usize) -> u32 {
    if base.is_null() || size == 0 || stride < size * 4 {
        return DEFAULT_ICON_FALLBACK;
    }
    let mut bin_w = [0.0f32; HUE_BINS];
    let mut bin_r = [0.0f32; HUE_BINS];
    let mut bin_g = [0.0f32; HUE_BINS];
    let mut bin_b = [0.0f32; HUE_BINS];

    for y in 0..size {
        for x in 0..size {
            let (r, g, b, a) = load_rgba_unpremul(base, stride, x, y);
            if a < 128 {
                continue;
            }
            let (hue, sat, val) = rgb_to_hsv(r, g, b);
            if sat < 0.30 || val < 0.25 {
                continue;
            }
            let weight = sat * val;
            let bin = (((hue / 30.0) as usize) % HUE_BINS).min(HUE_BINS - 1);
            bin_w[bin] += weight;
            bin_r[bin] += r as f32 * weight;
            bin_g[bin] += g as f32 * weight;
            bin_b[bin] += b as f32 * weight;
        }
    }

    match pick_hue_bin(&bin_w, &bin_r, &bin_g, &bin_b, (size * size) as f32 * 0.03) {
        Some((r, g, b)) => 0xFF00_0000 | ((r as u32) << 16) | ((g as u32) << 8) | (b as u32),
        None => DEFAULT_ICON_FALLBACK,
    }
}

/// Zero-copy vivid banner accent over a locked rasterized RGBA_8888 banner bitmap.
pub unsafe fn extract_vivid_color_rgba(base: *const u8, size: usize, stride: usize) -> u32 {
    if base.is_null() || size == 0 || stride < size * 4 {
        return DEFAULT_BANNER_FALLBACK;
    }
    let mut best_rgb = (0x44u8, 0x44u8, 0x44u8);
    let mut best_score = -1.0f32;
    let mut sr: u64 = 0;
    let mut sg: u64 = 0;
    let mut sb: u64 = 0;

    for y in 0..size {
        for x in 0..size {
            let (r, g, b, _a) = load_rgba_unpremul(base, stride, x, y);
            sr += r as u64;
            sg += g as u64;
            sb += b as u64;
            let max = r.max(g.max(b));
            let min = r.min(g.min(b));
            let sat = if max == 0 { 0.0 } else { (max - min) as f32 / max as f32 };
            let score = sat * ((max as f32 / 255.0) * 1.4).min(1.0);
            if score > best_score {
                best_score = score;
                best_rgb = (r, g, b);
            }
        }
    }

    if best_score < 0.25 {
        let n = (size * size) as u64;
        let (h, s, v) = rgb_to_hsv((sr / n) as u8, (sg / n) as u8, (sb / n) as u8);
        return hsv_to_argb(h, s, v.max(0.55));
    }
    let (h, s, v) = rgb_to_hsv(best_rgb.0, best_rgb.1, best_rgb.2);
    hsv_to_argb(h, (s * 1.1).min(1.0), v.max(0.50))
}

#[inline]
fn median_u8(buf: &mut [u8], count: usize) -> i32 {
    let slice = &mut buf[..count];
    slice.sort_unstable();
    slice[count / 2] as i32
}

unsafe fn plate_row_color(base: *const u8, stride: usize, y: usize, n: usize) -> u32 {
    let inset = y.min(n - 1 - y);
    let len = n.saturating_sub(2 * inset);
    if len == 0 || len > 48 {
        return 0;
    }
    let mut rr = [0u8; 48];
    let mut rg = [0u8; 48];
    let mut rb = [0u8; 48];
    let mut opaque = 0usize;

    for i in 0..len {
        let (r, g, b, a) = load_rgba_unpremul(base, stride, inset + i, y);
        if a < 240 {
            continue;
        }
        rr[opaque] = r;
        rg[opaque] = g;
        rb[opaque] = b;
        opaque += 1;
    }
    if (opaque as f32) < (len as f32) * 0.9 {
        return 0;
    }

    let mut tmp = [0u8; 48];
    tmp[..opaque].copy_from_slice(&rr[..opaque]);
    let mr = median_u8(&mut tmp, opaque);
    tmp[..opaque].copy_from_slice(&rg[..opaque]);
    let mg = median_u8(&mut tmp, opaque);
    tmp[..opaque].copy_from_slice(&rb[..opaque]);
    let mb = median_u8(&mut tmp, opaque);

    let mut sr: u64 = 0;
    let mut sg: u64 = 0;
    let mut sb: u64 = 0;
    let mut close = 0usize;
    for i in 0..opaque {
        let dist = (rr[i] as i32 - mr).abs() + (rg[i] as i32 - mg).abs() + (rb[i] as i32 - mb).abs();
        if dist >= 48 {
            continue;
        }
        sr += rr[i] as u64;
        sg += rg[i] as u64;
        sb += rb[i] as u64;
        close += 1;
    }
    if (close as f32) < (len as f32) * 0.7 {
        return 0;
    }
    0xFF00_0000 | (((sr / close as u64) as u32) << 16) | (((sg / close as u64) as u32) << 8) | ((sb / close as u64) as u32)
}

/// Zero-copy 48x48 icon top/bottom uniform plate detector + linear gradient extrapolator.
/// Packs `(top_argb << 32) | bot_argb` into a single `i64` (returns `0` when no uniform plate exists).
pub unsafe fn extract_icon_plate_rgba(base: *const u8, w: usize, h: usize, stride: usize, icon_share: f32) -> i64 {
    let n = 48usize;
    if base.is_null() || w < n || h < n || stride < n * 4 {
        return 0;
    }
    let mut top_row = 7usize;
    let mut bot_row = n - 8;
    let mut a = plate_row_color(base, stride, top_row, n);
    let mut b = plate_row_color(base, stride, bot_row, n);
    if a == 0 && b != 0 {
        top_row = 10;
        a = plate_row_color(base, stride, top_row, n);
    } else if b == 0 && a != 0 {
        bot_row = n - 11;
        b = plate_row_color(base, stride, bot_row, n);
    }
    if a == 0 || b == 0 {
        return 0;
    }
    let margin = (1.0 - icon_share) * 0.5;
    let y_a = margin + icon_share * (top_row as f32) / (n as f32);
    let y_b = margin + icon_share * (bot_row as f32) / (n as f32);
    let mut t0 = -y_a / (y_b - y_a);
    let mut t1 = (1.0 - y_a) / (y_b - y_a);
    if top_row != 7 || bot_row != n - 8 {
        t0 = t0.max(-0.35);
        t1 = t1.min(1.35);
    }
    let top_col = mix_rgb(a, b, t0);
    let bot_col = mix_rgb(a, b, t1);
    (((top_col as u64) << 32) | (bot_col as u64)) as i64
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn extracts_warm_accent_from_both_rgba8888_and_rgb565_and_falls_back_on_gray() {
        let mut sunset_rgba = vec![0u8; 64 * 36 * 4];
        for px in sunset_rgba.chunks_exact_mut(4) {
            px.copy_from_slice(&[230, 120, 40, 255]);
        }
        let accent_rgba = unsafe { extract_wallpaper_accent(sunset_rgba.as_ptr(), 64, 36, 64 * 4, false) };
        assert!(((accent_rgba >> 16) & 0xFF) > 180);

        // Same warm orange encoded as RGB_565 (R=28/31, G=30/63, B=5/31)
        let rgb565_val: u16 = (28 << 11) | (30 << 5) | 5;
        let mut sunset_565 = vec![0u8; 64 * 36 * 2];
        for px in sunset_565.chunks_exact_mut(2) {
            px.copy_from_slice(&rgb565_val.to_le_bytes());
        }
        let accent_565 = unsafe { extract_wallpaper_accent(sunset_565.as_ptr(), 64, 36, 64 * 2, true) };
        assert!(((accent_565 >> 16) & 0xFF) > 180 && ((accent_565 >> 16) & 0xFF) > (accent_565 & 0xFF) + 60);

        let mut gray = vec![0u8; 32 * 18 * 4];
        for px in gray.chunks_exact_mut(4) {
            px.copy_from_slice(&[128, 128, 128, 255]);
        }
        assert_eq!(unsafe { extract_wallpaper_accent(gray.as_ptr(), 32, 18, 32 * 4, false) }, DEFAULT_WALLPAPER_ACCENT);
    }

    #[test]
    fn extracts_uniform_icon_plate_as_packed_i64() {
        let mut bmp = vec![0u8; 48 * 48 * 4];
        for y in 0..48 {
            let r = 40 + (y as u8) * 2;
            for x in 0..48 {
                let off = (y * 48 + x) * 4;
                bmp[off..off + 4].copy_from_slice(&[r, 80, 160, 255]);
            }
        }
        let packed = unsafe { extract_icon_plate_rgba(bmp.as_ptr(), 48, 48, 48 * 4, 0.72) };
        assert_ne!(packed, 0);
        let top = ((packed as u64) >> 32) as u32;
        let bot = (packed as u64 & 0xFFFF_FFFF) as u32;
        assert_eq!(top >> 24, 0xFF);
        assert_eq!(bot >> 24, 0xFF);
        assert!(((bot >> 16) & 0xFF) > ((top >> 16) & 0xFF));
    }
}
