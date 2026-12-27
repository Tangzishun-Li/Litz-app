use super::super::{accent, error, matched, muted, stamp, sub, tile};
use super::api::{Container, Mode, Status};
use egui::{RichText, Ui};
use std::time::Duration;

fn time(t: i64) -> String {
    if t > 0 {
        stamp(t)
    } else {
        "—".into()
    }
}
fn bytes(value: Option<u64>) -> String {
    let Some(n) = value else { return "—".into() };
    if n < 1024 {
        return format!("{n} B");
    }
    let mut f = n as f64;
    for unit in ["KiB", "MiB", "GiB", "TiB", "PiB", "EiB"] {
        f /= 1024.;
        if f < 1024. {
            return format!("{f:.1} {unit}");
        }
    }
    format!("{n} B")
}

fn freshness(ui: &mut Ui, data: &Status, elapsed: Duration) {
    let Some(s) = &data.snapshot else {
        muted(
            ui,
            if data.routes.iter().any(|r| r.online) {
                "尚未收到容器快照，请等待采集完成"
            } else {
                "暂无在线线路，尚未收到容器快照"
            },
        );
        return;
    };
    if data.expired(elapsed.as_secs()) {
        error(ui, "快照已过期，以下为上次采集的读数");
    }
    let age = (data.now - s.captured_at).max(0) as u64 + elapsed.as_secs();
    muted(ui, format!("采集于 {}  ·  {age} 秒前", time(s.captured_at)));
    if s.partial || s.total > s.containers.len() as u64 {
        muted(
            ui,
            format!(
                "仅收到部分数据  ·  已上报 {} / {}，统计仅含已上报容器",
                s.containers.len(),
                s.total
            ),
        );
    }
}

pub(super) fn routes(
    ui: &mut Ui,
    data: &Status,
    elapsed: Duration,
    mode: &mut Mode,
    enabled: bool,
) {
    tile(ui, |ui| {
        sub(ui, &data.name);
        let current = data
            .routes
            .iter()
            .find(|r| r.id == data.selected && r.online);
        let summary = match (&*mode, current) {
            (Mode::Manual(_), None) => "指定线路当前不可用，未切换到其他线路".to_string(),
            (_, None) => "暂无可用快照线路".to_string(),
            (_, Some(r)) => format!("设备快照线路  ·  {}", r.name),
        };
        ui.label(RichText::new(summary).color(accent(ui)).strong());
        muted(
            ui,
            format!(
                "读取于 {}  ·  点线路可手动指定，仅影响本次查看",
                stamp(data.now)
            ),
        );
        if elapsed.as_secs() > 90 {
            error(ui, "线路状态已超过 90 秒，请刷新")
        }
        for r in &data.routes {
            ui.separator();
            ui.horizontal_wrapped(|ui| {
                let manual = Mode::Manual(r.id.clone());
                if ui
                    .add_enabled(
                        enabled,
                        egui::Button::new(&r.name).selected(*mode == manual),
                    )
                    .clicked()
                {
                    *mode = manual;
                }
                if r.local {
                    ui.weak("本地");
                }
                if r.online {
                    ui.colored_label(accent(ui), "在线");
                } else {
                    ui.weak("离线");
                }
                let rtt = if r.rtt_ms == 0 {
                    "未测量".to_string()
                } else {
                    format!("{} ms", r.rtt_ms)
                };
                ui.label(format!("{rtt}  ·  未响应 {:.1}%", r.loss_percent));
                muted(
                    ui,
                    if r.last_seen > 0 {
                        format!("最近连接 {}", stamp(r.last_seen))
                    } else {
                        "尚未连通".into()
                    },
                );
            });
        }
        freshness(ui, data, elapsed);
    });
}

const STATES: &[(&str, &str)] = &[
    ("running", "运行中"),
    ("restarting", "重启中"),
    ("paused", "已暂停"),
    ("exited", "已退出"),
    ("dead", "已失效"),
    ("created", "已创建"),
    ("removing", "移除中"),
    ("stopped", "已停止"),
    ("unknown", "未知"),
];

