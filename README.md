# Aura TV Launcher (v7.4.0)

Ultra-lightweight, bare-metal **Kotlin 2.0 + Rust Native Core** Android TV launcher engineered for silky 10-foot remote physics, Linear-RGB optical Liquid Glass UI, pure native 16:9 TV banners, instant single-pass 4K wallpaper switching, centralized luminance-adaptive desktop typography, anti-brick safety, and minimal memory footprint on low-RAM streaming hardware (Chromecast with Google TV, Android TV / Google TV boxes).

## Core Engineering Highlights

- **Zero Heavy Frameworks (~1.4 MB Dual-ABI APK)**: No Compose, Coroutines, Hilt, OkHttp, Glide, ZXing, or Gson — only `androidx.recyclerview` and `androidx.dynamicanimation`, R8-minified with `-Xlambdas=indy` and a CI-enforced 100%-matched Android 14 ART Baseline Profile (`tools/verify_baseline_profile.py`).
- **11-Domain Modular Architecture + Single-Source Cross-Cutting Core**:
  - `platform/AppLaunchRouter`: Single launch gateway unifying `AppPinLock`, `LaunchActions` overrides, `LaunchMotion` transitions, `LastOpened` history, and failure HUD feedback across tiles, App Library, top bar, remote hotkeys, Open-on-Start, and `market://launch`.
  - `glass/GlassOverlays` (`GlassHud` + `GlassPopupMenu` + 2-tier `DIM` tokens + ref-counted desktop depth pushback): Zero-permission obsidian glass pill HUD replacing system Toasts (with background Service fallback) and unified liquid-glass popups.
  - `core/DesktopBridge` + `wallpaper/WallpaperSession`: Single in-process bridge (ref-counted overlay depth, live settings revision, explicit `WallpaperState` state machine + 5 s switch watchdog with automatic cached fallback) replacing fragmented callbacks and eliminating overlay wallpaper-switch deadlocks.
  - `core/LauncherPrefs` + `core/AtomicFiles` + `library/AppCatalog` + `library/AppArtworkLoader` + `motion/MotionFeedback`: Zero raw `getSharedPreferences` calls outside `LauncherPrefs` (Direct-Boot-safe DE/CE isolation), unified single-pass app scanning and memory-capped banner/icon loading across Home grid, Edit preview, App Library, and Top Bar.
  - Thin orchestrators (`MainActivity` ~610 LOC, `LauncherSettingsActivity` ~280 LOC) preserving all AndroidManifest entrypoints and `RustCore` JNI signatures in root `com.gathin.tvhome`.
- **Linear-RGB Optical Color & Global Motion Engine (`glass/` + `motion/`)**:
  - `ColorEngine`: 5 KiB static IEC 61966-2-1 sRGB ↔ Linear-RGB LUT (0 float ops, 0 heap allocs per frame) so complementary hue glides (e.g. red ↔ cyan) stay physically luminous without midpoint greying.
  - `MotionEngine`: Hardware refresh-rate adaptive physics (`DisplayRefreshProfile`: `LOW_30HZ` / `STANDARD_60HZ` / `HIGH_120HZ` synced on launch & AFR resume), harmonic spring lock, and zero-`.withLayer()` `MotionTransitions` with zero hardcoded durations outside `motion/`.
- **Pure Native 16:9 TV Banners & Clean Bannerless Fallback (`AppAdapter` + `ColorEngine`)**: Displays authentic official 16:9 TV banners cleanly at full clarity, with a restrained Rust-extracted gradient plate for bannerless apps, `0..50 dp` live corner radius, and a clean Edit App dialog (custom name, highlight glow color, group, PIN lock, hide/reset).
- **Instant Wallpaper Switching & Centralized Adaptive Typography (`wallpaper/` + `glass/ColorEngine` + `glass/DesktopToneEngine`)**: Dedicated interactive-priority `AppExecutors.wallpaper()` fast-lane, single-pass decode with RAM downscale + 240 ms smooth dual-layer crossfade, 3-source active visual Carousel (never blank), cached local/Bing/plugin metadata + next-image prefetch, live video preview behind the Settings drawer, and `DesktopToneEngine` / `DesktopToneCoordinator` as the single source of truth resolving immutable typography & shadow tokens for all six desktop layers (Clock, Header, Hero, Grid Labels, Wallpaper Caption, Dock Page Dots) with zero hardcoded view colors.
- **Single-Source-of-Truth Rust Native Core (`libaura_engine.so`)**:
  - Zero EGL contexts, zero extra threads, compiled with `opt-level = 3`, `lto = true`, `codegen-units = 1`, `panic = "abort"`, linking only `libjnigraphics.so`, `libdl.so`, `libc.so`.
  - `pixel`: True 0-alloc `thread_local!` in-place 3-pass box blur with exact 24-bit fixed-point reciprocal division (zero inner-loop `udiv`), pure-integer `Q8.8` Rec.709 `HeroArt` saturation + blur (ARM NEON auto-vectorized), and 64×64 dual-polarity `OpticalGlass` micro-grain.
  - `color`: Zero-copy `AndroidBitmap_lockPixels` palette & icon-plate extraction supporting both `RGBA_8888` and `RGB_565` natively.
  - `telemetry`: Zero-heap Linux POSIX `/proc/stat`, `cpuidle`, `/proc/meminfo`, and `statvfs` sampling (also backing honest, zero-fake-metrics `MemoryCleaner`).
