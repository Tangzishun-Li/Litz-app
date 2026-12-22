//! Local Windows integration. Only inspect the fixed installation and local
//! service status. The trusted tray owns pairing, authorization and actions.
use egui::{vec2, Color32 as C, RichText, Ui};
use std::{
    ffi::OsString,
    os::windows::{ffi::OsStringExt, fs::MetadataExt},
    path::{Path, PathBuf},
    process::Command,
    ptr::{null, null_mut},
    sync::mpsc,
    time::{Duration, Instant},
};
use windows_sys::Win32::{
    Foundation::{
        CloseHandle, GetLastError, ERROR_INSUFFICIENT_BUFFER, ERROR_SERVICE_DOES_NOT_EXIST,
    },
    NetworkManagement::IpHelper::{GetExtendedTcpTable, TCP_TABLE_OWNER_PID_LISTENER},
    System::{
        Services::*,
        Threading::{OpenProcess, QueryFullProcessImageNameW, PROCESS_QUERY_LIMITED_INFORMATION},
    },
    UI::Shell::{SHGetFolderPathW, CSIDL_PROGRAM_FILES},
};

const SEA: C = C::from_rgb(16, 121, 105);
const NAVY: C = C::from_rgb(17, 41, 64);
const MINT: C = C::from_rgb(133, 224, 198);

#[derive(Debug, Clone, Copy, PartialEq)]
enum State {
    Running,
    Stopped,
    Pending,
    Missing,
    Unknown,
}
impl State {
    fn text(self) -> &'static str {
        match self {
            Self::Running => "运行中",
            Self::Stopped => "已停止",
            Self::Pending => "切换中",
            Self::Missing => "未登记",
            Self::Unknown => "待确认",
        }
    }
}

fn installation() -> Option<PathBuf> {
    let mut buf = [0u16; 260];
    // SAFETY: the API writes a nul-terminated MAX_PATH string. Request the OS
    // machine directory, never a user-supplied path or a PATH search.
    if unsafe {
        SHGetFolderPathW(
            null_mut(),
            CSIDL_PROGRAM_FILES as i32,
            null_mut(),
            0,
            buf.as_mut_ptr(),
        )
    } != 0
    {
        return None;
    }
    let root = PathBuf::from(OsString::from_wide(
        &buf[..buf.iter().position(|x| *x == 0)?],
    ));
    let dir = root.join("LitzDesk");
    let exe = dir.join("LitzDesk.exe");
    for p in [&root, &dir, &exe] {
        if p.symlink_metadata().ok()?.file_attributes() & 0x400 != 0 {
            return None;
        }
    }
    (exe.is_file() && exe.is_absolute()).then_some(exe)
}

fn services() -> [State; 3] {
    // SAFETY: all names are NUL terminated. Handles are read-only and closed
    // here, output is one SERVICE_STATUS with the layout from the SDK.
    unsafe {
        let scm = OpenSCManagerW(null(), null(), SC_MANAGER_CONNECT);
        if scm.is_null() {
            return [State::Unknown; 3];
        }
        let result = ["RustDesk", "BettboxHelperService", "Tailscale"].map(|name| {
            let w: Vec<_> = name.encode_utf16().chain([0]).collect();
            let s = OpenServiceW(scm, w.as_ptr(), SERVICE_QUERY_STATUS);
            if s.is_null() {
                return if GetLastError() == ERROR_SERVICE_DOES_NOT_EXIST {
                    State::Missing
                } else {
                    State::Unknown
                };
            }
            let mut st = SERVICE_STATUS::default();
            let ok = QueryServiceStatus(s, &mut st);
            CloseServiceHandle(s);
            if ok == 0 {
                return State::Unknown;
            }
            match st.dwCurrentState {
                SERVICE_RUNNING => State::Running,
                SERVICE_STOPPED => State::Stopped,
                SERVICE_START_PENDING | SERVICE_STOP_PENDING => State::Pending,
                _ => State::Unknown,
            }
        });
        CloseServiceHandle(scm);
        result
    }
}

