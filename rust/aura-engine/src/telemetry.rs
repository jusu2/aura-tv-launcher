//! Zero-allocation Linux POSIX system telemetry (`/proc/stat`, `cpuidle`, `/proc/meminfo`, `statvfs`).
//! Eliminates Java `FileInputStream` / `File` / exception churn on every 10s desktop stats poll.

pub const CPU_MODE_NONE: i64 = 0;
pub const CPU_MODE_PROC_STAT: i64 = 1;
pub const CPU_MODE_CPUIDLE: i64 = 2;

/// Parses the aggregate `cpu ...` line from `/proc/stat` into `(total_ticks, idle_plus_iowait)`.
pub fn parse_proc_stat_cpu(buf: &[u8]) -> Option<(i64, i64)> {
    if buf.len() < 10 || &buf[..3] != b"cpu" {
        return None;
    }
    let line_end = buf.iter().position(|&b| b == b'\n').unwrap_or(buf.len());
    let mut i = 3usize;
    while i < line_end && buf[i] > b' ' {
        i += 1;
    }
    let mut total: i64 = 0;
    let mut idle: i64 = 0;
    let mut iowait: i64 = 0;
    let mut field = 0u8;

    while i < line_end && field < 7 {
        while i < line_end && buf[i] <= b' ' {
            i += 1;
        }
        if i >= line_end {
            break;
        }
        let start = i;
        let mut num: i64 = 0;
        while i < line_end && buf[i] > b' ' {
            let b = buf[i];
            if !b.is_ascii_digit() {
                return None;
            }
            num = num.saturating_mul(10).saturating_add((b - b'0') as i64);
            i += 1;
        }
        if i == start {
            break;
        }
        total = total.saturating_add(num);
        if field == 3 {
            idle = num;
        } else if field == 4 {
            iowait = num;
        }
        field += 1;
    }
    if field >= 4 {
        Some((total, idle.saturating_add(iowait)))
    } else {
        None
    }
}

/// Parses an ASCII non-negative integer from a byte slice (skips leading whitespace).
pub fn parse_ascii_i64(buf: &[u8]) -> Option<i64> {
    let mut i = 0usize;
    while i < buf.len() && buf[i] <= b' ' {
        i += 1;
    }
    let start = i;
    let mut num: i64 = 0;
    while i < buf.len() && buf[i].is_ascii_digit() {
        num = num.saturating_mul(10).saturating_add((buf[i] - b'0') as i64);
        i += 1;
    }
    if i > start { Some(num) } else { None }
}

/// Parses `MemAvailable:` and `MemTotal:` (in MB) from `/proc/meminfo` bytes without allocations.
pub fn parse_proc_meminfo_mb(buf: &[u8]) -> Option<(i64, i64)> {
    const TOTAL_PREFIX: &[u8] = b"MemTotal:";
    const AVAIL_PREFIX: &[u8] = b"MemAvailable:";
    let mut avail: i64 = -1;
    let mut total: i64 = -1;
    let mut pos = 0usize;

    while pos < buf.len() && (avail < 0 || total < 0) {
        let end = buf[pos..].iter().position(|&b| b == b'\n').map(|o| pos + o).unwrap_or(buf.len());
        let line = &buf[pos..end];
        if total < 0 && line.starts_with(TOTAL_PREFIX) {
            if let Some(kb) = parse_ascii_i64(&line[TOTAL_PREFIX.len()..]) {
                if kb > 0 {
                    total = kb / 1024;
                }
            }
        } else if avail < 0 && line.starts_with(AVAIL_PREFIX) {
            if let Some(kb) = parse_ascii_i64(&line[AVAIL_PREFIX.len()..]) {
                if kb >= 0 {
                    avail = kb / 1024;
                }
            }
        }
        pos = end + 1;
    }
    if avail >= 0 && total > 0 {
        Some((avail, total))
    } else {
        None
    }
}

#[cfg(target_os = "android")]
extern "C" {
    fn aura_read_file_bytes(path: *const std::ffi::c_char, buf: *mut u8, cap: i32) -> i32;
    fn aura_statvfs_avail_bytes(path: *const std::ffi::c_char) -> i64;
}

