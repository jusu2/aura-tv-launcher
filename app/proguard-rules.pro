# Shrink and optimise, but keep class and method names: the size win comes from dropping unused
# AndroidX code, not from renaming, and readable stack traces matter more in a sideloaded app
# where crash reports arrive as screenshots.
-dontobfuscate

# Aggressive bytecode optimization passes (inlining, constant propagation, dead code pruning)
-optimizationpasses 5

# Keep JNI bridge class and native methods intact under R8 shrinking
-keep class com.gathin.tvhome.RustCore {
    native <methods>;
}

# Eliminate debug logging calls in release bytecode for zero runtime overhead
-assumenosideeffects class android.util.Log {
    public static boolean isLoggable(java.lang.String, int);
    public static int v(...);
    public static int d(...);
}
