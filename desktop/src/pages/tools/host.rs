//! Local Windows integration. Only inspect the fixed installation and local
//! service status. The local receiver owns pairing, authorization and actions.
use egui::{vec2, Color32 as C, RichText, Ui};
use std::{
    ffi::OsString,
    mem::size_of,
    os::windows::{ffi::OsStringExt, fs::MetadataExt, process::CommandExt},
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
        Threading::{
            OpenProcess, QueryFullProcessImageNameW, CREATE_NO_WINDOW,
            PROCESS_QUERY_LIMITED_INFORMATION,
        },
    },
    UI::Shell::{SHGetFolderPathW, CSIDL_PROGRAM_FILES},
};

const SEA: C = C::from_rgb(16, 121, 105);
const MINT: C = C::from_rgb(133, 224, 198);

#[derive(Debug, Clone, Copy, PartialEq)]
enum State {
    Running,
    Stopped,
    Pending,
    Missing,
    Unknown,
    Disabled,
}
impl State {
    fn text(self) -> &'static str {
        match self {
            Self::Running => "运行中",
            Self::Stopped => "已停止",
            Self::Pending => "切换中",
            Self::Missing => "未登记",
            Self::Unknown => "待确认",
            Self::Disabled => "已禁用",
        }
    }
}

pub(crate) fn installation() -> Option<PathBuf> {
    probe_installation().ok().flatten()
}

// Update settings distinguish a missing installation from denied or ambiguous paths.
pub(crate) fn probe_installation() -> Result<Option<PathBuf>, ()> {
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
        return Err(());
    }
    let root = PathBuf::from(OsString::from_wide(
        &buf[..buf.iter().position(|x| *x == 0).ok_or(())?],
    ));
    let dir = root.join("LitzDesk");
    let exe = dir.join("LitzDesk.exe");
    for p in [&root, &dir, &exe] {
        match p.symlink_metadata() {
            Ok(meta) if meta.file_attributes() & 0x400 == 0 => {}
            Err(e) if p != &root && e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
            _ => return Err(()),
        }
    }
    if !exe.is_absolute() || !exe.is_file() {
        return Err(());
    }
    Ok(Some(exe))
}

fn has_unified_marker(exe: &Path) -> bool {
    let Some(dir) = exe.parent() else {
        return false;
    };
    let Ok(meta) = dir.join("unified.v1").symlink_metadata() else {
        return false;
    };
    meta.is_file() && meta.file_attributes() & 0x400 == 0
}

pub(crate) fn restore_executable() -> Option<PathBuf> {
    let exe = installation()?;
    (exe.is_absolute() && has_unified_marker(&exe)).then_some(exe)
}

fn restore_command(exe: &Path) -> Option<Command> {
    if !exe.is_absolute() {
        return None;
    }
    let mut command = Command::new(exe);
    command
        .current_dir(exe.parent()?)
        .arg("--start-rustdesk")
        .creation_flags(CREATE_NO_WINDOW);
    Some(command)
}

pub(crate) fn run_restore(exe: &Path) -> Option<i32> {
    if restore_executable()?.as_path() != exe {
        return None;
    }
    let mut child = restore_command(exe)?.spawn().ok()?;
    let deadline = Instant::now() + Duration::from_secs(54);
    loop {
        if let Some(status) = child.try_wait().ok()? {
            return status.code();
        }
        if Instant::now() >= deadline {
            // This handle is only for the short-lived status client. The scheduled
            // repair, Windows service and resident receiver have separate lifetimes.
            let _ = child.kill();
            return None;
        }
        std::thread::sleep(Duration::from_millis(100));
    }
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
                SERVICE_STOPPED => {
                    let mut disabled = None;
                    let config = OpenServiceW(scm, w.as_ptr(), SERVICE_QUERY_CONFIG);
                    if !config.is_null() {
                        let mut needed = 0u32;
                        if QueryServiceConfigW(config, null_mut(), 0, &mut needed) == 0
                            && needed as usize >= size_of::<QUERY_SERVICE_CONFIGW>()
                            && needed <= 1_048_576
                        {
                            let mut buffer =
                                vec![0usize; (needed as usize).div_ceil(size_of::<usize>())];
                            let config_ptr = buffer.as_mut_ptr().cast::<QUERY_SERVICE_CONFIGW>();
                            if QueryServiceConfigW(config, config_ptr, needed, &mut needed) != 0 {
                                disabled = Some((*config_ptr).dwStartType == SERVICE_DISABLED);
                            }
                        }
                        CloseServiceHandle(config);
                    }
                    match disabled {
                        Some(true) => State::Disabled,
                        Some(false) => State::Stopped,
                        None => State::Unknown,
                    }
                }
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
pub(crate) fn listening(exe: &Path) -> Option<bool> {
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
    unified: bool,
    ready: Option<bool>,
    services: [State; 3],
}
impl Snapshot {
    fn read() -> Self {
        let exe = installation();
        let unified = exe.as_deref().is_some_and(has_unified_marker);
        Self {
            installed: exe.is_some(),
            unified,
            ready: exe.as_deref().and_then(listening),
            services: services(),
        }
    }
    fn sample() -> Self {
        Self {
            installed: true,
            unified: false,
            ready: Some(true),
            services: [State::Running; 3],
        }
    }
    fn title(&self) -> &'static str {
        match (self.installed, self.ready) {
            (false, _) => "本机接收组件未安装",
            (_, Some(true)) => "本机接收组件已就绪",
            (_, Some(false)) => "本机接收组件未监听",
            (_, None) => "本机接收组件待确认",
        }
    }
}

