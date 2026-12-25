use super::{
    accent, error, field, grid, json_box, load, matched, muted, net, now, page, primary, save,
    stamp, sub, summary, tile, title,
    traffic::{self, volume, Agent, Owned, Usage},
    valid_text, Context, Job, Result, Store,
};
use chrono::{Local, NaiveDate};
use egui::{RichText, Ui};
use serde::{Deserialize, Serialize};
use std::{
    collections::{HashSet, VecDeque},
    time::{Duration, Instant},
};

const KEY: &str = "nodes.plan.v1";

#[derive(Clone, Default, Serialize, Deserialize)]
struct Data {
    plans: Vec<Plan>,
    owned: Vec<Owned>,
}

#[derive(Clone, Default, Serialize, Deserialize)]
struct Plan {
    label: String,
    link: String,
    client: Agent,
    lead: u8,
    until: String,
    checked: Option<i64>,
    usage: Usage,
}

fn date_end(date: &str) -> Option<i64> {
    Some(
        date.parse::<NaiveDate>()
            .ok()?
            .and_hms_opt(23, 59, 59)?
            .and_local_timezone(Local)
            .latest()?
            .timestamp(),
    )
}

impl Plan {
    fn expires(&self) -> Option<i64> {
        date_end(&self.until).or(self.usage.expire)
    }

    fn due(&self, time: i64) -> bool {
        self.expires()
            .is_some_and(|end| end > 0 && end - time <= i64::from(self.lead) * 86400)
    }

    fn hint(&self, time: i64) -> String {
        match self.expires() {
            None => "期限未知".into(),
            Some(0) => "无固定期限".into(),
            Some(end) if end <= time => format!("已到期 · {}", stamp(end)),
            Some(end) if self.due(time) => format!("即将到期 · {}", stamp(end)),
            Some(end) => format!("到期 · {}", stamp(end)),
        }
    }

    fn draw(&self, ui: &mut Ui, time: i64) {
        sub(ui, &self.label);
        let usage = &self.usage;
        let remaining = if usage.total == Some(0) {
            "不限流量".into()
        } else {
            volume(usage.remaining())
        };
        ui.horizontal_wrapped(|ui| {
            if let Some(pct) = usage.percent() {
                ring(ui, pct);
            }
            ui.vertical(|ui| {
                muted(ui, "剩余");
                ui.label(RichText::new(remaining).size(22.).strong());
                if usage.total.is_some_and(|n| n != 0) {
                    muted(ui, format!("共 {}", volume(usage.total)));
                }
            });
        });
        ui.horizontal_wrapped(|ui| {
            ui.label(format!("上行  {}", volume(usage.upload)));
            ui.label(format!("下行  {}", volume(usage.download)));
        });
        if self.due(time) {
            error(ui, &self.hint(time));
        } else {
            ui.label(self.hint(time));
        }
        muted(
            ui,
            self.checked.map_or_else(
                || {
                    if self.link.is_empty() {
                        "仅记录到期日".into()
                    } else {
                        "尚未查询".into()
                    }
                },
                |at| format!("上次查询  {}", stamp(at)),
            ),
        );
    }
}

fn ring(ui: &mut Ui, pct: f64) {
    let (rect, _) = ui.allocate_exact_size(egui::vec2(86., 82.), egui::Sense::hover());
    let painter = ui.painter_at(rect);
    let text = ui.visuals().text_color();
    let center = rect.center();
    for i in 0..36 {
        let angle = (132.0 + 276.0 * i as f32 / 35.).to_radians();
        let direction = egui::Vec2::angled(angle);
        let color = if i as f64 >= pct * 0.36 {
            text.gamma_multiply(0.14)
        } else if pct < 15. {
            ui.visuals().error_fg_color
        } else {
            accent(ui)
        };
        painter.line_segment(
            [
                center + direction * if i % 5 == 0 { 29. } else { 32. },
                center + direction * 39.,
            ],
            (2.5, color),
        );
    }
    painter.text(
        center,
        egui::Align2::CENTER_CENTER,
        format!("{pct:.0}%"),
        egui::FontId::proportional(17.),
        text,
    );
}

