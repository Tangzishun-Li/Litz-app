use super::Result;

const SUFFIX: &str = "\" --litz-login";

pub(super) fn entry(exe: &str) -> Result<String> {
    let exe = exe.strip_prefix(r"\\?\").unwrap_or(exe);
    let command = format!("\"{exe}{SUFFIX}");
    if !exe.to_ascii_lowercase().ends_with(".exe")
        || !exe.as_bytes().get(1..3).is_some_and(|s| s == b":\\")
        || exe.contains('"')
        || exe.chars().any(char::is_control)
        || command.encode_utf16().count() >= 260
    {
        return Err("请把程序放在较短的本地路径下再开启登录启动。");
    }
    Ok(command)
}

pub(super) fn ours(command: &str) -> bool {
    command
        .strip_prefix('"')
        .and_then(|s| s.strip_suffix(SUFFIX))
        .and_then(|path| entry(path).ok())
        .as_deref()
        == Some(command)
}

#[cfg(all(windows, not(test)))]
pub(super) use registry::{read, write};

#[cfg(all(windows, not(test)))]
mod registry {
    use super::Result;
    use std::{
        ffi::c_void,
        ptr::{null, null_mut},
    };

    const RUN: &str = r"Software\Microsoft\Windows\CurrentVersion\Run";
    const NAME: &str = "LitzDesktop";
    const HKCU: isize = -2147483647;
    const REG_SZ: u32 = 1;
    const RRF_RT_REG_SZ: u32 = 2;
    const KEY_SET_VALUE: u32 = 2;
    const MISSING: i32 = 2;
    const ACCESS: &str = "无法访问 Litz 登录项，请检查 Windows 权限。";

    #[link(name = "advapi32")]
    extern "system" {
        fn RegGetValueW(
            key: isize,
            path: *const u16,
            name: *const u16,
            flags: u32,
            kind: *mut u32,
            out: *mut c_void,
            bytes: *mut u32,
        ) -> i32;
        fn RegCreateKeyExW(
            key: isize,
            path: *const u16,
            reserved: u32,
            class: *mut u16,
            options: u32,
            access: u32,
            security: *const c_void,
            handle: *mut isize,
            disposition: *mut u32,
        ) -> i32;
        fn RegSetValueExW(
            key: isize,
            name: *const u16,
            reserved: u32,
            kind: u32,
            data: *const u8,
            bytes: u32,
        ) -> i32;
        fn RegDeleteValueW(key: isize, name: *const u16) -> i32;
        fn RegCloseKey(key: isize) -> i32;
    }
    fn wide(value: &str) -> Vec<u16> {
        value.encode_utf16().chain(Some(0)).collect()
    }

    pub(crate) fn read() -> Result<Option<String>> {
        let mut data = [0u16; 261];
        let mut size = std::mem::size_of_val(&data) as u32;
        // SAFETY: terminated strings live through the call, size is in bytes and
        // the fixed buffer cannot be overrun even if the value changes size.
        let rc = unsafe {
            RegGetValueW(
                HKCU,
                wide(RUN).as_ptr(),
                wide(NAME).as_ptr(),
                RRF_RT_REG_SZ,
                null_mut(),
                data.as_mut_ptr().cast(),
                &mut size,
            )
        };
        match rc {
            MISSING => Ok(None),
            0 if size >= 2 && size % 2 == 0 && size as usize <= data.len() * 2 => {
                String::from_utf16(&data[..size as usize / 2 - 1])
                    .map(Some)
                    .map_err(|_| ACCESS)
            }
            _ => Err(ACCESS),
        }
    }

    pub(crate) fn write(value: Option<&str>) -> Result<()> {
        let mut key = 0;
        // SAFETY: HKCU is the predefined sign-extended Win32 handle. We request
        // value access only, use a single product-specific name, and close on
        // both success and failure. No shell ever interprets the path.
        unsafe {
            if RegCreateKeyExW(
                HKCU,
                wide(RUN).as_ptr(),
                0,
                null_mut(),
                0,
                KEY_SET_VALUE,
                null(),
                &mut key,
                null_mut(),
            ) != 0
            {
                return Err(ACCESS);
            }
            let rc = if let Some(cmd) = value {
                let buf = wide(cmd);
                RegSetValueExW(
                    key,
                    wide(NAME).as_ptr(),
                    0,
                    REG_SZ,
                    buf.as_ptr().cast(),
                    buf.len() as u32 * 2,
                )
            } else {
                RegDeleteValueW(key, wide(NAME).as_ptr())
            };
            RegCloseKey(key);
            if rc == 0 {
                Ok(())
            } else {
                Err(ACCESS)
            }
        }
    }
}
