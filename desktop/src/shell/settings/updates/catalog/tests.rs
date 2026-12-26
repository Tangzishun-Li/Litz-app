use super::*;
use std::io::Write;

const RAW: &[u8] = include_bytes!(concat!(
    env!("CARGO_MANIFEST_DIR"),
    "/../app/src/androidTest/assets/release-v1.json"
));
const CURRENT: &str = "5.3.13-preview.1";

fn asset(name: &str, bytes: &[u8]) -> Asset {
    Asset {
        name: name.to_owned(),
        state: "uploaded".into(),
        size: bytes.len() as u64,
        digest: Some(format!("sha256:{:x}", Sha256::digest(bytes))),
        browser_download_url: format!("https://github.com/{REPO}/releases/download/v5.3.14/{name}"),
    }
}

fn fixture(raw: &[u8]) -> Release {
    Release {
        tag_name: "v5.3.14".into(),
        draft: false,
        prerelease: false,
        assets: vec![
            asset(INDEX, raw),
            asset("Litz-5.3.14.apk", b"fixture-android"),
            asset(
                "Litz-Desktop-5.3.14-preview.1-Windows-x64.zip",
                b"fixture-windows",
            ),
            asset(
                "Litz-Desktop-5.3.14-preview.1-macOS-arm64.zip",
                b"fixture-macos",
            ),
        ],
    }
}

fn select(target: Target, current: &str, opt_in: bool) -> Result<Offer> {
    choose(&[fixture(RAW)], target, current, opt_in, |asset| {
        assert_eq!(asset.name, INDEX);
        Ok(RAW.to_vec())
    })
}

#[test]
fn stable_android_never_promotes_its_bundled_desktop_previews() {
    for target in [Target::Windows, Target::Mac] {
        assert_eq!(select(target, CURRENT, false).unwrap_err(), NO_STABLE);
        let item = select(target, CURRENT, true).unwrap();
        assert_eq!(item.version, "5.3.14-preview.1");
        assert!(item.url.ends_with(&item.name));
        assert!(item.url.contains("/v5.3.14/Litz-Desktop-"));
        assert!(item.name.ends_with(match target {
            Target::Windows => "Windows-x64.zip",
            Target::Mac => "macOS-arm64.zip",
        }));
        for version in [
            "5.3.14-preview.1",
            "5.3.14-preview.2",
            "5.3.14",
            "5.3.15-preview.1",
            "unknown",
        ] {
            assert!(select(target, version, true).is_err());
        }
    }
    assert!(preview("5.3.10-preview.1") > preview("5.3.9-preview.9"));
    assert!(preview("5.3.10-preview.10") > preview("5.3.10-preview.9"));
    for bad in ["5.3.14-preview.01", "5.3.14-preview.0", "5.3.14-preview.1/"] {
        assert!(preview(bad).is_none());
    }
}

#[test]
fn desktop_identity_is_independent_of_android_tag_and_list_order() {
    let (win, mac) = (Target::Windows, Target::Mac);
    for (changed, unchanged) in [(win, mac), (mac, win)] {
        let mut doc: Manifest = serde_json::from_slice(RAW).unwrap();
        doc.tag = "v5.3.14-preview.1".into();
        let apk = &mut doc.packages[0];
        apk.name = "Litz-5.3.14-preview.1.apk".into();
        apk.version = "5.3.14-preview.1".into();
        apk.version_code = 53;
        apk.channel = "preview".into();
        let package = doc
            .packages
            .iter_mut()
            .find(|p| p.platform == changed.platform())
            .unwrap();
        package.sha256 = hex::encode(Sha256::digest(vec![0u8; package.size as usize]));
        let raw = serde_json::to_vec(&doc).unwrap();
        let mut other = fixture(&raw);
        other.tag_name = doc.tag;
        other.prerelease = true;
        for (item, package) in other.assets[1..].iter_mut().zip(&doc.packages) {
            item.name.clone_from(&package.name);
            item.digest = Some(format!("sha256:{}", package.sha256));
        }
        for item in &mut other.assets {
            item.browser_download_url = format!(
                "https://github.com/{REPO}/releases/download/{}/{}",
                other.tag_name, item.name
            );
        }
        assert!(other.validate(&raw, changed).unwrap().is_some());
        let mut rows = [fixture(RAW), other];
        for _ in 0..2 {
            let check = |target| {
                choose(&rows, target, CURRENT, true, |index| {
                    if index.browser_download_url.contains("/v5.3.14-preview.1/") {
                        Ok(raw.clone())
                    } else {
                        Ok(RAW.to_vec())
                    }
                })
            };
            assert_eq!(check(changed).unwrap_err(), CONFLICT);
            let same = check(unchanged).unwrap();
            assert_eq!(same.version, "5.3.14-preview.1");
            assert!(same.url.contains("/v5.3.14/"));
            rows.reverse();
        }
    }
}

