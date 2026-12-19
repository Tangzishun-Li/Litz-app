use super::Result;
const HEAD: &str = r#"<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>Label</key><string>site.litzs.desktop.login</string>
<key>RunAtLoad</key><true/>
<key>ProgramArguments</key><array><string>"#;
const TAIL: &str = "</string><string>--litz-login</string></array>\n</dict></plist>\n";

pub(super) fn entry(exe: &str) -> Result<String> {
    if !exe.starts_with('/')
        || exe.chars().any(char::is_control)
        || exe.contains("/AppTranslocation/")
    {
        return Err("请先将 Litz 移到应用程序文件夹，重新打开再设置。");
    }
    let path = exe
        .replace('&', "&amp;")
        .replace('<', "&lt;")
        .replace('>', "&gt;");
    Ok(format!("{HEAD}{path}{TAIL}"))
}

pub(super) fn ours(text: &str) -> bool {
    text.strip_prefix(HEAD)
        .and_then(|s| s.strip_suffix(TAIL))
        .is_some_and(|s| s.starts_with('/') && !s.contains(['<', '>']))
}

#[cfg(all(target_os = "macos", not(test)))]
pub(super) use files::{read, write};

#[cfg(all(target_os = "macos", not(test)))]
mod files {
    use super::Result;
    use std::{
        env, fs,
        io::{ErrorKind, Write},
        os::unix::fs::OpenOptionsExt,
        path::PathBuf,
    };
    const ERROR: &str = "无法读写 Litz 登录项，请检查「系统设置 → 通用 → 登录项」。";
    fn path() -> Result<PathBuf> {
        let root = PathBuf::from(env::var_os("HOME").ok_or(ERROR)?);
        if !root.is_absolute() {
            return Err(ERROR);
        }
        Ok(root.join("Library/LaunchAgents/site.litzs.desktop.login.plist"))
    }
    pub(crate) fn read() -> Result<Option<String>> {
        let path = path()?;
        match fs::symlink_metadata(&path) {
            Err(e) if e.kind() == ErrorKind::NotFound => Ok(None),
            Ok(m) if m.is_file() && m.len() <= 16384 => {
                fs::read_to_string(path).map(Some).map_err(|_| ERROR)
            }
            _ => Err(ERROR),
        }
    }
    pub(crate) fn write(value: Option<&str>) -> Result<()> {
        let path = path()?;
        let Some(text) = value else {
            return fs::remove_file(path).map_err(|_| ERROR);
        };
        fs::create_dir_all(path.parent().ok_or(ERROR)?).map_err(|_| ERROR)?;
        let temp = path.with_extension(format!("{}.temp", std::process::id()));
        let mut file = fs::OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&temp)
            .map_err(|_| ERROR)?;
        if file
            .write_all(text.as_bytes())
            .and_then(|_| file.sync_all())
            .and_then(|_| fs::rename(&temp, &path))
            .is_err()
        {
            let _ = fs::remove_file(&temp);
            return Err(ERROR);
        }
        Ok(())
    }
}