- **Anti-Brick Safety & Auto Hardware Tiering**:
  - `SafeModeGuard` (Direct-Boot-safe Device Protected Storage): detects 3 consecutive startup crashes within 20s and automatically drops into Safe Mode (plain app grid + one-click reset/recovery pill) so a TV can never boot-loop.
  - `DeviceTier`: automatically classifies low-RAM (`≤ 1.5 GB`) boxes to lightweight defaults while preserving full springs and Liquid Glass on standard/high-RAM TVs.
  - HTTPS-first `network_security_config.xml` + `UrlSafety` blocking cleartext HTTP on public hosts, HTTPS→HTTP downgrades, and public→LAN SSRF redirects.
- **10-Foot Experience & Utilities**:
  - **Phone QR Transfer (`LanTransferServer` + `QrMatrix`)**: Zero-dependency built-in ISO/IEC 18004 QR encoder + ephemeral `ServerSocket` web UI (starts only when open, 0 bytes RAM when closed, session-token authenticated) to push 4K wallpapers, videos, and `config.json` from any phone browser on Wi-Fi.
  - **App Organization & 4-Step D-Pad PIN Lock**: Smart + custom app groups, A–Z / Chinese Pinyin initial quick-jump ribbon, keyword/acronym filter, and remote-native 4-arrow (`↑ ↓ ← →`) salted SHA-256 App Lock.
  - **Explicit `HomeStateMachine`**: Deterministic lifecycle & focus-restoration coordinator tested across out-of-order Home intents, async package refreshes, and memory trims.

## Verified Real-Hardware Baseline (Chromecast with Google TV, `armeabi-v7a`, 4K/30Hz, Mali-G31)

- **TRUE UI+RT Frame Latency**: `P50 = 2.52 ms`, `P95 = 4.51 ms`, `P99 = 5.26 ms`, `MAX = 5.26 ms` (`0.00%` Legacy Jank, `0` Missed Vsync / Slow UI / Slow Bitmap Upload).
- **Memory**: Settled desktop `82.7 MB PSS` (`5.68 MB` Java Heap, `16.3 MB` Native Heap); live 4K Bing wallpaper `103.1 MB PSS`; `0` Activity/View leaks after Settings drawer cycles.

## Building & Testing

Building requires JDK 17 and Android SDK 34 (`rust/aura-engine` is pre-compiled for `armeabi-v7a` and `arm64-v8a` under `app/src/main/jniLibs/`).

```sh
./gradlew testSideloadUnitTest compileSideloadKotlin lintSideload assembleSideload
python3 tools/verify_baseline_profile.py
(cd rust/aura-engine && cargo test)
python3 -m unittest discover -s tools/tests
```

GitHub Actions (`.github/workflows/ci.yml` & `.github/workflows/build-rust-jni.yml`) automates all test/lint/bytecode/APK-size gates on every push and provides reproducible cloud dual-ABI Rust `.so` builds.

## Installing & Hardware Verification

Install Android `platform-tools` (`adb`), enable debugging on the TV, and run:

```sh
TV_HOST=192.168.1.50 STOCK_LAUNCHER=none ./build-and-install.sh
```

On Windows, use `./build-and-install.ps1 -TvHost 192.168.1.50 -StockLauncher none`.

On Chromecast / Google TV, select Aura as the default Home and enable its "Home key" accessibility helper when prompted. The helper redirects the stock HOME activity only while Aura remains the chosen Home (unless a theme explicitly configures `stock_home_redirect`), without disabling Google packages.

### Performance & Navigation Regression Tools

```sh
TV_HOST=192.168.1.50 python3 tools/measure_perf.py --reset
# Navigate the launcher with the remote, then sample:
TV_HOST=192.168.1.50 python3 tools/measure_perf.py --frame-budget-ms 33.33 > performance.json

# Automated rapid reversal, cross-row navigation & settings return check:
TV_HOST=192.168.1.50 python3 tools/check_navigation.py --output captures/navigation-run --frame-budget-ms 33.33
```

## Release Signing

- `assembleSideload`: R8-minified release build signed with the debug certificate so updates preserve installed TV data.
- `assembleRelease`: Produces an unsigned APK unless all four environment variables (`AURA_KEYSTORE_PATH`, `AURA_KEYSTORE_PASSWORD`, `AURA_KEY_ALIAS`, `AURA_KEY_PASSWORD`) are supplied.