struct Edit {
    index: Option<usize>,
    plan: Plan,
    new_link: String,
    remove_link: bool,
}

impl Edit {
    fn new(index: Option<usize>, items: &[Plan]) -> Self {
        let plan = index.map(|i| items[i].clone()).unwrap_or_else(|| Plan {
            lead: 3,
            ..Plan::default()
        });
        Self {
            index,
            plan,
            new_link: String::new(),
            remove_link: false,
        }
    }

    fn finish(&self, items: &[Plan]) -> Result<Plan> {
        let mut plan = self.plan.clone();
        plan.label = plan.label.trim().to_owned();
        if !valid_text(&plan.label, 40) || plan.label.contains("://") {
            return Err("请填写简短别名，不要将地址填入名称");
        }
        if !plan.until.is_empty() && date_end(&plan.until).is_none() {
            return Err("请用 YYYY-MM-DD 填写有效到期日");
        }
        if self.remove_link || !self.new_link.trim().is_empty() {
            let link = if self.remove_link {
                String::new()
            } else {
                net::https(self.new_link.trim())
                    .ok_or("需要不含账号及片段的 HTTPS 订阅地址")?
                    .to_string()
            };
            if link != plan.link {
                plan.checked = None;
                plan.usage = Usage::default();
                plan.link = link;
            }
        }
        if plan.link.is_empty() && plan.until.is_empty() {
            return Err("请填写订阅地址或手动到期日");
        }
        if items.iter().enumerate().any(|(i, p)| {
            self.index != Some(i)
                && (p.label == plan.label || (!plan.link.is_empty() && p.link == plan.link))
        }) {
            return Err("已有相同的套餐名称或订阅地址");
        }
        if self.index.is_none() && items.len() >= 100 {
            return Err("最多保存 100 个套餐");
        }
        Ok(plan)
    }

    fn ui(&mut self, ui: &mut Ui) -> bool {
        sub(
            ui,
            if self.index.is_some() {
                "编辑套餐"
            } else {
                "添加套餐"
            },
        );
        field(ui, &mut self.plan.label, "套餐别名", 40, false);
        if !self.plan.link.is_empty() {
            ui.checkbox(&mut self.remove_link, "移除原链接和用量，仅记录到期日");
        } else {
            ui.checkbox(&mut self.remove_link, "仅记录到期日");
        }
        if !self.remove_link {
            field(
                ui,
                &mut self.new_link,
                if self.plan.link.is_empty() {
                    "HTTPS 订阅地址，可留空"
                } else {
                    "新地址，留空保留原链接"
                },
                3000,
                true,
            );
            let url = if self.new_link.trim().is_empty() {
                &self.plan.link
            } else {
                self.new_link.trim()
            };
            if let Some(addr) = net::https(url) {
                muted(
                    ui,
                    format!(
                        "本机直连  {}  ·  仅读流量响应头",
                        addr.origin().ascii_serialization()
                    ),
                );
            }
            ui.horizontal_wrapped(|ui| {
                ui.selectable_value(&mut self.plan.client, Agent::Clash, "Clash 兼容");
                ui.selectable_value(&mut self.plan.client, Agent::Standard, "标准");
                ui.selectable_value(&mut self.plan.client, Agent::SingBox, "sing-box 兼容");
            });
        }
        field(ui, &mut self.plan.until, "到期日 · YYYY-MM-DD", 10, false);
        ui.add(egui::Slider::new(&mut self.plan.lead, 0..=30).text("提前提醒天数"));
        muted(
            ui,
            "手动日期优先于服务商，提醒在 Litz 运行时显示。保存后不立即查询。",
        );
        primary(ui, "保存套餐")
    }
}

#[derive(Default)]
pub struct Nodes {
    loaded: bool,
    blocked: bool,
    data: Data,
    edit: Option<Edit>,
    import: Option<String>,
    delete: Option<usize>,
    queue: VecDeque<usize>,
    pending: Option<Job<Usage>>,
    active: Option<usize>,
    failed: HashSet<usize>,
    alerts: HashSet<(String, i64, bool)>,
    auto: bool,
    next: Option<Instant>,
    problem: Option<&'static str>,
}

