//! A foreground, read-only view. Never save panel results or the tailnet address in Store.
use super::{
    accent, error, net, page, primary, title, Credentials, Devices, Form, Job, Report, Store,
};
use egui::{RichText, Ui};

mod data;
mod view;
use data::Snapshot;

#[derive(Clone, Copy, PartialEq, Eq, Hash)]
enum Kind {
    Fleet,
    Logan,
}

const PANELS: [Kind; 2] = [Kind::Fleet, Kind::Logan];

impl Kind {
    fn title(self) -> &'static str {
        match self {
            Self::Fleet => "1S-UI",
            Self::Logan => "LoganOS",
        }
    }
    fn label(self) -> &'static str {
        match self {
            Self::Fleet => "1S-UI   服务器监控",
            Self::Logan => "LoganOS   飞牛概览",
        }
    }
    fn grants(self) -> &'static [&'static str] {
        match self {
            Self::Fleet => &["monitor", "ops"],
            Self::Logan => &["nas"],
        }
    }
    fn matches(self, filter: &str) -> bool {
        let keywords = match self {
            Self::Fleet => "1s-ui 1sui 1s ui 服务器监控 在线面板",
            Self::Logan => "loganos logan os nas 飞牛概览 容器 在线面板",
        };
        keywords.contains(filter)
    }
}

pub(crate) fn matches_panel(filter: &str) -> bool {
    PANELS.iter().any(|k| k.matches(filter))
}

pub(super) struct Panel {
    kind: Kind,
    task: Option<Job<Snapshot>>,
    data: Option<Snapshot>,
    error: Option<&'static str>,
    // One click permits one foreground refresh, including a missing grant receipt.
    verify: bool,
    pub(super) verifying: bool,
    load: bool,
}

impl Panel {
    fn new(kind: Kind) -> Self {
        Self {
            kind,
            task: None,
            data: None,
            error: None,
            verify: true,
            verifying: false,
            load: true,
        }
    }

    pub(super) fn permitted(&self, report: &Report) -> bool {
        report.device.is_some() && self.kind.grants().iter().all(|g| report.allows(g))
    }

    pub(super) fn cancel(&mut self) {
        self.task = None;
        self.data = None;
        self.error = None;
    }

    fn read(&mut self, ui: &mut Ui, store: &Store, keys: &Credentials) {
        if self.load {
            self.load = false;
            self.cancel();
            let keys = keys.clone();
            let kind = self.kind;
            self.task = Some(Job::network(store, ui.ctx(), async move {
                let request = data::gateway_request(&keys, kind)?;
                drop(keys);
                data::load(kind, request).await
            }));
        }
        if let Some(result) = Job::poll(&mut self.task) {
            match result {
                Ok(snapshot) => self.data = Some(snapshot),
                Err(message) => self.error = Some(message),
            }
        }
    }
}

impl Devices {
    pub(super) fn leave_online(&mut self) -> bool {
        let Some(panel) = self.online.take() else {
            return false;
        };
        if panel.verifying {
            self.work = None;
        }
        true
    }

    /// Used by both the tools group and the device page. Opening a shortcut
    /// only records a selection. No request runs until the panel is visible.
    pub(crate) fn panel_links(&mut self, ui: &mut Ui, filter: &str, enter: bool) -> bool {
        let mut clicked = None;
        let ready = !self.pairing && self.form.is_none() && self.forget.is_none();
        ui.horizontal_wrapped(|ui| {
            for kind in PANELS.into_iter().filter(|k| k.matches(filter)) {
                let button =
                    egui::Button::new(RichText::new(kind.label()).strong().color(accent(ui)))
                        .min_size(egui::vec2(172., 36.))
                        .corner_radius(9);
                let hit = ui
                    .add_enabled(ready, button)
                    .on_disabled_hover_text("请先完成设备连接设置");
                if hit.clicked() || enter && ready && ui.is_enabled() {
                    clicked = Some(kind);
                    break;
                }
            }
        });
        let Some(kind) = clicked else { return false };
        // Keep the original drill-down and any unsaved inspection settings
        // intact when this transient view is opened from the tools group.
        self.online = Some(Panel::new(kind));
        true
    }

    pub(super) fn online_ui(&mut self, ui: &mut Ui, store: &mut Store, query: &str) {
        let Some(mut panel) = self.online.take() else {
            return;
        };
        if !store.enabled("devices") || self.pairing {
            return;
        }
        let mut close = false;
        let mut pair = false;
        let grants = panel.kind.grants();
        let access = self
            .read
            .as_ref()
            .filter(|_| !self.blocked && !self.revoked)
            .and_then(|keys| self.insights.panel_grants(keys, grants));
        if access != Some(true) {
            panel.cancel();
        }
        if access.is_none()
            && self.read.is_some()
            && !self.blocked
            && !self.revoked
            && self.work.is_none()
            && panel.verify
        {
            panel.verify = false;
            self.refresh(store, ui.ctx());
            panel.verifying = self.work.is_some();
        }
        if let Some(keys) = self.read.as_ref().filter(|_| access == Some(true)) {
            panel.read(ui, store, keys);
        }
        ui.horizontal_wrapped(|ui| {
            if ui.button("‹  返回设备").clicked() {
                close = true;
            }
            title(ui, panel.kind.title());
            if access == Some(true) {
                if panel.task.is_some() {
                    ui.spinner();
                    if ui.button("停止读取").clicked() {
                        panel.cancel();
                        panel.error = Some("读取已停止");
                    }
                } else if ui.button("刷新").clicked() {
                    panel.load = true;
                }
            }
        });
        ui.separator();
        page(ui, ("online-panels", panel.kind), |ui| {
            if self.blocked {
                error(ui, "无法读取本机授权，请检查系统凭据库");
            } else if self.read.is_none() || self.revoked {
                ui.label("请先连接设备监控");
                pair = self.work.is_none() && primary(ui, "连接设备");
            } else if access.is_none() {
                if self.work.is_some() {
                    ui.spinner();
                    ui.label("正在核对设备权限…");
                } else {
                    error(ui, self.problem.unwrap_or("尚未取得设备授权信息"));
                    panel.verify = ui.button("重新核对").clicked();
                }
            } else if access == Some(false) {
                ui.label(match panel.kind {
                    Kind::Fleet => "需要「设备负载」和「巡检与备份记录」授权",
                    Kind::Logan => "需要「NAS 线路与容器」授权",
                });
                pair = self.work.is_none() && primary(ui, "更换授权");
            } else if let Some(problem) = panel.error {
                error(ui, problem);
            } else if let Some(snapshot) = &panel.data {
                view::draw(ui, snapshot, query, !store.is_preview());
            }
        });
        self.online = Some(panel);
        if pair || close {
            self.leave_online();
        }
        if pair {
            self.form = Some(Form::connect(
                self.read.as_ref(),
                self.agent.as_ref(),
                self.report.as_ref(),
            ));
        }
    }
}
