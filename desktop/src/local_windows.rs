//! The installed host keeps the pairing state. Never forward user-supplied arguments.
use crate::pages::tools::host;
use std::{
    ffi::OsString,
    os::windows::{ffi::OsStringExt, process::CommandExt},
    path::PathBuf,
    process::Command,
    ptr::null,
};
use windows_sys::Win32::{
    Foundation::{CloseHandle, GetLastError, ERROR_ALREADY_EXISTS, HANDLE},
    System::Threading::{
        CreateMutexW, OpenProcess, QueryFullProcessImageNameW, CREATE_NO_WINDOW,
        PROCESS_QUERY_LIMITED_INFORMATION,
    },
    UI::WindowsAndMessaging::{
        FindWindowW, FlashWindowEx, GetWindowThreadProcessId, IsIconic, MessageBoxW,
        SetForegroundWindow, ShowWindowAsync, FLASHWINFO, FLASHW_TRAY, MB_ICONINFORMATION, MB_OK,
        SW_RESTORE,
    },
};

// Native move events and presentation share the UI thread. DX12 offers
// Mailbox without requiring tearing, so the compositor can take the newest
// frame instead of making the next window move wait behind old redraws.
pub(crate) fn graphics(renderer: eframe::Renderer) -> eframe::egui_wgpu::WgpuConfiguration {
    use eframe::egui_wgpu::{WgpuConfiguration, WgpuSetup};
    let mut config = WgpuConfiguration::default();
    if renderer != eframe::Renderer::Wgpu || wgpu::Backends::from_env().is_some() {
        return config;
    }
    let WgpuSetup::CreateNew(setup) = &mut config.wgpu_setup else {
        return config;
    };
    let mut dx12 = setup.instance_descriptor.clone();
    dx12.backends = wgpu::Backends::DX12;
    // Probe once at startup. Keep eframe's normal selection on older systems
    // and hosts where the only D3D12 adapter is software (WARP).
    let hardware = wgpu::Instance::new(&dx12)
        .enumerate_adapters(dx12.backends)
        .iter()
        .any(|adapter| {
            matches!(
                adapter.get_info().device_type,
                wgpu::DeviceType::DiscreteGpu | wgpu::DeviceType::IntegratedGpu
            )
        });
    if hardware {
        setup.instance_descriptor = dx12;
        config.present_mode = wgpu::PresentMode::Mailbox;
        config.desired_maximum_frame_latency = Some(1);
    }
    config
}

pub(crate) fn backend() -> Option<PathBuf> {
    host::restore_executable()
}
fn component(switch: &'static str) -> Option<Command> {
    let exe = backend()?;
    let mut cmd = Command::new(&exe);
    cmd.arg(switch)
        .current_dir(exe.parent()?)
        .creation_flags(CREATE_NO_WINDOW);
    Some(cmd)
}
pub(crate) fn has_enrollment() -> bool {
    backend().is_some_and(|p| p.with_file_name("enrollment.v1").is_file())
}
pub(crate) fn open_enrollment() -> bool {
    component("--enrollment").is_some_and(|mut cmd| cmd.spawn().is_ok())
}

fn accepts(args: &[OsString]) -> bool {
    args.len() == 1 && args[0] == "--start-rustdesk"
}
pub(crate) fn handle_command() {
    let args = std::env::args_os().skip(1).collect::<Vec<_>>();
    if args.iter().any(|a| a == "--start-rustdesk") {
        if !accepts(&args) {
            std::process::exit(64);
        }
        let code = backend()
            .and_then(|exe| host::run_restore(&exe))
            .filter(|c| (0..=4).contains(c))
            .unwrap_or(1);
        std::process::exit(code);
    }
}

pub(crate) struct Instance(HANDLE);
impl Instance {
    pub(crate) fn enter() -> Option<Self> {
        let name = "Local\\Litz.Desktop.Main.v1\0"
            .encode_utf16()
            .collect::<Vec<_>>();
        // SAFETY: NUL terminated local name. No ownership transfer or wait on the mutex.
        let (raw, err) = unsafe {
            let raw = CreateMutexW(null(), 0, name.as_ptr());
            (raw, GetLastError())
        };
        if raw.is_null() {
            return Some(Self(raw));
        }
        let own = Self(raw);
        if err == ERROR_ALREADY_EXISTS {
            for _ in 0..38 {
                if activate() {
                    return None;
                }
                std::thread::sleep(std::time::Duration::from_millis(105));
            }
            // Do not open another writer or silently discard a second launch.
            if !std::env::args_os().any(|s| s == "--litz-login") {
                unsafe {
                    MessageBoxW(
                        std::ptr::null_mut(),
                        windows_sys::w!("已有 Litz 正在打开。请从任务栏切回，或稍后再试。"),
                        windows_sys::w!("Litz"),
                        MB_OK | MB_ICONINFORMATION,
                    );
                }
            }
            return None;
        }
        Some(own)
    }
}
impl Drop for Instance {
    fn drop(&mut self) {
        if !self.0.is_null() {
            unsafe {
                CloseHandle(self.0);
            }
        }
    }
}
fn activate() -> bool {
    let Ok(expected) = std::env::current_exe() else {
        return false;
    };
    // SAFETY: only restore a top-level Litz window after checking its executable.
    unsafe {
        let hwnd = FindWindowW(null(), windows_sys::w!("Litz"));
        if hwnd.is_null() {
            return false;
        }
        let mut pid = 0;
        GetWindowThreadProcessId(hwnd, &mut pid);
        let handle = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
        if handle.is_null() {
            return false;
        }
        let mut path = [0u16; 1024];
        let mut size = path.len() as u32;
        let ok = QueryFullProcessImageNameW(handle, 0, path.as_mut_ptr(), &mut size);
        CloseHandle(handle);
        if ok == 0
            || size as usize > path.len()
            || !OsString::from_wide(&path[..size as usize])
                .eq_ignore_ascii_case(expected.as_os_str())
        {
            return false;
        }
        if IsIconic(hwnd) != 0 {
            ShowWindowAsync(hwnd, SW_RESTORE);
        }
        if SetForegroundWindow(hwnd) == 0 {
            // Windows can reserve the foreground for the current application.
            // Notify through the taskbar without stealing keyboard focus.
            let blink = FLASHWINFO {
                cbSize: std::mem::size_of::<FLASHWINFO>() as u32,
                hwnd,
                dwFlags: FLASHW_TRAY,
                uCount: 3,
                dwTimeout: 0,
            };
            FlashWindowEx(&blink);
        }
        true
    }
}
#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_a_single_explicit_request_can_start_the_service() {
        assert!(accepts(&["--start-rustdesk".into()]));
        assert!(!accepts(&[]));
        assert!(!accepts(&["--smoke".into(), "--start-rustdesk".into()]));
        assert!(!accepts(&["--litz-login".into()]));
        assert!(!accepts(&["--start-rustdesk".into(), "other".into()]));
    }
}