enum Action {
    Query(usize),
    Edit(usize),
    Remove(usize),
    Delete(usize),
    Cancel,
    Pin(usize),
}

#[derive(Clone, Copy)]
enum Setup {
    Plan,
    Reminder,
    Snapshot,
}

impl Setup {
    fn card(self, ui: &mut Ui, wide: bool) -> bool {
        use super::{guide, Mark};
        let (icon, name, source, detail, button) = match self {
            Self::Plan => (
                Mark::Meter,
                "套餐流量",
                "填写 HTTPS 订阅地址",
                "查询剩余流量和到期日",
                "添加套餐",
            ),
            Self::Reminder => (
                Mark::Calendar,
                "到期提醒",
                "填写套餐名称和到期日",
                "Litz 运行时会提前提醒",
                "记录到期日",
            ),
            Self::Snapshot => (
                Mark::Server,
                "自有节点",
                "粘贴 v1 流量快照",
                "查看日用量、月累计和收发速率",
                "导入节点快照",
            ),
        };
        let mut clicked = false;
        tile(ui, |ui| {
            if wide {
                ui.vertical_centered(|ui| {
                    self.illustration(ui);
                    ui.label(RichText::new(name).size(20.).strong());
                    ui.label(RichText::new(format!("{source}\n{detail}")).size(15.));
                });
                ui.add_space(8.);
            } else {
                guide(ui, icon, name, &format!("{source}，{detail}。"));
            }
            let mut action = egui::Button::new(button);
            if matches!(self, Self::Plan) {
                action =
                    egui::Button::new(RichText::new(button).strong().color(egui::Color32::WHITE))
                        .fill(egui::Color32::from_rgb(16, 121, 105));
            }
            clicked = ui.add_sized([ui.available_width(), 38.], action).clicked();
        });
        clicked
    }

    // These are symbols for setup paths, never sample traffic readings.
    fn illustration(self, ui: &mut Ui) {
        use egui::{vec2, Color32, Rect, StrokeKind};
        let (rect, _) =
            ui.allocate_exact_size(vec2(ui.available_width(), 96.), egui::Sense::hover());
        let p = ui.painter_at(rect);
        let ink = match (self, ui.visuals().dark_mode) {
            (Self::Plan, _) => accent(ui),
            (Self::Reminder, false) => Color32::from_rgb(44, 102, 167),
            (Self::Reminder, true) => Color32::from_rgb(139, 197, 255),
            (Self::Snapshot, false) => Color32::from_rgb(119, 83, 161),
            (Self::Snapshot, true) => Color32::from_rgb(204, 174, 253),
        };
        let c = rect.center();
        let at = |x, y| c + vec2(x, y);
        let stroke = egui::Stroke::new(2.5_f32, ink);
        let line = |a, b| p.line_segment([a, b], stroke);
        p.rect_filled(rect, 12., ink.gamma_multiply(0.07));
        p.circle_filled(c, 36., ink.gamma_multiply(0.09));
        match self {
            Self::Plan => {
                p.circle_stroke(c, 20., stroke);
                line(at(0., -20.), c);
                line(c, at(16., 12.));
                p.add(egui::Shape::convex_polygon(
                    vec![
                        c,
                        at(0., -20.),
                        at(12., -16.),
                        at(19., -6.),
                        at(19., 6.),
                        at(16., 12.),
                    ],
                    ink.gamma_multiply(0.35),
                    egui::Stroke::NONE,
                ));
            }
            Self::Reminder => {
                p.rect_stroke(
                    Rect::from_center_size(at(0., 2.), vec2(40., 36.)),
                    6.,
                    stroke,
                    StrokeKind::Middle,
                );
                for x in [-10., 10.] {
                    line(at(x, -21.), at(x, -12.));
                }
                line(at(-20., -6.), at(20., -6.));
                p.line(vec![at(-8., 6.), at(-2., 12.), at(9., 1.)], stroke);
            }
            Self::Snapshot => {
                for y in [-11., 11.] {
                    p.rect_stroke(
                        Rect::from_center_size(at(0., y), vec2(44., 16.)),
                        5.,
                        stroke,
                        StrokeKind::Middle,
                    );
                    p.circle_filled(at(-13., y), 2.5, ink);
                    line(at(3., y), at(14., y));
                }
            }
        }
    }
}

