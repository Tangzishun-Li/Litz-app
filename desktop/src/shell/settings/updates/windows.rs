//! Read-only evidence. Never run the helper or infer a running version from a file name.
use crate::pages::tools::host;
use std::{ffi::c_void, os::windows::ffi::OsStrExt, path::Path};

#[link(name = "version")]
extern "system" {
    fn GetFileVersionInfoSizeW(file: *const u16, handle: *mut u32) -> u32;
    fn GetFileVersionInfoW(file: *const u16, handle: u32, len: u32, data: *mut c_void) -> i32;
    fn VerQueryValueW(
        data: *const c_void,
        key: *const u16,
        value: *mut *mut c_void,
        len: *mut u32,
    ) -> i32;
}

fn file_version(path: &Path) -> Option<String> {
    let path: Vec<u16> = path.as_os_str().encode_wide().chain([0]).collect();
    // SAFETY: nul-terminated path and root selector. Query only the fixed version
    // resource and bound its reported extent to the live, aligned backing buffer.
    unsafe {
        let mut ignored = 0;
        let size = GetFileVersionInfoSizeW(path.as_ptr(), &mut ignored);
        if !(52..=1_048_576).contains(&size) {
            return None;
        }
        let mut data = vec![0u32; (size as usize).div_ceil(4)];
        let buf = data.as_mut_ptr().cast();
        if GetFileVersionInfoW(path.as_ptr(), 0, size, buf) == 0 {
            return None;
        }
        let mut ptr = std::ptr::null_mut();
        let mut len = 0;
        if VerQueryValueW(buf, windows_sys::w!("\\"), &mut ptr, &mut len) == 0 || len < 52 {
            return None;
        }
        let bytes = (ptr as usize).checked_sub(buf as usize)?;
        if bytes % 4 != 0 || bytes.checked_add(len as usize)? > size as usize {
            return None;
        }
        version_words(&data[bytes / 4..])
    }
}

fn version_words(words: &[u32]) -> Option<String> {
    let &[0xfeef04bd, _, ms, ls, ..] = words else {
        return None;
    };
    if ms == 0 && ls == 0 {
        return None;
    }
    Some(format!(
        "{}.{}.{}.{}",
        ms >> 16,
        ms & 65535,
        ls >> 16,
        ls & 65535
    ))
}

fn installed(path: &Path) -> String {
    let v = file_version(path).unwrap_or_else(|| "未知".into());
    format!("安装文件已找到 · 文件版本 {v}")
}

pub(super) struct Local {
    pub main: String,
    pub receiver: String,
    pub listening: &'static str,
}

impl Local {
    pub(super) fn read() -> Self {
        let main = std::env::current_exe()
            .ok()
            .filter(|p| p.is_file())
            .map(|p| installed(&p))
            .unwrap_or_else(|| "安装文件状态未知".into());
        let (receiver, ready) = match host::probe_installation() {
            Ok(Some(path)) => (installed(&path), host::listening(&path)),
            Ok(None) => ("标准位置未安装".into(), None),
            Err(()) => ("安装状态未知".into(), None),
        };
        Self {
            main,
            receiver,
            listening: match ready {
                Some(true) => "运行中，已确认监听 · 运行版本未知",
                Some(false) => "未监听 · 进程状态与运行版本未知",
                None => "运行状态与版本未知",
            },
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn no_version_without_valid_fixed_info() {
        assert_eq!(version_words(&[]), None);
        assert_eq!(version_words(&[1, 0, 1, 2]), None);
        assert_eq!(version_words(&[0xfeef04bd, 0, 0, 0]), None);
        let words = [0xfeef04bd, 0x10000, 0x50003, 0xe0001];
        assert_eq!(version_words(&words).as_deref(), Some("5.3.14.1"));
    }
}
