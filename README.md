# Aura TV Launcher

Ultra-lightweight, bare-metal **Kotlin 2.0** Android TV launcher engineered for smooth focus physics, translucent glass UI, live 4K image/video wallpapers, and minimal memory footprint on low-RAM streaming hardware (including Chromecast with Google TV).

- **100% Pure Kotlin (Main + Tests)**: 28 cohesive source modules (~13.2K LOC) + 14 test suites (**341 JVM unit tests** + **18 Python tool tests**), **0 Java files**, **0 Lint errors**, **0 compiler warnings**.
- **Zero Heavy Frameworks**: No Compose, Coroutines, Hilt, OkHttp, Glide, or Gson — R8-minified APK is **~720 KB** (`classes.dex` ~319 KB compressed, 570 classes / 4,201 methods).
- **Industrial Performance**: Off-main-thread `AuraApp` startup prewarming, zero-allocation custom `onDraw` paths, spring focus physics (`DynamicAnimation`), translucent glass settings drawer with live preview, and an embedded **Android 14 ART Baseline Profile** (`assets/dexopt/baseline.prof`).
- **Broad Android TV Compatibility**: Minimum Android 8.0 (API 26), targetSdk 34, architecture-independent (no native `.so` bloat), with opt-in OEM helpers (Chromecast Home redirect, HDMI/TV input switching, Projectivy wallpaper plugin support).

Building requires JDK 17 and Android SDK 34.

```sh
./gradlew testDebugUnitTest lintDebug assembleSideload
python3 -m unittest discover -s tools/tests
```

To install on a TV, install Android platform-tools (`adb`), enable debugging on the TV and authorize the computer. Python 3 is required by the included ADB helpers.

```sh
TV_HOST=192.168.1.50 STOCK_LAUNCHER=none ./build-and-install.sh
```

On Windows, use `./build-and-install.ps1 -TvHost 192.168.1.50 -StockLauncher none`. The scripts set Aura as the default Home. If `STOCK_LAUNCHER` / `-StockLauncher` names a package, they also disable that launcher; `none` leaves it enabled. Follow the on-device Home settings if the firmware does not accept the change.

On Chromecast / Google TV, the system can record Aura as the Home role holder while still resolving HOME to Google’s higher-priority launcher. The launcher settings now show this distinction. Select Aura as the default Home and enable its “Home key” accessibility helper when prompted. The helper redirects the stock HOME activity only while Aura remains the chosen Home (unless a theme explicitly configures `stock_home_redirect`). It does not disable Google packages. Boot handling and short Home presses use the same choice; the firmware’s long-press action remains available.

Installing an APK alone is not proof that boot/Home integration works. Verify a real reboot and a short Home press on the target firmware. Wireless ADB availability after reboot is controlled by Android and may need re-enabling independently of Aura.

Local wallpaper supports the app's external `wallpapers` directory and `/sdcard/Wallpapers`; shared files require media access. Online sources need network access. Optional remote-key services must be enabled in Android accessibility settings or by the installation script's documented options.

For device measurements, reset the frame counters, navigate the desktop with the remote, then capture recent frame durations and memory:

```sh
TV_HOST=192.168.1.50 python3 tools/measure_perf.py --reset
# Navigate the launcher for a representative interval.
TV_HOST=192.168.1.50 python3 tools/measure_perf.py > performance.json
```

The default frame budget is 16.67 ms (60 Hz); use `--frame-budget-ms 20` for 50 Hz or `--frame-budget-ms 33.33` for 30 Hz. Check the active mode in `adb shell dumpsys display`; a 4K/30 Hz output cannot show 60 animation frames per second. `--launch` also reports Android's `am start -W` result. The frame percentiles are calculated from the recent frames returned by `dumpsys gfxinfo`; the over-budget percentage is a simple threshold calculation, not Android's own jank classification.


Application catalogue queries, labels and card discovery run on a coalescing worker. Only the latest complete result is applied on the UI thread, and background/trimmed activities reject old results. Reordering reuses loaded entries instead of rescanning packages. Artwork updates use RecyclerView payloads so they do not reset an in-progress focus animation. Geometry corrections compare the highlight’s destination rather than its intermediate spring position.

Desktop and library launches share a short scale-and-fade transition, with a fade-only variant for reduced motion. Remote press feedback starts on key down without delaying the activity launch. The system animation scale and the destination app still affect the visible transition. A Home request takes precedence over restoring an old library focus, so returning Home resets the dock reliably.

