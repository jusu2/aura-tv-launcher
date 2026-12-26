//! Native f64/f32 astronomical & calendar calculations (`Lunar`, `Sun`, `Sky`).
//! Bit-exact parity with Aura's JVM domain model while executing in native ARM VFP/NEON code.

use std::f64::consts::PI;

pub fn jd_from_date(dd: i32, mm: i32, yy: i32) -> i64 {
    let a = (14 - mm) / 12;
    let y = (yy + 4800 - a) as i64;
    let m = (mm + 12 * a - 3) as i64;
    let jd = dd as i64 + (153 * m + 2) / 5 + 365 * y + y / 4 - y / 100 + y / 400 - 32045;
    if jd < 2299161 {
        dd as i64 + (153 * m + 2) / 5 + 365 * y + y / 4 - 32083
    } else {
        jd
    }
}

pub fn new_moon_day(k: i32, tz: f64) -> i64 {
    let kf = k as f64;
    let t = kf / 1236.85;
    let t2 = t * t;
    let t3 = t2 * t;
    let dr = PI / 180.0;
    let jd1 = 2415020.75933 + 29.53058868 * kf + 0.0001178 * t2 - 0.000000155 * t3
        + 0.00033 * ((166.56 + 132.87 * t - 0.009173 * t2) * dr).sin();
    let m = 359.2242 + 29.10535608 * kf - 0.0000333 * t2 - 0.00000347 * t3;
    let mpr = 306.0253 + 385.81691806 * kf + 0.0107306 * t2 + 0.00001236 * t3;
    let f = 21.2964 + 390.67050646 * kf - 0.0016528 * t2 - 0.00000239 * t3;
    let mut c1 = (0.1734 - 0.000393 * t) * (m * dr).sin() + 0.0021 * (2.0 * dr * m).sin();
    c1 = c1 - 0.4068 * (mpr * dr).sin() + 0.0161 * (dr * 2.0 * mpr).sin() - 0.0004 * (dr * 3.0 * mpr).sin();
    c1 = c1 + 0.0104 * (dr * 2.0 * f).sin()
        - 0.0051 * (dr * (m + mpr)).sin()
        - 0.0074 * (dr * (m - mpr)).sin()
        + 0.0004 * (dr * (2.0 * f + m)).sin();
    c1 = c1 - 0.0004 * (dr * (2.0 * f - m)).sin()
        - 0.0006 * (dr * (2.0 * f + mpr)).sin()
        + 0.0010 * (dr * (2.0 * f - mpr)).sin()
        + 0.0005 * (dr * (2.0 * mpr + m)).sin();
    let dt = if t < -11.0 {
        0.001 + 0.000839 * t + 0.0002261 * t2 - 0.00000845 * t3 - 0.000000081 * t * t3
    } else {
        -0.000278 + 0.000265 * t + 0.000262 * t2
    };
    (jd1 + c1 - dt + 0.5 + tz / 24.0).floor() as i64
}

pub fn sun_longitude(jdn: i64, tz: f64) -> i32 {
    let t = (jdn as f64 - 2451545.5 - tz / 24.0) / 36525.0;
    let t2 = t * t;
    let dr = PI / 180.0;
    let m = 357.52910 + 35999.05030 * t - 0.0001559 * t2 - 0.00000048 * t * t2;
    let l0 = 280.46645 + 36000.76983 * t + 0.0003032 * t2;
    let dl = (1.914600 - 0.004817 * t - 0.000014 * t2) * (dr * m).sin()
        + (0.019993 - 0.000101 * t) * (dr * 2.0 * m).sin()
        + 0.000290 * (dr * 3.0 * m).sin();
    let mut l = (l0 + dl) * dr;
    l -= PI * 2.0 * (l / (PI * 2.0)).floor();
    (l / PI * 6.0).floor() as i32
}

fn lunar_month_11(yy: i32, tz: f64) -> i64 {
    let k = ((jd_from_date(31, 12, yy) - 2415021) as f64 / 29.530588853).floor() as i32;
    let nm = new_moon_day(k, tz);
    if sun_longitude(nm, tz) >= 9 {
        new_moon_day(k - 1, tz)
    } else {
        nm
    }
}

fn leap_month_offset(a11: i64, tz: f64) -> i32 {
    let k = ((a11 as f64 - 2415021.076998695) / 29.530588853 + 0.5).floor() as i32;
    let mut i = 1;
    let mut arc = sun_longitude(new_moon_day(k + i, tz), tz);
    loop {
        let last = arc;
        i += 1;
        arc = sun_longitude(new_moon_day(k + i, tz), tz);
        if arc == last || i >= 14 {
            break;
        }
    }
    i - 1
}

