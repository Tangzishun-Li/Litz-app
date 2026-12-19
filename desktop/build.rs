fn main() {
    #[cfg(windows)]
    windows_icon();
}

#[cfg(windows)]
fn windows_icon() {
    use image::codecs::ico::{IcoEncoder, IcoFrame};
    use std::{env, fs::File, path::PathBuf};
    const MASTER: &str = "../docs/brand/Litz.png";
    println!("cargo:rerun-if-changed={MASTER}");
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=Cargo.toml");
    let icon = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join("litz.ico");
    let logo = image::open(MASTER).expect("Litz app icon master");
    let frames: Vec<_> = [16, 24, 32, 48, 64, 128, 256]
        .into_iter()
        .map(|edge| {
            let pixels = logo
                .resize_exact(edge, edge, image::imageops::FilterType::Lanczos3)
                .to_rgba8();
            IcoFrame::as_png(pixels.as_raw(), edge, edge, image::ExtendedColorType::Rgba8).unwrap()
        })
        .collect();
    IcoEncoder::new(File::create(&icon).unwrap())
        .encode_images(&frames)
        .unwrap();
    winresource::WindowsResource::new()
        .set_icon(icon.to_str().expect("Windows icon path"))
        .set("ProductName", "Litz")
        .set("FileDescription", "Litz Desktop Preview")
        .set("OriginalFilename", "Litz.exe")
        .set("InternalName", "Litz")
        .set("LegalCopyright", "Litz contributors")
        .compile()
        .expect("Windows metadata and application icon");
}