impl Container {
    fn label(&self) -> &'static str {
        STATES
            .iter()
            .find(|(k, _)| self.state == *k)
            .map_or("未知", |(_, text)| text)
    }
    pub(super) fn attention(&self) -> bool {
        self.health.as_deref() == Some("unhealthy")
            || matches!(self.state.as_str(), "restarting" | "dead")
            || self.label() == "未知"
    }
    fn health_text(&self) -> &'static str {
        match self.health.as_deref() {
            Some("healthy") => "健康",
            Some("unhealthy") => "不健康",
            Some("starting") => "检查中",
            Some("none") => "未配置",
            None => "—",
            _ => "未知",
        }
    }
    fn cpu_text(&self) -> String {
        self.cpu.map_or_else(|| "—".into(), |v| format!("{v:.1}%"))
    }
    fn line(&self, ui: &mut Ui) {
        let state = format!("{}  ·  {}", self.label(), self.health_text());
        if self.attention() {
            error(ui, &state)
        } else {
            ui.label(state);
        }
        muted(
            ui,
            format!(
                "CPU {}    内存 {} / {}",
                self.cpu_text(),
                bytes(self.memory),
                bytes(self.memory_limit)
            ),
        );
    }
}

#[derive(Clone, Copy, Default, PartialEq)]
pub(super) enum Filter {
    #[default]
    All,
    Attention,
    Inactive,
    State(&'static str),
}
impl Filter {
    pub(super) fn matches(self, c: &Container) -> bool {
        match self {
            Self::All => true,
            Self::Attention => c.attention(),
            Self::Inactive => c.state != "running",
            Self::State("unknown") => c.label() == "未知",
            Self::State(k) => c.state == k,
        }
    }
}

pub(super) fn list(
    ui: &mut Ui,
    data: &Status,
    query: &mut String,
    filter: &mut Filter,
) -> Option<String> {
    let s = data.snapshot.as_ref()?;
    let mut open = None;
    sub(ui, "Docker 容器");
    let mut field = egui::TextEdit::singleline(query)
        .desired_width(f32::INFINITY)
        .hint_text("搜索容器名")
        .char_limit(128)
        .show(ui);
    field.state.clear_undoer();
    field.state.store(ui.ctx(), field.response.id);
    ui.horizontal_wrapped(|ui| {
        let mut option = |key: Filter, name: &str, always: bool| {
            let n = s.containers.iter().filter(|c| key.matches(c)).count();
            if always || n > 0 || *filter == key {
                ui.selectable_value(filter, key, format!("{name} {n}"));
            }
        };
        option(Filter::All, "全部", true);
        option(Filter::State("running"), "运行中", true);
        option(Filter::Attention, "需关注", true);
        option(Filter::Inactive, "未运行", true);
        for &(state, name) in &STATES[1..] {
            option(Filter::State(state), name, false);
        }
    });
    let mut any = false;
    for c in s
        .containers
        .iter()
        .filter(|c| filter.matches(c) && matched(query, &c.name))
    {
        any = true;
        ui.push_id(&c.name, |ui| {
            tile(ui, |ui| {
                ui.horizontal_wrapped(|ui| {
                    if ui.link(RichText::new(&c.name).strong()).clicked() {
                        open = Some(c.name.clone());
                    }
                    c.line(ui);
                });
            });
        });
    }
    if !any {
        muted(
            ui,
            if s.containers.is_empty() {
                "本次快照未列出容器"
            } else {
                "没有符合当前条件的容器"
            },
        );
    }
    open
}

pub(super) fn detail(ui: &mut Ui, data: &Status, elapsed: Duration, name: &str) {
    freshness(ui, data, elapsed);
    let Some(c) = data
        .snapshot
        .as_ref()
        .and_then(|s| s.containers.iter().find(|c| c.name == name))
    else {
        muted(ui, "本次快照中没有此容器");
        return;
    };
    tile(ui, |ui| {
        sub(ui, &c.name);
        c.line(ui);
        ui.separator();
        ui.label(format!("启动时间    {}", time(c.started_at.unwrap_or(0))));
        ui.label(format!(
            "重启次数    {}",
            c.restarts.map_or_else(|| "—".into(), |n| n.to_string())
        ));
        ui.label(format!("累计接收    {}", bytes(c.rx)));
        ui.label(format!("累计发送    {}", bytes(c.tx)));
        muted(
            ui,
            "流量从本次启动起累计。多核 CPU 可超过 100%，横线表示尚无读数。",
        );
    });
}
