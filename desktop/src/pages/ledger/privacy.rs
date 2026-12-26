//! Windows-only presentation lock. Verification belongs to the OS. No PIN or
//! biometric data is read, persisted, or included in a portable backup.
use super::{vault, Ledger, Result, Store};
use egui::{Context, Ui};
use std::sync::mpsc::{self, Receiver, TryRecvError};
use std::time::{Duration, Instant};
use windows::{
    core::{factory, HSTRING},
    Foundation::IAsyncOperation,
    Security::Credentials::UI::{UserConsentVerificationResult as Verdict, UserConsentVerifier},
    Win32::{
        Foundation::HWND,
        System::WinRT::{
            IUserConsentVerifierInterop, RoInitialize, RoUninitialize, RO_INIT_MULTITHREADED,
        },
    },
};
use windows_sys::Win32::UI::WindowsAndMessaging::{GetForegroundWindow, GetWindowThreadProcessId};

const UNAVAILABLE: &str =
    "当前无法使用 Windows Hello。请检查 Windows 11 的登录选项和设备策略，再重试。";
const NOT_ACTIVE: &str = "请先将 Litz 切到前台再验证。";
const AWAY: Duration = Duration::from_secs(60);

#[derive(Clone, Copy)]
enum Request {
    Unlock,
    Enable,
    Disable,
}
impl Request {
    fn prompt(self) -> &'static str {
        match self {
            Self::Unlock => "打开 Litz 蜜蜂记账",
            Self::Enable => "为 Litz 蜜蜂记账开启记账锁",
            Self::Disable => "关闭 Litz 蜜蜂记账的记账锁",
        }
    }
}

#[derive(Default)]
pub(super) struct Gate {
    required: bool,
    opened: bool,
    pending: Option<(Request, Receiver<Result<()>>)>,
    away_since: Option<Instant>,
    message: Option<&'static str>,
    quick: bool,
}

fn own_foreground() -> Result<usize> {
    let mut pid = 0;
    // SAFETY: only query the foreground window owner, with a writable PID slot.
    let handle = unsafe {
        let window = GetForegroundWindow();
        if window.is_null() || GetWindowThreadProcessId(window, &mut pid) == 0 {
            return Err(NOT_ACTIVE);
        }
        window as usize
    };
    if pid != std::process::id() {
        return Err(NOT_ACTIVE);
    }
    Ok(handle)
}

struct Apartment;
impl Drop for Apartment {
    fn drop(&mut self) {
        // SAFETY: this guard is constructed only on a freshly initialized worker.
        unsafe { RoUninitialize() }
    }
}

fn verify(window: usize, request: Request) -> Result<()> {
    // SAFETY: this is a dedicated worker. It never changes the UI apartment.
    unsafe { RoInitialize(RO_INIT_MULTITHREADED) }.map_err(|_| UNAVAILABLE)?;
    let _apartment = Apartment;
    let interop =
        factory::<UserConsentVerifier, IUserConsentVerifierInterop>().map_err(|_| UNAVAILABLE)?;
    if own_foreground()? != window {
        return Err(NOT_ACTIVE);
    }
    // SAFETY: the handle was just revalidated as the foreground window of this
    // process. The WinRT binding supplies the IID for the requested operation.
    let op: IAsyncOperation<Verdict> = unsafe {
        interop.RequestVerificationForWindowAsync(
            HWND(window as *mut std::ffi::c_void),
            &HSTRING::from(request.prompt()),
        )
    }
    .map_err(|_| UNAVAILABLE)?;
    match op.get().map_err(|_| UNAVAILABLE)? {
        Verdict::Verified => Ok(()),
        Verdict::Canceled => Err("已取消验证，记账锁设置未变。"),
        Verdict::DeviceBusy => Err("Windows Hello 正在使用中，请稍后重试。"),
        Verdict::RetriesExhausted => Err("验证未通过，请稍后重试。"),
        _ => Err(UNAVAILABLE),
    }
}

impl Gate {
    pub(super) fn blocked(&self) -> bool {
        self.pending.is_some() || self.required && !self.opened
    }
    pub(super) fn queue_entry(&mut self) {
        self.quick = true;
    }
    fn start(&mut self, ctx: &Context, action: Request) {
        if self.pending.is_some() {
            return;
        }
        self.message = None;
        let Ok(window) = own_foreground() else {
            self.message = Some(NOT_ACTIVE);
            return;
        };
        let ctx = ctx.clone();
        let (tx, rx) = mpsc::channel();
        let worker = std::thread::Builder::new()
            .name("ledger-consent".into())
            .spawn(move || {
                let result = verify(window, action);
                let _ = tx.send(result);
                ctx.request_repaint();
            });
        if worker.is_ok() {
            self.pending = Some((action, rx));
        } else {
            self.message = Some(UNAVAILABLE);
        }
    }