fn setup_choices(ui: &mut Ui) -> Option<Setup> {
    let paths = [Setup::Plan, Setup::Reminder, Setup::Snapshot];
    let mut selected = None;
    if ui.available_width() >= 820. {
        ui.columns(3, |cols| {
            for (col, path) in cols.iter_mut().zip(paths) {
                if path.card(col, true) {
                    selected = Some(path);
                }
            }
        });
    } else {
        for path in paths {
            if path.card(ui, false) {
                selected = Some(path);
            }
        }
    }
    muted(
        ui,
        "订阅链接只在本机加密保存。查询时由本机直连服务商，仅读取流量和到期信息。",
    );
    selected
}

impl Nodes {
    pub(crate) fn renewals(&self) -> Vec<(&'static str, String, Option<NaiveDate>)> {
        self.data
            .plans
            .iter()
            .map(|plan| {
                let day = plan
                    .expires()
                    .filter(|&at| at > 0)
                    .and_then(|at| chrono::DateTime::from_timestamp(at, 0))
                    .map(|at| at.with_timezone(&Local).date_naive());
                ("节点", plan.label.clone(), day)
            })
            .chain(
                self.data
                    .owned
                    .iter()
                    .map(|item| ("设备", item.label.clone(), None)),
            )
            .collect()
    }

    pub fn back(&mut self) -> bool {
        self.edit.take().is_some() || self.import.take().is_some() || self.delete.take().is_some()
    }

    pub fn deactivate(&mut self, _: &mut Context<'_>) {
        *self = Self::default();
    }

    fn commit(&mut self, store: &mut Store, data: Data) -> Result<()> {
        save(store, KEY, Some(&data))?;
        self.data = data;
        Ok(())
    }

    fn save_plan(&mut self, store: &mut Store) -> Result<()> {
        let Some(editor) = &self.edit else {
            return Ok(());
        };
        let mut data = self.data.clone();
        let plan = editor.finish(&data.plans)?;
        if let Some(i) = editor.index {
            data.plans[i] = plan;
        } else {
            data.plans.push(plan);
        }
        self.commit(store, data)?;
        self.edit = None;
        self.failed.clear();
        Ok(())
    }

    fn apply_owned(&mut self, store: &mut Store) -> Result<()> {
        let Some(raw) = &self.import else {
            return Ok(());
        };
        let owned = Owned::import(raw, now())?;
        if owned.iter().any(|n| {
            self.data
                .owned
                .iter()
                .any(|old| old.id == n.id && old.at > n.at)
        }) {
            return Err("快照中包含早于本地采样的节点，已保留本机记录");
        }
        self.commit(
            store,
            Data {
                owned,
                plans: self.data.plans.clone(),
            },
        )?;
        self.import = None;
        Ok(())
    }

    fn browse(&self) -> bool {
        self.edit.is_none() && self.import.is_none() && self.delete.is_none()
    }
    fn busy(&self) -> bool {
        self.pending.is_some() || !self.queue.is_empty()
    }

    fn refresh_all(&mut self) {
        self.queue = self
            .data
            .plans
            .iter()
            .enumerate()
            .filter_map(|(i, p)| (!p.link.is_empty()).then_some(i))
            .collect();
        self.next = Some(Instant::now() + Duration::from_secs(1800));
        self.problem = None;
    }

    fn handle(&mut self, store: &mut Store, action: Action) -> Result<()> {
        match action {
            Action::Query(i) => self.queue.push_back(i),
            Action::Edit(i) => self.edit = Some(Edit::new(Some(i), &self.data.plans)),
            Action::Remove(i) => self.delete = Some(i),
            Action::Cancel => self.delete = None,
            Action::Pin(i) | Action::Delete(i) => {
                let mut data = self.data.clone();
                let plan = data.plans.remove(i);
                if matches!(action, Action::Pin(_)) {
                    data.plans.insert(0, plan);
                }
                self.commit(store, data)?;
                self.failed.clear();
                self.delete = None;
            }
        }
        Ok(())
    }