Video wallpaper pauses immediately when Home loses visibility. Short visits to another app keep the decoder ready. After 30 seconds in the background, Home releases the decoder when a transition image is available, retains the source and playback position, and restores playback on return. The image remains until the decoder reports its first video frame. Memory-pressure handling can release additional artwork while Home is hidden.

Android 8.0 or newer is the minimum supported API, not a promise that every TV firmware behaves identically. The APK contains no native libraries tied to a CPU architecture. Default Home selection, remote keys, plugin availability, codecs and display refresh modes still need testing on each target device; manufacturer-specific settings are opt-in.

Palette extraction reuses an image's decoded pixels before dimming and GPU upload. Switching from video to an image or an empty background releases the obsolete decoder; an ordinary short visit to another app still keeps it ready. Colour animations use Android's existing evaluator, resume from the displayed colour when interrupted, and avoid repeating a transition to the same target. Closing the app library cancels its queued work and shuts down its worker; its small label cache remains reusable and accounts for locale changes.

`tools/measure_perf.py --cpu-seconds 30` also samples Aura's process CPU using Linux CPU time counters. `one_core_percent` uses one logical CPU as 100%; it does not include the system's separate video decoder or compositor processes. For comparisons, keep the source, display mode and remote input sequence fixed, warm the artwork caches, and avoid simultaneous user input. A single memory snapshot or a frame-time sample is not proof of a general improvement.

The dock uses reusable springs for focus magnification, a small lift and neighboring tiles. Retargeting preserves velocity; mouse hover requests tile focus without launching it. Layout bounds remain fixed, and springs/layers are released or settled when holders detach or Home pauses. The slab stretches gently without changing icon layout. The same tile spring is used in subsequent rows; one adjacent row is prepared so focus and a 320 ms scroll can start together. Shelf text fades when leaving the dock instead of disappearing immediately. Reduced motion and disabled animation settings retain their original behavior.

Frosted dock glass uses a 128-pixel-wide blurred wallpaper texture (128×72, 36 KiB on a 16:9 display), computed on the existing wallpaper worker before GPU upload. Video uses its extracted representative frame; this is cached frost, not a live blur of every video frame. There is no full-screen screenshot or blur pass during dock navigation. Launcher settings expose glass transparency from 0 (opaque) to 100 (invisible slab), in one-percent steps with five presets. Confirmation saves the value; Cancel leaves it unchanged. This changes the slab and its rim only, not app artwork or focus highlighting. The underlying `dock_opacity` theme/preference remains opacity, now accepting 0–100, so existing choices keep their meaning.

Glass colours, edges and radii are defined once in `res/values/glass.xml`. Settings, library panels and popup menus share `GlassSurface` and the same small wallpaper texture; rows and buttons use shared material drawables instead of their own blur passes. Dialogs use the same glass theme. A single weak view registry refreshes open surfaces when the texture changes, without retaining closed activities. The default personalized greeting is Filipe; it keeps its original capitalization.

Version 3.1 separates desktop focus geometry (`FocusHighlight` / `FocusAnchor`) from shelf content and viewport policy (`HomeGridLayoutManager` / `GridViewport`). Layout corrections only adjust the focus frame; they do not replay focus callbacks, title fades or scroll requests. Closing the controller removes its listeners, and hiding or pausing Home stops its springs. Shelf transitions reject obsolete targets, including an A→B→A reversal before the outgoing title fade completes.

Build `assembleSideload` for this Chromecast: it uses release optimization with the existing debug certificate, so an update preserves installed data. `assembleRelease` produces an unsigned artifact unless all of `AURA_KEYSTORE_PATH`, `AURA_KEYSTORE_PASSWORD`, `AURA_KEY_ALIAS` and `AURA_KEY_PASSWORD` are supplied by the environment. Partial credentials fail configuration. Release builds never silently use the debug certificate. A production certificate must be managed separately; changing certificates does not automatically upgrade an existing debug-signed installation. No production signing key is generated or stored by the project.

For repeatable device checks, keep the remote idle and run:

```sh
TV_HOST=192.168.1.50 python3 tools/check_navigation.py --output captures/navigation-run --frame-budget-ms 33.33
```

This brings Aura to the foreground, checks rapid reversals, cross-row navigation and return from settings, and writes raw frame/memory reports plus `report.json`. It preserves user preferences and exits nonzero on failed assertions. It records Android's own frame/jank statistics separately from recent-frame completion timings, and does not record the screen during timing. Use the same wallpaper, display mode and input sequence for before/after runs; video content, decoder activity, temperature and other apps can still confound a comparison. The script is a regression check, not proof of universal smoothness.
