//! Only touch existing personal Litz shortcuts for this exact executable.
//! Shell work runs on its own STA, in order, so an older click cannot win.
use super::Choice;
use std::{
    ffi::OsString,
    os::windows::{ffi::OsStringExt, fs::MetadataExt},
    path::{Path, PathBuf},
    sync::mpsc,
};
use windows::{
    core::{Interface, Result, GUID, HSTRING},
    Win32::{System::Com::*, UI::Shell::*},
};

#[derive(Default)]
pub(crate) struct Links {
    queue: Option<mpsc::Sender<Choice>>,
    replies: Option<mpsc::Receiver<bool>>,
    pending: usize,
}
impl Links {
    pub(crate) fn request(&mut self, choice: Choice, ctx: egui::Context) {
        if self.queue.is_none() {
            let (tx, rx) = mpsc::channel::<Choice>();
            let (done, events) = mpsc::channel();
            self.replies = Some(events);
            self.queue = Some(tx);
            let _worker = std::thread::Builder::new()
                .name("Litz icons".into())
                .spawn(move || {
                    for icon in rx {
                        let ok = update(icon).is_ok();
                        if done.send(ok).is_err() {
                            break;
                        }
                        ctx.request_repaint();
                    }
                });
        }
        self.pending += 1;
        if self.queue.as_ref().unwrap().send(choice).is_err() {
            self.queue = None;
        }
    }

    pub(crate) fn failed(&mut self) -> bool {
        while self.pending > 0 {
            match self.replies.as_ref().unwrap().try_recv() {
                Ok(ok) => {
                    self.pending -= 1;
                    if self.pending == 0 {
                        return !ok;
                    }
                }
                Err(mpsc::TryRecvError::Empty) => break,
                Err(mpsc::TryRecvError::Disconnected) => {
                    self.pending = 0;
                    self.queue = None;
                    return true;
                }
            }
        }
        false
    }
}

fn directory(folder: &GUID) -> Result<PathBuf> {
    // SAFETY: Windows allocates the path. Copy before freeing it once.
    unsafe {
        let ptr = SHGetKnownFolderPath(folder, KF_FLAG_DONT_VERIFY, None)?;
        let path = OsString::from_wide(ptr.as_wide());
        CoTaskMemFree(Some(ptr.0.cast()));
        Ok(path.into())
    }
}

fn resource(icon: Choice) -> i32 {
    // Index zero is the default group. -1 doubles as a count-only request in
    // ExtractIconExW. Use negative RT_GROUP_ICON IDs only for alternatives.
    match icon {
        Choice::Paws => 0,
        Choice::Flowers => -2,
        Choice::Music => -3,
        Choice::Stretch => -4,
    }
}

fn update(icon: Choice) -> Result<()> {
    let exe = std::env::current_exe()?;
    // SAFETY: This worker owns the COM initialization, and all interface
    // pointers below go out of scope before CoUninitialize.
    unsafe {
        CoInitializeEx(None, COINIT_APARTMENTTHREADED).ok()?;
    }
    let result = (|| {
        let mut outcome = Ok(());
        for folder in [FOLDERID_Desktop, FOLDERID_Programs] {
            let dir = directory(&folder)?;
            for name in ["Litz.lnk", "Litz Desktop.lnk", r"Litz\Litz.lnk"] {
                let path = dir.join(name);
                if let Err(err) = set_existing(&path, &exe, icon) {
                    outcome = Err(err);
                }
            }
        }
        outcome
    })();
    unsafe {
        CoUninitialize();
    }
    result
}

fn set_existing(path: &Path, exe: &Path, icon: Choice) -> Result<()> {
    if !path.try_exists()? {
        return Ok(());
    }
    let meta = std::fs::symlink_metadata(path)?;
    if !meta.is_file() || meta.file_attributes() & 0x400 != 0 {
        return Ok(());
    }
    let name = HSTRING::from(path.as_os_str());
    let target = HSTRING::from(exe.as_os_str());
    // SAFETY: called on an initialized STA; the buffers and HSTRINGs remain
    // alive through the calls. Never resolve, execute, or replace a target.
    unsafe {
        let link: IShellLinkW = CoCreateInstance(&ShellLink, None, CLSCTX_INPROC_SERVER)?;
        let file: IPersistFile = link.cast()?;
        file.Load(&name, STGM_READ)?;
        let mut raw = vec![0u16; 32768];
        link.GetPath(&mut raw, std::ptr::null_mut(), SLGP_RAWPATH.0 as u32)?;
        let end = raw.iter().position(|x| *x == 0).unwrap_or(raw.len());
        let existing = OsString::from_wide(&raw[..end]);
        if !existing.eq_ignore_ascii_case(exe.as_os_str()) {
            return Ok(());
        }
        link.SetIconLocation(&target, resource(icon))?;
        file.Save(&name, true)?;
        SHChangeNotify(
            SHCNE_UPDATEITEM,
            SHCNF_PATHW,
            Some(name.as_ptr().cast()),
            None,
        );
    }
    Ok(())
}

#[test]
fn icon_changes_only_for_a_shortcut_targeting_this_executable() {
    let tmp = tempfile::tempdir().unwrap();
    let path = tmp.path().join("Litz.lnk");
    let exe = std::env::current_exe().unwrap();
    let name = HSTRING::from(path.as_os_str());
    let target = HSTRING::from(exe.as_os_str());
    // Only synthetic links inside the disposable test directory.
    unsafe {
        CoInitializeEx(None, COINIT_APARTMENTTHREADED).ok().unwrap();
        {
            let link: IShellLinkW =
                CoCreateInstance(&ShellLink, None, CLSCTX_INPROC_SERVER).unwrap();
            link.SetPath(&target).unwrap();
            link.SetArguments(windows::core::w!("--smoke")).unwrap();
            let file: IPersistFile = link.cast().unwrap();
            file.Save(&name, true).unwrap();
        }
        let before = std::fs::read(&path).unwrap();
        set_existing(&path, &tmp.path().join("Other.exe"), Choice::Flowers).unwrap();
        assert_eq!(std::fs::read(&path).unwrap(), before);
        for icon in [
            Choice::Flowers,
            Choice::Music,
            Choice::Stretch,
            Choice::Paws,
        ] {
            set_existing(&path, &exe, icon).unwrap();
            let link: IShellLinkW =
                CoCreateInstance(&ShellLink, None, CLSCTX_INPROC_SERVER).unwrap();
            let file: IPersistFile = link.cast().unwrap();
            file.Load(&name, STGM_READ).unwrap();
            let mut buf = [0u16; 1024];
            let mut index = 0;
            link.GetIconLocation(&mut buf, &mut index).unwrap();
            assert_eq!(index, resource(icon));
            let mut large = std::ptr::null_mut();
            let mut small = std::ptr::null_mut();
            let count = windows_sys::Win32::UI::Shell::ExtractIconExW(
                buf.as_ptr(),
                index,
                &mut large,
                &mut small,
                1,
            );
            for handle in [large, small] {
                assert!(!handle.is_null(), "missing shortcut icon {index}");
                windows_sys::Win32::UI::WindowsAndMessaging::DestroyIcon(handle);
            }
            assert!(count > 0);
            link.GetArguments(&mut buf).unwrap();
            assert_eq!(String::from_utf16_lossy(&buf[..7]), "--smoke");
        }
        CoUninitialize();
    }
}