    pub fn tick(&mut self, ctx: &egui::Context, cx: &mut Context<'_>) {
        if !self.loaded {
            self.loaded = true;
            match load(cx.store, KEY) {
                Ok(data) => self.data = data.unwrap_or_default(),
                Err(msg) => {
                    self.blocked = true;
                    self.problem = Some(msg);
                }
            }
        }
        if let (Some(i), Some(done)) = (self.active, Job::poll(&mut self.pending)) {
            self.active = None;
            match done {
                Ok(usage) => {
                    let mut data = self.data.clone();
                    data.plans[i].usage = usage;
                    data.plans[i].checked = Some(now());
                    if let Err(e) = self.commit(cx.store, data) {
                        self.problem = Some(e);
                        self.auto = false;
                        self.queue.clear();
                    } else {
                        self.failed.remove(&i);
                    }
                }
                Err(e) => {
                    self.failed.insert(i);
                    self.problem = Some(e);
                }
            }
        }
        if self.auto
            && self.browse()
            && !self.busy()
            && self.next.is_none_or(|at| at <= Instant::now())
        {
            self.refresh_all();
        }
        if self.pending.is_none() {
            if let Some(i) = self.queue.pop_front() {
                let plan = &self.data.plans[i];
                let (link, client) = (plan.link.clone(), plan.client);
                self.active = Some(i);
                self.pending = Some(Job::network(cx.store, ctx, async move {
                    traffic::fetch(&link, client).await
                }));
            }
        }
        let time = now();
        let active = self.data.owned.iter().filter(|n| n.fresh(time)).count();
        let due: Vec<_> = self.data.plans.iter().filter(|p| p.due(time)).collect();
        let details = if !due.is_empty() {
            format!("{} 项临近到期或已到期", due.len())
        } else if active > 0 {
            format!("{active} 个自有节点有新采样")
        } else {
            if self.data.plans.is_empty() && !self.data.owned.is_empty() {
                "请更新流量快照".into()
            } else {
                "查看流量与到期提醒".into()
            }
        };
        summary(
            cx.store,
            "nodes",
            if !self.data.plans.is_empty() {
                format!("{} 个套餐", self.data.plans.len())
            } else if !self.data.owned.is_empty() {
                format!("{} 个自有节点", self.data.owned.len())
            } else {
                "添加订阅或到期日".into()
            },
            details.clone(),
        );
        if !due.is_empty() && cx.notice.is_none() {
            let mut notify = false;
            for plan in due {
                let end = plan.expires().unwrap_or_default();
                notify |= self.alerts.insert((plan.label.clone(), end, end <= time));
            }
            if notify {
                cx.notice = Some(format!("节点管理 · {details}"));
            }
        }
        if self.auto || self.busy() || active > 0 || !self.data.plans.is_empty() {
            ctx.request_repaint_after(Duration::from_secs(if self.busy() || active > 0 {
                1
            } else {
                30
            }));
        }
    }

    fn owned(&self, ui: &mut Ui, query: &str) {
        let time = now();
        let max = self
            .data
            .owned
            .iter()
            .filter(|node| node.fresh(time))
            .map(Owned::total)
            .max()
            .unwrap_or(1)
            .max(1);
        let rows: Vec<_> = self
            .data
            .owned
            .iter()
            .filter(|node| matched(query, &node.label))
            .collect();
        if rows.is_empty() {
            return;
        }
        sub(ui, "自有节点 · 导入采样");
        grid(ui, &rows, |ui, _, n| {
            sub(ui, &n.label);
            muted(ui, format!("采样  {}", stamp(n.at)));
            if !n.fresh(time) {
                muted(ui, "采样已过期，请更新快照");
                return;
            }
            ui.label(
                RichText::new(format!("今日  {}", volume(Some(n.total()))))
                    .size(21.)
                    .color(accent(ui)),
            );
            ui.add(
                egui::ProgressBar::new(n.total() as f32 / max as f32)
                    .desired_height(6.)
                    .fill(accent(ui)),
            );
            ui.label(format!(
                "上行 {}   下行 {}",
                volume(Some(n.upload)),
                volume(Some(n.download))
            ));
            ui.collapsing("本月与速率", |ui| {
                ui.label(format!(
                    "月上行 {}   月下行 {}",
                    volume(n.month_upload),
                    volume(n.month_download)
                ));
                let rate = |n: Option<u64>| {
                    n.map_or_else(|| "未提供".into(), |x| format!("{}/s", volume(Some(x))))
                };
                ui.label(format!("接收 {}   发送 {}", rate(n.rx), rate(n.tx)));
                ui.label(format!(
                    "今日活跃账号  {}",
                    n.users.map_or_else(|| "未提供".into(), |n| n.to_string())
                ));
            });
        });
    }