fn is_tray(pid: u32, exe: &Path) -> Option<bool> {
    let mut path = [0u16; 512];
    let mut size = path.len() as u32;
    // SAFETY: a limited process query only. The size is in UTF-16 code units.
    unsafe {
        let handle = OpenProcess(PROCESS_QUERY_LIMITED_INFORMATION, 0, pid);
        if handle.is_null() {
            return None;
        }
        let ok = QueryFullProcessImageNameW(handle, 0, path.as_mut_ptr(), &mut size);
        CloseHandle(handle);
        if ok == 0 || size as usize > path.len() {
            return None;
        }
        Some(OsString::from_wide(&path[..size as usize]).eq_ignore_ascii_case(exe.as_os_str()))
    }
}
fn has_listener(data: &[u32], mut owner: impl FnMut(u32) -> Option<bool>) -> Option<bool> {
    let (&count, rest) = data.split_first()?;
    // MIB_TCPTABLE_OWNER_PID has a count followed by six DWORDs per IPv4 row.
    if count as usize > rest.len() / 6 {
        return None;
    }
    let mut found = Some(false);
    for r in rest.chunks_exact(6).take(count as usize) {
        let [a, b, ..] = r[1].to_ne_bytes();
        if r[0] == 2 && a == 100 && (64..=127).contains(&b) && u16::from_be(r[2] as u16) == 47126 {
            match owner(r[5]) {
                Some(true) => return Some(true),
                Some(false) => {}
                None => found = None,
            }
        }
    }
    found
}
fn listening(exe: &Path) -> Option<bool> {
    let mut bytes = 0;
    // SAFETY: size-probe first, then use an aligned bounded DWORD buffer.
    // Never persist or display socket addresses or process IDs.
    unsafe {
        if GetExtendedTcpTable(
            null_mut(),
            &mut bytes,
            0,
            2,
            TCP_TABLE_OWNER_PID_LISTENER,
            0,
        ) != ERROR_INSUFFICIENT_BUFFER
            || !(4..=1_048_576).contains(&bytes)
        {
            return None;
        }
        let mut data = vec![0u32; (bytes as usize).div_ceil(4)];
        if GetExtendedTcpTable(
            data.as_mut_ptr().cast(),
            &mut bytes,
            0,
            2,
            TCP_TABLE_OWNER_PID_LISTENER,
            0,
        ) != 0
        {
            return None;
        }
        has_listener(&data, |pid| is_tray(pid, exe))
    }
}
#[derive(Clone, Copy)]
struct Snapshot {
    installed: bool,
    ready: Option<bool>,
    services: [State; 3],
}
impl Snapshot {
    fn read() -> Self {
        let exe = installation();
        Self {
            installed: exe.is_some(),
            ready: exe.as_deref().and_then(listening),
            services: services(),
        }
    }
    fn sample() -> Self {
        Self {
            installed: true,
            ready: Some(true),
            services: [State::Running; 3],
        }
    }
    fn title(&self) -> &'static str {
        match (self.installed, self.ready) {
            (false, _) => "本机尚未安装助手",
            (_, Some(true)) => "本机助手已就绪",
            (_, Some(false)) => "本机暂未监听",
            (_, None) => "接收状态待确认",
        }
    }
}
pub(super) struct LocalHost {
    pub(super) local: bool,
    state: Option<Snapshot>,
    pending: Option<mpsc::Receiver<Snapshot>>,
    last: Option<Instant>,
    failed: bool,
}
impl Default for LocalHost {
    fn default() -> Self {
        Self {
            local: true,
            state: None,
            pending: None,
            last: None,
            failed: false,
        }
    }
}
impl LocalHost {
    pub(super) fn clear(&mut self) {
        *self = Self {
            local: self.local,
            ..Default::default()
        };
    }
    pub(super) fn tabs(&mut self, ui: &mut Ui) {
        ui.add_space(5.);
        egui::Frame::new()
            .fill(ui.visuals().faint_bg_color)
            .corner_radius(16)
            .inner_margin(4)
            .show(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    ui.spacing_mut().item_spacing.x = 3.;
                    for (val, label) in [(true, "本机助手"), (false, "连接其他电脑")] {
                        let active = self.local == val;
                        let ink = if active {
                            C::WHITE
                        } else {
                            ui.visuals().text_color()
                        };
                        let fill = if active { SEA } else { C::TRANSPARENT };
                        if ui
                            .add(
                                egui::Button::new(RichText::new(label).color(ink))
                                    .stroke(egui::Stroke::NONE)
                                    .fill(fill)
                                    .corner_radius(13)
                                    .min_size(vec2(if val { 100. } else { 130. }, 31.)),
                            )
                            .clicked()
                        {
                            self.local = val;
                        }
                    }
                });
            });
        ui.add_space(12.);
    }
    pub(super) fn show(&mut self, ui: &mut Ui, preview: bool) {
        if preview {
            self.state = Some(Snapshot::sample());
        } else {
            if let Some(rx) = &self.pending {
                match rx.try_recv() {
                    Ok(value) => {
                        self.state = Some(value);
                        self.pending = None;
                        self.last = Some(Instant::now());
                    }
                    Err(mpsc::TryRecvError::Disconnected) => {
                        self.pending = None;
                        self.state = None;
                        self.last = Some(Instant::now());
                    }
                    Err(mpsc::TryRecvError::Empty) => {}
                }
            }
            if self.pending.is_none()
                && self
                    .last
                    .is_none_or(|x| x.elapsed() >= Duration::from_secs(5))
            {
                let (tx, rx) = mpsc::sync_channel(1);
                let ctx = ui.ctx().clone();
                self.pending = Some(rx);
                let _ = std::thread::Builder::new()
                    .name("Litz local status".into())
                    .spawn(move || {
                        let _ = tx.send(Snapshot::read());
                        ctx.request_repaint();
                    });
            }
            ui.ctx().request_repaint_after(Duration::from_secs(1));
        }
        let Some(status) = self.state else {
            if self.pending.is_some() {
                ui.spinner();
                ui.label("正在检查本机服务…");
            } else {
                ui.label("暂时无法检查，请稍后重试。");
            }
            return;
        };
        egui::Frame::new()
            .fill(NAVY)
            .corner_radius(17)
            .inner_margin(20)
            .show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                ui.horizontal(|ui| {
                    let (r, _) = ui.allocate_exact_size(vec2(14., 14.), egui::Sense::hover());
                    ui.painter().circle_filled(
                        r.center(),
                        5.,
                        if status.ready == Some(true) {
                            MINT
                        } else {
                            C::from_rgb(255, 189, 122)
                        },
                    );
                    ui.label(
                        RichText::new(status.title())
                            .size(22.)
                            .strong()
                            .color(C::WHITE),
                    );
                });
                ui.add_space(4.);
                let caption = match (status.installed, status.ready) {
                    (false, _) => {
                        "接收手机操作需要安装 Litz 电脑助手。要控制另一台电脑，请用上方入口。"
                    }
                    (_, Some(true)) => {
                        "手机可以请求启动 RustDesk 或切换 Bettbox。关闭主窗口后，助手仍在托盘运行。"
                    }
                    _ => "打开助手检查本机配对和 Tailscale 连接，然后刷新状态。",
                };
                ui.label(RichText::new(caption).color(C::from_rgb(192, 211, 225)));
                if status.installed {
                    ui.add_space(9.);
                    let label = if status.ready == Some(true) {
                        "管理手机与 Mac 配对"
                    } else {
                        "打开电脑助手"
                    };
                    if ui
                        .add(
                            egui::Button::new(RichText::new(label).strong().color(NAVY))
                                .fill(MINT)
                                .stroke(egui::Stroke::NONE)
                                .corner_radius(12)
                                .min_size(vec2(175., 35.)),
                        )
                        .clicked()
                        && !preview
                    {
                        self.failed = installation()
                            .and_then(|p| Command::new(&p).current_dir(p.parent()?).spawn().ok())
                            .is_none();
                        self.last = None;
                    }
                }
            });
        if self.failed {
            ui.colored_label(
                ui.visuals().error_fg_color,
                "助手未能打开，请检查本机安装。",
            );
        }
        ui.add_space(16.);
        ui.horizontal(|ui| {
            ui.strong("本机服务");
            ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                if ui
                    .add_enabled(self.pending.is_none(), egui::Button::new("刷新状态"))
                    .clicked()
                {
                    self.last = None;
                }
            });
        });
        ui.add_space(5.);
        egui::Frame::new()
            .fill(ui.visuals().extreme_bg_color)
            .corner_radius(16)
            .inner_margin(18)
            .show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                for (i, (name, sub)) in [
                    ("RustDesk", "远程桌面服务"),
                    ("Bettbox", "代理与虚拟网卡辅助服务"),
                    ("Tailscale", "设备组网服务"),
                ]
                .into_iter()
                .enumerate()
                {
                    if i != 0 {
                        ui.add_space(5.);
                        ui.separator();
                        ui.add_space(5.);
                    }
                    let state = status.services[i];
                    ui.horizontal(|ui| {
                        ui.strong(name);
                        ui.with_layout(egui::Layout::right_to_left(egui::Align::Center), |ui| {
                            let color = if state != State::Running {
                                ui.visuals().warn_fg_color
                            } else if ui.visuals().dark_mode {
                                MINT
                            } else {
                                SEA
                            };
                            ui.colored_label(color, state.text());
                        });
                    });
                    if ui.ctx().screen_rect().height() > 650. {
                        ui.weak(sub);
                    }
                }
            });
        ui.add_space(8.);
        ui.weak("这里显示 Windows 服务状态。远程连接是否可用，请在手机上查询。");
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_matching_listener_and_owner_count() {
        let mut row = [
            1,
            2,
            u32::from_ne_bytes([100, 64, 0, 1]),
            47126u16.to_be() as u32,
            0,
            0,
            22,
        ];
        assert_eq!(has_listener(&row, |pid| Some(pid == 22)), Some(true));
        assert_eq!(has_listener(&row, |_| Some(false)), Some(false));
        assert_eq!(has_listener(&row, |_| None), None);
        assert_eq!(has_listener(&row[0..6], |_| Some(true)), None);
        row[2] = u32::from_ne_bytes([127, 0, 0, 1]);
        assert_eq!(has_listener(&row, |_| Some(true)), Some(false));
        row[2] = 0;
        assert_eq!(has_listener(&row, |_| Some(true)), Some(false));
    }
    #[test]
    fn local_preview_has_no_pending_host_access() {
        let mut host = LocalHost::default();
        let _ = egui::Context::default().run(Default::default(), |c| {
            egui::CentralPanel::default().show(c, |ui| host.show(ui, true));
        });
        assert!(host.local && host.pending.is_none() && host.last.is_none());
        assert_eq!(host.state.unwrap().ready, Some(true));
        host.pending = Some(mpsc::sync_channel(1).1);
        host.clear();
        assert!(host.pending.is_none() && host.state.is_none());
        assert_ne!(
            Snapshot {
                installed: true,
                ready: None,
                services: [State::Unknown; 3]
            }
            .title(),
            Snapshot::sample().title()
        );
    }
}
