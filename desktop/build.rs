fn main() {
    #[cfg(windows)]
    windows_icon();
}

#[cfg(windows)]
fn windows_icon() {
    use image::codecs::ico::{IcoEncoder, IcoFrame};
    use std::{env, fs::File, path::PathBuf};
    let mut resources = winresource::WindowsResource::new();
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=Cargo.toml");
    // Stable, one-based resource IDs for IShellLink. ID 1 remains the signed app default.
    for (id, path) in [
        ("1", "../docs/brand/Litz.png"),
        ("2", "../app/src/main/res/drawable-nodpi/litz_flowers.png"),
        ("3", "../app/src/main/res/drawable-nodpi/litz_music.png"),
        ("4", "../app/src/main/res/drawable-nodpi/litz_stretch.png"),
    ] {
        println!("cargo:rerun-if-changed={path}");
        let icon = PathBuf::from(env::var_os("OUT_DIR").unwrap()).join(format!("litz-{id}.ico"));
        let logo = image::open(path).expect("Litz app icon master");
        let frames: Vec<_> = [16, 24, 32, 48, 64, 128, 256]
            .into_iter()
            .map(|edge| {
                let pixels = logo
                    .resize_exact(edge, edge, image::imageops::FilterType::Lanczos3)
                    .to_rgba8();
                IcoFrame::as_png(pixels.as_raw(), edge, edge, image::ExtendedColorType::Rgba8)
                    .unwrap()
            })
            .collect();
        IcoEncoder::new(File::create(&icon).unwrap())
            .encode_images(&frames)
            .unwrap();
        resources.set_icon_with_id(icon.to_str().expect("Windows icon path"), id);
    }
    resources
        .set("ProductName", "Litz")
        .set("FileDescription", "Litz Desktop Preview")
        .set("OriginalFilename", "Litz.exe")
        .set("InternalName", "Litz")
        .set("LegalCopyright", "Litz contributors")
        .compile()
        .expect("Windows metadata and application icon");
}
