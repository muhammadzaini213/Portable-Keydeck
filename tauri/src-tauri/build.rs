fn main() {
    // PC audio capture uses CoreAudio functions from macOS 14.2. Linked
    // weakly, the receiver still starts on older systems, where
    // `audio_native::unavailable` keeps it from calling them.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("macos") {
        println!("cargo:rustc-link-arg-bins=-weak_framework");
        println!("cargo:rustc-link-arg-bins=CoreAudio");
    }
    tauri_build::build()
}