    pub fn ui(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        page(
            ui,
            ("nodes", self.edit.is_some(), self.import.is_some()),
            |ui| {
                ui.horizontal_wrapped(|ui| {
                    title(ui, "节点管理");
                    if self.busy() {
                        ui.spinner();
                        if ui.button("停止查询").clicked() {
                            self.queue.clear();
                            self.pending = None;
                            self.active = None;
                            self.auto = false;
                        }
                    } else if !self.blocked
                        && self.browse()
                        && (!self.data.plans.is_empty() || !self.data.owned.is_empty())
                    {
                        if primary(ui, "添加套餐") {
                            self.edit = Some(Edit::new(None, &self.data.plans));
                            self.problem = None;
                        }
                        if ui.button("导入自有节点").clicked() {
                            self.import = Some(String::new());
                            self.problem = None;
                        }
                        if self.data.plans.iter().any(|p| !p.link.is_empty()) {
                            if ui.button("全部查询").clicked() {
                                self.refresh_all();
                                ui.ctx().request_repaint();
                            }
                            ui.checkbox(&mut self.auto, "本次每 30 分钟查询");
                        }
                    }
                });
                if let Some(msg) = self.problem {
                    error(ui, msg);
                }
                if self.blocked {
                    return;
                }
                if self.edit.is_some() || self.import.is_some() {
                    tile(ui, |ui| {
                        if let Some(edit) = &mut self.edit {
                            if edit.ui(ui) {
                                self.problem = self.save_plan(cx.store).err();
                            }
                        } else if let Some(text) = &mut self.import {
                            sub(ui, "自有节点快照");
                            muted(ui, "手机签名接口不接受桌面只读授权。可导入 v1 流量 JSON，按北京时间跨日或超过 5 分钟后隐藏用量。");
                            json_box(ui, text, "粘贴含 version 和 nodes 的快照");
                            if primary(ui, "替换自有节点快照") {
                                self.problem = self.apply_owned(cx.store).err();
                            }
                        }
                        if ui.button("取消").clicked() {
                            self.back();
                            self.problem = None;
                        }
                    });
                    return;
                }
                if self.data.plans.is_empty() && self.data.owned.is_empty() {
                    if let Some(path) = setup_choices(ui) {
                        match path {
                            Setup::Plan | Setup::Reminder => {
                                let mut edit = Edit::new(None, &self.data.plans);
                                edit.remove_link = matches!(path, Setup::Reminder);
                                self.edit = Some(edit);
                            }
                            Setup::Snapshot => self.import = Some(String::new()),
                        }
                        self.problem = None;
                    }
                    return;
                }
                self.owned(ui, cx.query);
                let rows: Vec<_> = self
                    .data
                    .plans
                    .iter()
                    .enumerate()
                    .filter(|(_, p)| matched(cx.query, &p.label))
                    .collect();
                if self.data.plans.is_empty() {
                    return;
                }
                if rows.is_empty() {
                    muted(ui, "没有匹配的套餐");
                } else {
                    sub(ui, format!("服务商套餐  {}", rows.len()));
                }
                let mut action = None;
                grid(ui, &rows, |ui, _, &(i, p)| {
                    p.draw(ui, now());
                    if self.failed.contains(&i) {
                        error(ui, "本次查询失败，保留上次记录");
                    }
                    if self.active == Some(i) {
                        ui.spinner();
                    }
                    if self.delete == Some(i) {
                        ui.label("删除本机链接与用量记录？");
                        ui.horizontal_wrapped(|ui| {
                            if ui.button("确认删除").clicked() {
                                action = Some(Action::Delete(i));
                            }
                            if ui.button("取消").clicked() {
                                action = Some(Action::Cancel);
                            }
                        });
                    } else if self.browse() && !self.busy() {
                        ui.horizontal_wrapped(|ui| {
                            if !p.link.is_empty() && ui.button("查询").clicked() {
                                action = Some(Action::Query(i));
                            }
                            if ui.button("编辑").clicked() {
                                action = Some(Action::Edit(i));
                            }
                            if i > 0 && ui.button("置顶").clicked() {
                                action = Some(Action::Pin(i));
                            }
                            if ui.button("删除").clicked() {
                                action = Some(Action::Remove(i));
                            }
                        });
                    }
                });
                if let Some(act) = action {
                    self.problem = self.handle(cx.store, act).err();
                    ui.ctx().request_repaint();
                }
            },
        );
    }
}

