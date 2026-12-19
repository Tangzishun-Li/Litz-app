//! A per-user login item. A preference or imported backup must never start it.
#[cfg(any(target_os = "macos", test))]
mod mac;
#[cfg(any(windows, test))]
mod windows;

#[derive(Debug, Copy, Clone, PartialEq, Eq)]
pub enum Login {
    Off,
    Registered,
    Moved,
}

type Result<T> = std::result::Result<T, &'static str>;

/// Compare against the OS entry, including the executable location. Never take
/// ownership of a different application that happens to use the same label.
fn inspect(found: Option<&str>, expected: &str, ours: impl Fn(&str) -> bool) -> Result<Login> {
    match found {
        None => Ok(Login::Off),
        Some(s) if s == expected => Ok(Login::Registered),
        Some(s) if ours(s) => Ok(Login::Moved),
        Some(_) => Err("同名登录项内容不明，已保留。请检查系统的登录项设置。"),
    }
}

// Only reached on opening the relevant settings tab or deliberately changing it.
#[cfg(all(not(test), any(windows, target_os = "macos")))]
pub fn login(change: Option<bool>) -> Result<Login> {
    #[cfg(target_os = "macos")]
    use self::mac as os;
    #[cfg(windows)]
    use self::windows as os;
    let exe = std::env::current_exe().map_err(|_| "无法定位 Litz，请移到固定位置再试。")?;
    let exe = exe.to_str().ok_or("当前程序路径无法用于登录项。")?;
    let entry = os::entry(exe)?;
    let read = || inspect(os::read()?.as_deref(), &entry, os::ours);
    let state = read()?;
    if let Some(enable) = change {
        if enable && state != Login::Registered {
            os::write(Some(&entry))?;
        } else if !enable && state != Login::Off {
            os::write(None)?;
        }
        let now = read()?;
        if now
            != if enable {
                Login::Registered
            } else {
                Login::Off
            }
        {
            return Err("未能确认登录项的变化，请重新读取。");
        }
        return Ok(now);
    }
    Ok(state)
}

#[cfg(any(test, not(any(windows, target_os = "macos"))))]
pub fn login(_: Option<bool>) -> Result<Login> {
    Err("当前环境不修改系统登录项。")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn windows_paths_are_quoted_and_not_shell_commands() {
        let entry = windows::entry(r"C:\合成 目录 & 测试\Litz.exe").unwrap();
        assert_eq!(entry, r#""C:\合成 目录 & 测试\Litz.exe" --litz-login"#);
        assert!(windows::entry("bad\".exe").is_err());
        assert!(windows::entry(&"a".repeat(260)).is_err());
        assert_eq!(inspect(None, &entry, windows::ours), Ok(Login::Off));
        assert_eq!(
            inspect(Some(&entry), &entry, windows::ours),
            Ok(Login::Registered)
        );
        let moved = windows::entry(r"D:\New\Litz.exe").unwrap();
        assert_eq!(
            inspect(Some(&entry), &moved, windows::ours),
            Ok(Login::Moved)
        );
        assert!(inspect(Some("unknown"), &entry, windows::ours).is_err());
    }

    #[test]
    fn mac_item_has_one_executable_no_shell_or_keep_alive() {
        let item = mac::entry("/Applications/测 & <试>.app/Contents/MacOS/Litz").unwrap();
        assert!(item.contains("测 &amp; &lt;试&gt;.app"));
        assert!(item.contains("<key>RunAtLoad</key><true/>"));
        assert!(!item.contains("KeepAlive"));
        assert!(mac::ours(&item));
        assert!(!mac::ours(&(item + "<key>Other</key>")));
        assert!(mac::entry("relative").is_err());
        assert!(mac::entry("/bad\npath").is_err());
        assert!(login(Some(true)).is_err()); // compiled-out OS backends in tests
    }
}