/// Converts Gregorian `(dd, mm, yy)` + UTC offset to packed `i64`:
/// bits `[0..8)=day, [8..16)=month, [16..48)=year, [48..56)=leap`. Zero heap allocation.
pub fn lunar_from_solar_packed(dd: i32, mm: i32, yy: i32, tz: f64) -> i64 {
    let day = jd_from_date(dd, mm, yy);
    let mut k = ((day as f64 - 2415021.076998695) / 29.530588853).floor() as i32 + 1;
    let mut month_start = new_moon_day(k, tz);
    while month_start > day {
        k -= 1;
        month_start = new_moon_day(k, tz);
    }
    let mut a11 = lunar_month_11(yy, tz);
    let mut b11 = a11;
    let mut lunar_year = if a11 >= month_start {
        a11 = lunar_month_11(yy - 1, tz);
        yy
    } else {
        b11 = lunar_month_11(yy + 1, tz);
        yy + 1
    };
    let lunar_day = (day - month_start + 1) as i32;
    let diff = ((month_start - a11) as f64 / 29.0).floor() as i32;
    let mut leap = 0i32;
    let mut lunar_month = diff + 11;
    if b11 - a11 > 365 {
        let leap_diff = leap_month_offset(a11, tz);
        if diff >= leap_diff {
            lunar_month = diff + 10;
            if diff == leap_diff {
                leap = 1;
            }
        }
    }
    if lunar_month > 12 {
        lunar_month -= 12;
    }
    if lunar_month >= 11 && diff < 4 {
        lunar_year -= 1;
    }
    let packed: u64 = (lunar_day as u64 & 0xFF)
        | (((lunar_month as u64) & 0xFF) << 8)
        | (((lunar_year as u32) as u64) << 16)
        | (((leap as u64) & 0xFF) << 48);
    packed as i64
}

/// NOAA offline sunrise/sunset equation. Returns packed `(sunrise << 32) | (sunset & 0xFFFFFFFF)`
/// or `i64::MIN` when polar day/night has no rise/set. Zero heap allocation.
pub fn sun_rise_set_packed(day_of_year: i32, latitude: f64, longitude: f64, tz_offset_min: i32) -> i64 {
    let g = 2.0 * PI / 365.0 * (day_of_year - 1) as f64;
    let eq_time = 229.18
        * (0.000075
            + 0.001868 * g.cos()
            - 0.032077 * g.sin()
            - 0.014615 * (2.0 * g).cos()
            - 0.040849 * (2.0 * g).sin());
    let decl = 0.006918
        - 0.399912 * g.cos()
        + 0.070257 * g.sin()
        - 0.006758 * (2.0 * g).cos()
        + 0.000907 * (2.0 * g).sin()
        - 0.002697 * (3.0 * g).cos()
        + 0.00148 * (3.0 * g).sin();
    let lat = latitude.to_radians();
    let cos_ha = 90.833f64.to_radians().cos() / (lat.cos() * decl.cos()) - lat.tan() * decl.tan();
    if !(-1.0..=1.0).contains(&cos_ha) {
        return i64::MIN;
    }
    let ha = cos_ha.acos().to_degrees();
    let offset = tz_offset_min as f64;
    let rise = (720.0 - 4.0 * (longitude + ha) - eq_time + offset).round() as i32;
    let set = (720.0 - 4.0 * (longitude - ha) - eq_time + offset).round() as i32;
    (((rise as u32 as u64) << 32) | (set as u32 as u64)) as i64
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lunar_matches_known_chinese_new_year_2025() {
        // 2025-01-29 UTC+8 is Lunar New Year (Year 2025, Month 1, Day 1, non-leap).
        let p = lunar_from_solar_packed(29, 1, 2025, 8.0) as u64;
        assert_eq!(p & 0xFF, 1);
        assert_eq!((p >> 8) & 0xFF, 1);
        assert_eq!(((p >> 16) & 0xFFFF_FFFF) as i32, 2025);
        assert_eq!((p >> 48) & 0xFF, 0);
    }

    #[test]
    fn sun_rise_set_matches_beijing_equinox_and_handles_polar_night() {
        // Beijing ~39.9N, 116.4E, UTC+8 (+480 min) on day 80 (March equinox)
        let p = sun_rise_set_packed(80, 39.9, 116.4, 480);
        assert_ne!(p, i64::MIN);
        let rise = ((p as u64) >> 32) as i32;
        let set = (p as u64 & 0xFFFF_FFFF) as i32;
        assert!((360..=410).contains(&rise), "unexpected rise={rise}");
        assert!((1090..=1140).contains(&set), "unexpected set={set}");
        // Svalbard polar winter -> no rise/set
        assert_eq!(sun_rise_set_packed(355, 78.2, 15.6, 60), i64::MIN);
    }
}