#[cfg(test)]
mod tests {
    use super::super::tests::{context, layout, ui_context};
    use super::*;

    #[test]
    fn offline_plans_and_links_have_separate_lifetimes() {
        let mut edit = Edit::new(None, &[]);
        edit.plan.label = "合成".into();
        edit.plan.until = "2030-05-02".into();
        let mut plan = edit.finish(&[]).unwrap();
        let end = date_end("2030-05-02").unwrap();
        assert!(plan.link.is_empty());
        assert!(plan.due(end - 3 * 86400));
        assert!(!plan.due(end - 4 * 86400));
        edit.new_link = "https://fixture.invalid/plan".into();
        assert!(edit.finish(&[plan.clone()]).is_err());
        plan.link = "https://fixture.invalid/old".into();
        plan.checked = Some(1);
        plan.usage.total = Some(128);
        let plans = [plan];
        let mut editor = Edit::new(Some(0), &plans);
        assert_eq!(editor.finish(&plans).unwrap().usage.total, Some(128));
        editor.new_link = "https://fixture.invalid/other".into();
        let replaced = editor.finish(&plans).unwrap();
        assert!(replaced.checked.is_none() && replaced.usage.total.is_none());
        editor.remove_link = true;
        assert!(editor.finish(&plans).unwrap().link.is_empty());
    }

    #[test]
    fn private_links_never_enter_summaries_and_deactivate_cancels_queued_work() {
        let mut store = Store::memory();
        let mut cx = context(&mut store);
        let ctx = egui::Context::default();
        let mut page = Nodes::default();
        page.tick(&ctx, &mut cx);
        let plan = Plan {
            label: "测试".into(),
            link: "https://fixture.invalid/secret".into(),
            ..Plan::default()
        };
        page.commit(
            cx.store,
            Data {
                plans: vec![plan],
                ..Data::default()
            },
        )
        .unwrap();
        page.refresh_all();
        assert_eq!(page.queue.len(), 1);
        page.deactivate(&mut cx);
        page.tick(&ctx, &mut cx);
        assert_eq!(page.data.plans.len(), 1);
        assert!(!page.busy() && !page.auto);
        assert!(cx.store.pending().is_empty());
        assert!(!cx.store.get_summary("nodes").unwrap().1.contains("secret"));
        page.handle(cx.store, Action::Delete(0)).unwrap();
        assert!(!cx.store.secret(KEY).unwrap().contains("secret"));
    }

    #[test]
    fn populated_plans_and_editors_fit() {
        let mut store = Store::memory();
        let mut cx = context(&mut store);
        let ctx = ui_context();
        let mut page = Nodes::default();
        page.tick(&ctx, &mut cx);
        for index in 0..3 {
            page.data.plans.push(Plan {
                label: format!("用于宽屏和窄屏测试的长名称 · {index}"),
                link: "https://fixture.invalid/plan".into(),
                usage: Usage {
                    total: Some(2000000000),
                    upload: Some(50),
                    download: Some(10000),
                    expire: Some(1893456000),
                },
                ..Default::default()
            });
        }
        for width in [330., 680., 1120.] {
            layout(&ctx, width, |ui| page.ui(ui, &mut cx));
            page.edit = Some(Edit::new(Some(0), &page.data.plans));
            layout(&ctx, width, |ui| page.ui(ui, &mut cx));
            assert!(page.back());
        }
    }
}