fn restore_offer(status: &Snapshot) -> bool {
    status.installed
        && status.unified
        && matches!(status.services[0], State::Stopped | State::Missing)
}

fn restore_allowed(status: &Snapshot, preview: bool, pending: bool) -> bool {
    !preview && !pending && restore_offer(status)
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum RestoreOutcome {
    Started,
    Disabled,
    Unauthorized,
    Busy,
    Unconfirmed,
}
impl RestoreOutcome {
    fn from_code(code: Option<i32>) -> Self {
        match code {
            Some(0) => Self::Started,
            Some(2) => Self::Disabled,
            Some(3) => Self::Unauthorized,
            Some(4) => Self::Busy,
            _ => Self::Unconfirmed,
        }
    }
    fn message(self) -> &'static str {
        match self {
            Self::Started => "RustDesk 服务已运行。",
            Self::Disabled => "RustDesk 已禁用，请先启用服务。",
            Self::Unauthorized => "未获授权，请检查 RustDesk 授权或服务权限。",
            Self::Busy => "RustDesk 正忙，请稍后刷新状态后重试。",
            Self::Unconfirmed => "结果未确认，请刷新状态后查看。",
        }
    }
}

pub(super) struct LocalHost {
    pub(super) local: bool,
    state: Option<Snapshot>,
    pending: Option<mpsc::Receiver<Snapshot>>,
    restore: Option<mpsc::Receiver<Option<i32>>>,
    restore_result: Option<RestoreOutcome>,
    last: Option<Instant>,
    failed: bool,
}
impl Default for LocalHost {
    fn default() -> Self {
        Self {
            local: true,
            state: None,
            pending: None,
            restore: None,
            restore_result: None,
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
        ui.selectable_value(&mut self.local, true, "本机管理");
        ui.selectable_value(&mut self.local, false, "连接其他电脑");
    }
    fn begin_restore(&mut self, ctx: egui::Context, preview: bool) {
        let Some(status) = self.state else {
            return;
        };
        let busy = self.restore.is_some() || self.pending.is_some();
        if !self.local || !restore_allowed(&status, preview, busy) {
            return;
        }
        let Some(exe) = restore_executable() else {
            self.restore_result = Some(RestoreOutcome::Unconfirmed);
            self.pending = None;
            self.last = None;
            return;
        };
        let (tx, rx) = mpsc::sync_channel(1);
        self.restore = Some(rx);
        self.restore_result = None;
        self.failed = false;
        let spawned = std::thread::Builder::new()
            .name("Litz restore RustDesk".into())
            .spawn(move || {
                let _ = tx.send(run_restore(&exe));
                ctx.request_repaint();
            });
        if spawned.is_err() {
            self.restore = None;
            self.restore_result = Some(RestoreOutcome::Unconfirmed);
            self.pending = None;
            self.last = None;
        }
    }
    pub(super) fn show(&mut self, ui: &mut Ui, preview: bool) {
        if let Some(rx) = &self.restore {
            match rx.try_recv() {
                Ok(code) => {
                    self.restore = None;
                    self.restore_result = Some(RestoreOutcome::from_code(code));
                    self.pending = None;
                    self.last = None;
                }
                Err(mpsc::TryRecvError::Disconnected) => {
                    self.restore = None;
                    self.restore_result = Some(RestoreOutcome::Unconfirmed);
                    self.pending = None;
                    self.last = None;
                }
                Err(mpsc::TryRecvError::Empty) => {}
            }
        }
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
        if ui.available_width() >= 768. {
            ui.columns(2, |cols| {
                self.receiver(&mut cols[0], status, preview);
                self.services_panel(&mut cols[1], status);
            });
        } else {
            self.receiver(ui, status, preview);
            self.services_panel(ui, status);
        }
    }

    fn receiver(&mut self, ui: &mut Ui, status: Snapshot, preview: bool) {
        let ink = if ui.visuals().dark_mode { MINT } else { SEA };
        egui::Frame::new()
            .fill(ui.visuals().window_fill)
            .stroke(ui.visuals().window_stroke)
            .corner_radius(10)
            .inner_margin(16)
            .show(ui, |ui| {
                ui.set_min_width(ui.available_width());
                let ready = status.ready == Some(true);
                let color = if ready {
                    ink
                } else {
                    ui.visuals().warn_fg_color
                };
                receiver_signal(ui, ready, color);
                ui.horizontal_wrapped(|ui| {
                    ui.label(
                        RichText::new(status.title())
                            .size(19.)
                            .strong()
                            .color(ui.visuals().text_color()),
                    );
                });
                ui.add_space(4.);
                let caption = match (status.installed, status.ready) {
                    (false, _) => {
                        "接收手机操作需要安装 Litz 本机接收组件。要控制另一台电脑，请用上方入口。"
                    }
                    (_, Some(true)) => {
                        "手机可以请求启动 RustDesk 或切换 Bettbox。本机接收组件在后台运行。"
                    }
                    _ => "检查本机配对和 Tailscale 连接，然后刷新状态。",
                };
                ui.add(
                    egui::Label::new(RichText::new(caption).color(ui.visuals().weak_text_color()))
                        .wrap(),
                );
                if status.installed {
                    ui.add_space(9.);
                    if ui
                        .add(
                            egui::Button::new(
                                RichText::new("手机与 Mac 配对").strong().color(C::WHITE),
                            )
                            .fill(SEA)
                            .stroke(egui::Stroke::NONE)
                            .corner_radius(9)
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
                if restore_offer(&status) {
                    ui.add_space(9.);
                    let button = egui::Button::new(
                        RichText::new("恢复并启动 RustDesk")
                            .strong()
                            .color(C::WHITE),
                    )
                    .fill(SEA)
                    .stroke(egui::Stroke::NONE)
                    .corner_radius(9)
                    .min_size(vec2(ui.available_width().min(220.), 35.))
                    .wrap();
                    let allowed = restore_allowed(
                        &status,
                        preview,
                        self.restore.is_some() || self.pending.is_some(),
                    );
                    if ui.add_enabled(allowed, button).clicked() {
                        self.begin_restore(ui.ctx().clone(), preview);
                    }
                    ui.label(
                        RichText::new(if self.restore.is_some() {
                            "正在核对服务，请稍候…"
                        } else {
                            "恢复服务登记时可能重新打开 RustDesk 窗口。"
                        })
                        .color(ui.visuals().weak_text_color()),
                    );
                }
                if let Some(outcome) = self.restore_result {
                    let outcome = if outcome == RestoreOutcome::Started
                        && status.services[0] != State::Running
                    {
                        RestoreOutcome::Unconfirmed
                    } else {
                        outcome
                    };
                    let color = if outcome == RestoreOutcome::Started {
                        if ui.visuals().dark_mode {
                            MINT
                        } else {
                            SEA
                        }
                    } else {
                        ui.visuals().warn_fg_color
                    };
                    ui.add(egui::Label::new(RichText::new(outcome.message()).color(color)).wrap());
                }
            });
        if self.failed {
            ui.colored_label(
                ui.visuals().error_fg_color,
                "本机接收组件未能打开，请检查本机安装。",
            );
        }
    }
    fn services_panel(&mut self, ui: &mut Ui, status: Snapshot) {
        egui::Frame::new()
            .fill(ui.visuals().window_fill)
            .stroke(ui.visuals().window_stroke)
            .corner_radius(10)
            .inner_margin(16)
            .show(ui, |ui| {
                ui.set_width(ui.available_width().max(1.));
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
                            let text = egui::Frame::new()
                                .fill(color.gamma_multiply(0.11))
                                .corner_radius(8)
                                .inner_margin(egui::Margin::symmetric(9, 4));
                            text.show(ui, |ui| {
                                ui.colored_label(
                                    color,
                                    RichText::new(state.text()).size(14.).strong(),
                                );
                            });
                        });
                    });
                    ui.weak(sub);
                }
            });
        ui.add_space(8.);
        ui.weak("这里显示 Windows 服务状态。远程连接是否可用，请在手机上查询。");
    }
}