#[test]
fn no_guessing_for_an_old_release_draft_ambiguous_tag_or_wrong_machine() {
    let win = Target::Windows;
    let mut row = fixture(RAW);
    row.assets.remove(0);
    let check = |rows: &[Release]| {
        choose(rows, win, CURRENT, true, |_| {
            panic!("legacy release must not trigger a fetch")
        })
    };
    assert_eq!(check(&[row]).unwrap_err(), NO_INDEX);
    let mut draft = fixture(RAW);
    draft.draft = true;
    assert_eq!(check(&[draft]).unwrap_err(), NO_INDEX);
    assert_eq!(check(&[fixture(RAW), fixture(RAW)]).unwrap_err(), INVALID);
    assert!(Target::detect("macos", "aarch64", Some(14)).is_ok());
    assert!(Target::detect("macos", "aarch64", Some(13)).is_err());
    assert!(Target::detect("macos", "aarch64", None).is_err());
    assert!(Target::detect("macos", "x86_64", Some(15)).is_err());
    assert!(Target::detect("windows", "aarch64", None).is_err());
    assert_eq!(Target::detect("windows", "x86_64", None), Ok(win));
}

#[test]
fn unknown_fields_arch_channel_and_independent_digests_fail_closed() {
    let row = fixture(RAW);
    assert!(row.validate(&RAW[1..], Target::Mac).is_err());
    for (from, to) in [
        ("\"schema\":1", "\"schema\":2"),
        ("\"schema\":1", "\"schema\":1,\"all\":true"),
        ("\"schema\":1", "\"schema\":1,\"schema\":1"),
        ("\"preview\"", "\"stable\""),
        ("\"arm64\"", "\"x64\""),
        ("\"minOs\":14", "\"minOs\":12"),
        ("\"requiredServices\":[]", "\"requiredServices\":[\"all\"]"),
        ("desktop-grants-v2", "unknown"),
        ("\"size\":15", "\"size\":14"),
    ] {
        let raw = std::str::from_utf8(RAW).unwrap().replace(from, to);
        assert_ne!(raw.as_bytes(), RAW);
        assert!(fixture(raw.as_bytes())
            .validate(raw.as_bytes(), Target::Mac)
            .is_err());
    }
    for i in 0..4 {
        let mut row = fixture(RAW);
        row.assets[i].browser_download_url = "https://github.com@invalid.example/a".into();
        assert!(row.validate(RAW, Target::Windows).is_err());
        let mut row = fixture(RAW);
        row.assets[i].digest = Some(format!("sha256:{}", "0".repeat(64)));
        assert!(row.validate(RAW, Target::Windows).is_err());
    }
    for bad in [
        "https://github.com/other",
        "http://objects.githubusercontent.com/file",
        "https://release-assets.githubusercontent.com.invalid.example/",
        "https://user@objects.githubusercontent.com/file",
        "https://objects.githubusercontent.com:1234/file",
        "file:///fake.zip",
    ] {
        assert!(!cdn(&reqwest::Url::parse(bad).unwrap()));
    }
    let good = "https://release-assets.githubusercontent.com/f?temporary=yes";
    assert!(cdn(&reqwest::Url::parse(good).unwrap()));
}

#[test]
fn mac_zip_requires_the_arm64_desktop_bundle() {
    let temp = tempfile::tempdir().unwrap();
    let path = temp.path().join("fixture.zip");
    let mut item = select(Target::Mac, CURRENT, true).unwrap();
    for app in ["Litz Desktop", "Litz"] {
        let mut zip = zip::ZipWriter::new(File::create(&path).unwrap());
        let name = format!("Litz Desktop/{app}.app/Contents/MacOS/Litz");
        let options = zip::write::SimpleFileOptions::default();
        zip.start_file(name, options).unwrap();
        zip.write_all(b"\xcf\xfa\xed\xfe\x0c\x00\x00\x01").unwrap();
        drop(zip.finish().unwrap());
        let bytes = std::fs::read(&path).unwrap();
        item.size = bytes.len() as u64;
        item.sha256 = hex::encode(Sha256::digest(bytes));
        assert_eq!(item.verify(&path).is_ok(), app == "Litz Desktop");
    }
}

#[test]
fn checked_zip_never_relies_on_the_file_name_or_digest_alone() {
    let temp = tempfile::tempdir().unwrap();
    let path = temp.path().join("fixture.zip");
    let mut header = vec![0u8; 64];
    header[..2].copy_from_slice(b"MZ");
    header[60..64].copy_from_slice(&64u32.to_le_bytes());
    header.extend_from_slice(b"PE\0\0\x64\x86");
    assert!(Target::Windows.accepts(&header));
    assert!(!Target::Mac.accepts(&header));
    assert!(Target::Mac.accepts(b"\xcf\xfa\xed\xfe\x0c\x00\x00\x01"));
    let mut item = select(Target::Windows, CURRENT, true).unwrap();
    for machine in [0x64, 0x00] {
        header[68] = machine;
        let mut zip = zip::ZipWriter::new(File::create(&path).unwrap());
        let options = zip::write::SimpleFileOptions::default();
        zip.start_file("Litz Desktop/Litz.exe", options).unwrap();
        zip.write_all(&header).unwrap();
        drop(zip.finish().unwrap());
        let mut bytes = std::fs::read(&path).unwrap();
        item.size = bytes.len() as u64;
        item.sha256 = hex::encode(Sha256::digest(&bytes));
        assert_eq!(item.verify(&path).is_ok(), machine == 0x64);
        bytes[1] ^= 1;
        std::fs::write(&path, &bytes).unwrap();
        assert_eq!(item.verify(&path), Err(CORRUPT));
        std::fs::write(&path, &bytes[1..]).unwrap();
        assert_eq!(item.verify(&path), Err(CORRUPT));
    }
}