    fn finish(&mut self, store: &mut Store, action: Request) -> Result<()> {
        if !store.enabled("ledger") || store.is_preview() {
            return Err(UNAVAILABLE);
        }
        if !matches!(action, Request::Unlock) {
            let enable = matches!(action, Request::Enable);
            vault::set_privacy(store, enable)?;
            self.required = enable;
            self.message = Some(if enable {
                "记账锁已开启。"
            } else {
                "记账锁已关闭。"
            });
        }
        self.opened = true;
        self.away_since = None;
        Ok(())
    }
    fn poll(&mut self, ctx: &Context, store: &mut Store) {
        self.required = vault::protected(store);
        if let Some((action, rx)) = self.pending.take() {
            let reply = match rx.try_recv() {
                Ok(r) => r,
                Err(TryRecvError::Empty) => {
                    self.pending = Some((action, rx));
                    ctx.request_repaint_after(Duration::from_millis(350));
                    return;
                }
                Err(TryRecvError::Disconnected) => Err(UNAVAILABLE),
            };
            if let Err(e) = reply.and_then(|_| self.finish(store, action)) {
                self.message = Some(e);
            }
        }
        if self.required && self.opened {
            if self.away_since.is_some_and(|t| t.elapsed() >= AWAY) {
                self.opened = false;
            } else if ctx.input(|i| i.focused) {
                self.away_since = None;
            } else {
                let since = self.away_since.get_or_insert_with(Instant::now);
                ctx.request_repaint_after(AWAY.saturating_sub(since.elapsed()));
            }
        }
    }
    pub(super) fn ui(&mut self, ui: &mut Ui) {
        ui.add_space(16.);
        ui.heading("蜜蜂记账");
        ui.add_space(12.);
        if self.pending.is_some() {
            ui.spinner();
            ui.label("请在 Windows Hello 中完成验证。");
        } else {
            ui.strong("记账已锁定");
            ui.label("用这台电脑的 Windows Hello 解锁本机与云端记账。");
            if ui.button("验证并打开").clicked() {
                self.start(ui.ctx(), Request::Unlock);
            }
        }
        if let Some(note) = self.message {
            ui.label(note);
        }
    }

    pub(super) fn settings(&mut self, ui: &mut Ui) {
        ui.separator();
        ui.strong("记账锁 · Windows Hello");
        ui.label("保护这台电脑上的本机与云端记账。离开模块时立即上锁，窗口失去焦点 1 分钟后上锁。");
        ui.weak("需要 Windows 11 和已配置的 Windows Hello。开启后隐藏工作台和独立窗口摘要。本机周期与提醒仍可运行。关闭前请保留可用的登录方式和备份。");
        let action = if self.required {
            Request::Disable
        } else {
            Request::Enable
        };
        if ui
            .button(if self.required {
                "验证并关闭记账锁"
            } else {
                "验证并开启记账锁"
            })
            .clicked()
        {
            self.start(ui.ctx(), action);
        }
        if let Some(note) = self.message {
            ui.label(note);
        }
    }
}

impl Ledger {
    pub(super) fn privacy_tick(&mut self, ctx: &Context, store: &mut Store) -> bool {
        let was_open = self.privacy.opened;
        self.privacy.poll(ctx, store);
        if was_open && !self.privacy.opened {
            self.worker = None;
            self.cloud_ops.pause();
            self.mirror = Default::default();
        }
        self.privacy.blocked()
    }
    pub(super) fn lock_now(&mut self) {
        self.privacy.opened = false;
        self.privacy.message = None;
        self.privacy.away_since = None;
        self.worker = None;
        self.cloud_ops.pause();
        self.mirror = Default::default();
    }
    pub(crate) fn search_blocked(&self) -> bool {
        self.privacy.blocked()
    }
    pub(super) fn protected(&self) -> bool {
        self.privacy.required
    }
    pub(super) fn pending_entry(&mut self) -> bool {
        std::mem::take(&mut self.privacy.quick)
    }
}