// The radio waves refer only to the local listener. No remote device
// is shown as connected before it has sent a request.
fn receiver_signal(ui: &mut Ui, ready: bool, color: C) {
    use egui::{Rect, StrokeKind};
    let width = ui.available_width();
    if width < 240. {
        return;
    }
    let (rect, _) = ui.allocate_exact_size(vec2(width, 90.), egui::Sense::hover());
    let p = ui.painter_at(rect);
    let pos = |x, y| rect.center() + vec2(x, y);
    p.rect_filled(
        rect,
        10,
        ui.visuals().window_fill.lerp_to_gamma(color, 0.08),
    );
    let line = (2., color);
    let monitor = Rect::from_center_size(pos(0., -4.), vec2(82., 50.));
    p.rect(
        monitor,
        6,
        ui.visuals().window_fill,
        line,
        StrokeKind::Inside,
    );
    p.line_segment([pos(0., 21.), pos(0., 29.)], line);
    p.line_segment([pos(-18., 29.), pos(18., 29.)], line);
    p.circle_filled(pos(0., -4.), 12., color.gamma_multiply(0.15));
    if ready {
        p.circle_filled(pos(0., -4.), 5., color);
        for side in [-1., 1.] {
            for step in 0..4 {
                let radius = 51. + step as f32 * 16.;
                let points = (-12..=12)
                    .map(|i| {
                        let a = i as f32 * 0.035;
                        pos(side * radius * a.cos(), -4. + radius * a.sin())
                    })
                    .collect();
                p.add(egui::Shape::line(
                    points,
                    (2.5, color.gamma_multiply(0.82 - 0.18 * step as f32)),
                ));
            }
        }
    } else {
        p.circle_stroke(pos(0., -4.), 6., line);
        p.line_segment([pos(-7., 3.), pos(7., -11.)], line);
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
        assert!(
            host.local
                && host.pending.is_none()
                && host.restore.is_none()
                && host.restore_result.is_none()
                && host.last.is_none()
        );
        assert_eq!(host.state.unwrap().ready, Some(true));
        host.pending = Some(mpsc::sync_channel(1).1);
        host.restore = Some(mpsc::sync_channel(1).1);
        host.clear();
        assert!(host.pending.is_none() && host.restore.is_none() && host.state.is_none());
        assert_ne!(
            Snapshot {
                installed: true,
                unified: false,
                ready: None,
                services: [State::Unknown; 3]
            }
            .title(),
            Snapshot::sample().title()
        );
    }
    #[test]
    fn restore_requires_controlled_unified_install_and_known_service_state() {
        let stopped = Snapshot {
            installed: true,
            unified: true,
            ready: Some(false),
            services: [State::Stopped, State::Running, State::Running],
        };
        assert!(restore_offer(&stopped));
        assert!(restore_allowed(&stopped, false, false));
        assert!(!restore_allowed(&stopped, true, false));
        assert!(!restore_allowed(&stopped, false, true));
        assert!(restore_offer(&Snapshot {
            services: [State::Missing, State::Running, State::Running],
            ..stopped
        }));
        for state in [
            State::Running,
            State::Pending,
            State::Unknown,
            State::Disabled,
        ] {
            assert!(!restore_offer(&Snapshot {
                services: [state, State::Running, State::Running],
                ..stopped
            }));
        }
        assert!(!restore_offer(&Snapshot {
            unified: false,
            ..stopped
        }));
        assert!(!restore_offer(&Snapshot {
            installed: false,
            ..stopped
        }));
    }
    #[test]
    fn restore_exit_codes_map_and_unknown_requires_refresh() {
        assert_eq!(RestoreOutcome::from_code(Some(0)), RestoreOutcome::Started);
        assert_eq!(RestoreOutcome::from_code(Some(2)), RestoreOutcome::Disabled);
        assert_eq!(
            RestoreOutcome::from_code(Some(3)),
            RestoreOutcome::Unauthorized
        );
        assert_eq!(RestoreOutcome::from_code(Some(4)), RestoreOutcome::Busy);
        for code in [Some(1), Some(5), Some(-1), None] {
            assert_eq!(RestoreOutcome::from_code(code), RestoreOutcome::Unconfirmed);
        }
        for outcome in [
            RestoreOutcome::Started,
            RestoreOutcome::Disabled,
            RestoreOutcome::Unauthorized,
            RestoreOutcome::Busy,
            RestoreOutcome::Unconfirmed,
        ] {
            assert!(!outcome.message().is_empty());
        }
        assert!(RestoreOutcome::Unconfirmed.message().contains("未确认"));
        assert!(RestoreOutcome::Unconfirmed.message().contains("刷新"));
        assert!(RestoreOutcome::Started.message().contains("RustDesk"));
    }
}