/// Samples CPU (`/proc/stat` or `cpuidle`), `/proc/meminfo`, and `statvfs` in one zero-heap syscall burst.
/// Output layout: `[cpu_mode, cpu_total_or_cores, cpu_idle, mem_avail_mb, storage_free_bytes]`.
#[cfg(target_os = "android")]
pub unsafe fn sample_system_stats(data_path: *const std::ffi::c_char, skip_proc_stat: bool) -> [i64; 5] {
    let mut out = [CPU_MODE_NONE, -1, -1, -1, -1];
    let mut buf = [0u8; 2048];

    if !skip_proc_stat {
        let n = aura_read_file_bytes(b"/proc/stat\0".as_ptr() as *const _, buf.as_mut_ptr(), buf.len() as i32);
        if n > 0 {
            if let Some((total, idle)) = parse_proc_stat_cpu(&buf[..n as usize]) {
                out[0] = CPU_MODE_PROC_STAT;
                out[1] = total;
                out[2] = idle;
            }
        }
    }

    if out[0] == CPU_MODE_NONE {
        // Fallback for kernels with restricted /proc/stat: aggregate cpuidle microseconds on stack.
        let mut idle_sum: i64 = 0;
        let mut cores: i64 = 0;
        let mut path_buf = [0u8; 64];
        for cpu in 0u8..8 {
            let mut any = false;
            for state in 0u8..8 {
                let prefix = b"/sys/devices/system/cpu/cpu";
                let mid = b"/cpuidle/state";
                let suffix = b"/time\0";
                let mut idx = 0usize;
                path_buf[idx..idx + prefix.len()].copy_from_slice(prefix);
                idx += prefix.len();
                path_buf[idx] = b'0' + cpu;
                idx += 1;
                path_buf[idx..idx + mid.len()].copy_from_slice(mid);
                idx += mid.len();
                path_buf[idx] = b'0' + state;
                idx += 1;
                path_buf[idx..idx + suffix.len()].copy_from_slice(suffix);

                let n = aura_read_file_bytes(path_buf.as_ptr() as *const _, buf.as_mut_ptr(), 64);
                let Some(val) = (if n > 0 { parse_ascii_i64(&buf[..n as usize]) } else { None }) else {
                    break;
                };
                idle_sum = idle_sum.saturating_add(val);
                any = true;
            }
            if !any {
                break;
            }
            cores += 1;
        }
        if cores > 0 {
            out[0] = CPU_MODE_CPUIDLE;
            out[1] = cores;
            out[2] = idle_sum;
        }
    }

    let mn = aura_read_file_bytes(b"/proc/meminfo\0".as_ptr() as *const _, buf.as_mut_ptr(), buf.len() as i32);
    if mn > 0 {
        if let Some((avail_mb, _total_mb)) = parse_proc_meminfo_mb(&buf[..mn as usize]) {
            out[3] = avail_mb;
        }
    }

    if !data_path.is_null() {
        out[4] = aura_statvfs_avail_bytes(data_path);
    }
    out
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_proc_stat_aggregate_and_tab_four_field_lines() {
        let stat = b"cpu  100 10 40 800 20 15 15 0 0 0\ncpu0 50 5 20 400 10 8 7\n";
        assert_eq!(parse_proc_stat_cpu(stat), Some((1000, 820)));

        let four_fields = b"cpu\t50  25 25 900  \n";
        assert_eq!(parse_proc_stat_cpu(four_fields), Some((1000, 900)));
    }

    #[test]
    fn rejects_malformed_proc_stat_and_parses_meminfo() {
        assert_eq!(parse_proc_stat_cpu(b""), None);
        assert_eq!(parse_proc_stat_cpu(b"intr 123 456\n"), None);
        assert_eq!(parse_proc_stat_cpu(b"cpu 10 20\n"), None);
        assert_eq!(parse_proc_stat_cpu(b"cpu a b c d\n"), None);

        let mem = b"MemTotal:        1950720 kB\nMemFree:          120000 kB\nMemAvailable:     768000 kB\n";
        assert_eq!(parse_proc_meminfo_mb(mem), Some((750, 1905)));
        assert_eq!(parse_proc_meminfo_mb(b"MemTotal: bad\n"), None);
    }
}
