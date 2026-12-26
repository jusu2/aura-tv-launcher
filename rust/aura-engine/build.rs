use std::env;
use std::path::PathBuf;
use std::process::Command;

fn main() {
    println!("cargo:rerun-if-changed=c_shim/jni_helpers.c");
    if env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("android") {
        return;
    }

    let cc = env::var("AURA_NDK_CC").expect("AURA_NDK_CC must point to NDK clang for target");
    let ar = env::var("AURA_NDK_AR").expect("AURA_NDK_AR must point to NDK llvm-ar");
    let out_dir = PathBuf::from(env::var("OUT_DIR").unwrap());
    let obj = out_dir.join("jni_helpers.o");
    let lib = out_dir.join("libaura_jni_helpers.a");

    let st = Command::new(&cc)
        .args(["-Oz", "-fPIC", "-c", "c_shim/jni_helpers.c", "-o"])
        .arg(&obj)
        .status()
        .expect("Failed to invoke NDK clang");
    assert!(st.success(), "NDK clang failed compiling jni_helpers.c");

    let st_ar = Command::new(&ar)
        .args(["rcs"])
        .arg(&lib)
        .arg(&obj)
        .status()
        .expect("Failed to invoke NDK llvm-ar");
    assert!(st_ar.success(), "NDK llvm-ar failed");

    println!("cargo:rustc-link-search=native={}", out_dir.display());
    println!("cargo:rustc-link-lib=static=aura_jni_helpers");
    // Pure zero-EGL native core: only libjnigraphics.so (for zero-copy AndroidBitmap_lockPixels).
    println!("cargo:rustc-link-lib=jnigraphics");
}
