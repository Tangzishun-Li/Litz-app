//! Inspect a bound account playlist against an actual receiver inventory.
//! No media or paths pass through the desktop and no write is retried automatically.
use super::{
    netease_cloud::{hex, request},
    views::*,
    work::{Job, Outcome},
    *,
};
use crate::pages::devices;
use egui::{RichText, Ui};
use serde_json::{json, Value};

mod selection;
use selection::{Item, Selection};

const INVALID: &str = "没有取得完整的核对结果，请更新音乐服务或重新扫描。";

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct Status {
    revision: String,
    state: String,
    queue_paused: bool,
    #[serde(default)]
    selective: bool,
    catalog: Catalog,
    #[serde(default)]
    issue: String,
    #[serde(default)]
    added: usize,
    #[serde(default)]
    pending: usize,
    audit: Option<Audit>,
}

#[derive(Deserialize)]
struct Catalog {
    capable: bool,
    online: bool,
    state: String,
    updated: i64,
    skipped: usize,
    truncated: bool,
    received: usize,
    usable: bool,
}

impl Catalog {
    fn running(&self) -> bool {
        matches!(self.state.as_str(), "pending" | "scanning")
    }

    fn message(&self) -> String {
        if self.running() {
            return if self.state == "pending" {
                "已请求扫描，等待飞牛接收端响应…".into()
            } else {
                format!("飞牛扫描中，已收到 {} 条文件记录…", self.received)
            };
        }
        if !self.capable {
            "请确认飞牛接收端已配对，并更新到支持文件扫描的版本。".into()
        } else if !self.online {
            "飞牛接收端离线。请先恢复连接，再刷新状态。".into()
        } else if self.usable {
            let minutes = (now_ms() / 1000).saturating_sub(self.updated).max(0) / 60;
            if minutes < 1 {
                "刚刚完成了完整扫描。".into()
            } else {
                format!("最近一次完整扫描在 {minutes} 分钟前。")
            }
        } else if self.state == "failed" {
            "上次扫描失败，请检查飞牛接收端的目录权限后重新扫描。".into()
        } else if self.skipped > 0 || self.truncated {
            format!(
                "清单不完整，跳过 {} 项或达到扫描上限。请检查目录后重新扫描。",
                self.skipped
            )
        } else {
            "需要最近 30 分钟内的完整文件清单。只有扫描后才能判断缺了哪些歌。".into()
        }
    }
}

#[derive(Deserialize)]
struct Audit {
    total: usize,
    found: usize,
    queued: usize,
    missing: usize,
    failed: usize,
    removed: usize,
    manual: usize,
    verify: usize,
    deferred: usize,
    examples: Vec<Example>,
    #[serde(default)]
    items: Vec<Item>,
    proof: String,
}

#[derive(Deserialize)]
struct Example {
    name: String,
    artist: String,
    reason: String,
}

impl Audit {
    fn fill(&self) -> usize {
        self.missing + self.failed + self.removed
    }

    fn valid(&self) -> bool {
        let groups = [
            self.found,
            self.queued,
            self.missing,
            self.failed,
            self.removed,
            self.manual,
            self.verify,
            self.deferred,
        ];
        (1..=3000).contains(&self.total)
            && groups.iter().all(|&n| n <= self.total)
            && groups.iter().sum::<usize>() == self.total
            && self.examples.len() <= 6
            && self
                .examples
                .iter()
                .all(|e| e.name.chars().count() <= 80 && e.artist.chars().count() <= 64)
            && (self.proof.is_empty() || hex(&self.proof, 32))
            && (self.items.is_empty() || self.valid_items(groups))
    }
}

fn decode(bytes: &[u8]) -> Outcome<Status> {
    let status: Status = serde_json::from_slice(bytes).map_err(|_| INVALID)?;
    let c = &status.catalog;
    if !hex(&status.revision, 32)
        || !matches!(status.state.as_str(), "off" | "active" | "paused")
        || (c.usable && (c.state != "idle" || c.skipped != 0 || c.truncated || c.updated <= 0))
        || status.audit.as_ref().is_some_and(|a| !a.valid())
    {
        return Err(INVALID);
    }
    Ok(status)
}

#[derive(Copy, Clone, Debug, PartialEq, Eq, Default)]
enum Action {
    #[default]
    State,
    Scan,
    Inspect,
    InspectAll,
    Repair,
    RepairSelected,
    Start,
    Pause,
    Resume,
}
impl Action {
    fn code(self) -> &'static str {
        match self {
            Self::State => "state",
            Self::Scan => "scan",
            Self::Inspect | Self::InspectAll => "inspect",
            Self::Repair => "repair",
            Self::RepairSelected => "repair_selected",
            Self::Start => "start",
            Self::Pause => "pause",
            Self::Resume => "resume",
        }
    }
}

impl Status {
    fn safe_audit(&self) -> Option<&Audit> {
        self.audit
            .as_ref()
            .filter(|_| self.catalog.usable && self.issue.is_empty())
    }
    fn repair(&self) -> Option<&Audit> {
        self.safe_audit().filter(|a| {
            self.state != "paused"
                && !self.queue_paused
                && self.catalog.online
                && self.catalog.capable
                && a.fill() > 0
                && hex(&a.proof, 32)
        })
    }
}

fn command(
    action: Action,
    status: Option<&Status>,
    scope: &str,
    key: &str,
    selection: &Selection,
) -> Outcome<Value> {
    if !hex(scope, 32) || !hex(key, 24) {
        return Err(INVALID);
    }
    let mut data = json!({"op":"backup","action":action.code(),"scope":scope,"key":key});
    if action != Action::State {
        let s = status.ok_or(INVALID)?;
        data["revision"] = json!(s.revision);
        if action == Action::Inspect && s.selective {
            data["selective"] = json!(true);
        }
        if matches!(action, Action::Repair | Action::RepairSelected) {
            let audit = s.repair().ok_or(INVALID)?;
            if (action == Action::Repair) != audit.items.is_empty() {
                return Err(INVALID);
            }
            data["proof"] = json!(audit.proof);
        }
        if action == Action::RepairSelected {
            data["keys"] = json!(selection.keys(s)?);
        }
    }
    Ok(data)
}

#[derive(Default)]
pub(super) struct Panel {
    job: Option<Job<Status>>,
    last: Action,
    status: Option<Status>,
    issue: Option<&'static str>,
    next: Option<Instant>,
    after_scan: bool,
    confirm: Option<Action>,
    selection: Selection,
}

impl Panel {
    fn start(&mut self, store: &Store, identity: &str, scope: &str, key: &str, action: Action) {
        if action == Action::RepairSelected && self.confirm != Some(action) {
            self.fail(INVALID);
            return;
        }
        self.next = None;
        self.confirm = None;
        self.issue = None;
        let Some(auth) = devices::desktop_read(store).filter(|a| a.identity == identity) else {
            self.fail("连接已变更，请重新打开歌单。");
            return;
        };
        let Ok(body) = command(action, self.status.as_ref(), scope, key, &self.selection) else {
            self.fail(INVALID);
            return;
        };
        let selection = std::mem::take(&mut self.selection);
        self.last = action;
        self.after_scan = action == Action::Scan || (self.after_scan && action == Action::State);
        self.job = Some(Job::run(move |stop| {
            let bytes = request(&auth, body, &stop)?;
            stop.check()?;
            let status = decode(&bytes)?;
            if action == Action::RepairSelected && !selection.receipt_matches(&status) {
                return Err("返回的入库结果与确认不符，请刷新核对实际队列。");
            }
            Ok(status)
        }));
    }

    fn fail(&mut self, message: &'static str) {
        self.selection = Selection::default();
        self.issue = Some(message);
        self.next = None;
        self.confirm = None;
        self.after_scan = false;
        self.status = None;
    }

    fn accept(&mut self, result: Outcome<Status>) -> Option<Action> {
        self.selection = Selection::default();
        self.confirm = None;
        let status = match result {
            Ok(s) => s,
            Err(e) => {
                self.fail(e);
                return None;
            }
        };
        if status.catalog.running() {
            self.next = Some(Instant::now() + Duration::from_secs(3));
        }
        let inspect = self.after_scan && status.catalog.usable;
        if !status.catalog.running() {
            self.after_scan = false;
        }
        self.status = Some(status);
        inspect.then_some(Action::Inspect)
    }

    pub(super) fn show(
        &mut self,
        ui: &mut Ui,
        store: &Store,
        identity: &str,
        scope: &str,
        key: &str,
        title: &str,
    ) -> bool {
        if link(ui, "‹ 返回歌单").clicked() {
            return false;
        }
        let mut next = None;
        if let Some(result) = Job::poll(&mut self.job) {
            next = self.accept(result);
        }
        if self.job.is_none() && self.issue.is_none() {
            if self.status.is_none() || self.next.is_some_and(|at| Instant::now() >= at) {
                next = Some(Action::State);
            }
        }
        if let Some(action) = next {
            self.start(store, identity, scope, key, action);
        }
        let mut choice = None;
        crate::scroll::vertical()
            .id_salt(("music.backup", key))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                ui.spacing_mut().item_spacing.y = 10.;
                section(ui, "飞牛备份");
                ui.label(RichText::new(title).size(18.).strong());
                if self.job.is_some() {
                    ui.spinner();
                    ui.label(match self.last {
                        Action::Repair | Action::RepairSelected => {
                            "正在重新核对并提交已确认的缺歌…"
                        }
                        Action::Inspect | Action::InspectAll => "正在核对整张歌单和飞牛文件…",
                        _ => "正在连接音乐服务…",
                    });
                    ui.ctx().request_repaint_after(Duration::from_millis(90));
                } else if let Some(e) = self.issue {
                    ui.label(e);
                    if matches!(
                        self.last,
                        Action::Repair
                            | Action::RepairSelected
                            | Action::Start
                            | Action::Resume
                            | Action::Pause
                    ) {
                        ui.label("请求可能已送达，请先刷新状态，核对后再操作。");
                    }
                    if primary(ui, "刷新状态").clicked() {
                        choice = Some(Action::State);
                    }
                } else if let Some(s) = &self.status {
                    if let Some(at) = self.next {
                        ui.ctx()
                            .request_repaint_after(at.saturating_duration_since(Instant::now()));
                    }
                    choice = controls(ui, s, self.last, &mut self.confirm, &mut self.selection);
                }
            });
        if let Some(action) = choice {
            self.start(store, identity, scope, key, action);
            ui.ctx().request_repaint();
        }
        true
    }
}

fn controls(
    ui: &mut Ui,
    s: &Status,
    last: Action,
    confirm: &mut Option<Action>,
    selection: &mut Selection,
) -> Option<Action> {
    let mut choice = None;
    let c = &s.catalog;
    let flow = match s.state.as_str() {
        "active" => "自动同步新增已开启",
        "paused" => "自动同步已暂停",
        _ => "自动同步未开启",
    };
    card(ui).show(ui, |ui| {
        ui.set_min_width(ui.available_width());
        ui.horizontal_wrapped(|ui| {
            ui.label(
                RichText::new(if c.online {
                    "飞牛在线"
                } else {
                    "飞牛离线"
                })
                .color(accent(ui))
                .strong(),
            );
            ui.label(flow);
            if !c.running() && confirm.is_none() && link(ui, "刷新状态").clicked() {
                choice = Some(Action::State);
            }
        });
        ui.label(c.message());
        if s.queue_paused {
            ui.label("飞牛队列已暂停。请在手机的入库任务中恢复领取。");
        }
        if !s.issue.is_empty() {
            ui.label(match s.issue.as_str() {
                "incomplete" => "上游返回的歌单不完整，无法确认缺歌。",
                "playlist_size" => "歌单超过 3000 首，无法安全核对，请拆分歌单。",
                "account" => "当前账号已找不到这张歌单，请刷新网易云歌单。",
                _ => "上次没有读到完整歌单，请检查账号与音乐服务后重试。",
            });
        } else if matches!(last, Action::Repair | Action::RepairSelected) {
            ui.label(
                RichText::new(format!("本次新增 {} 条入库任务，等待飞牛写入。", s.added)).strong(),
            );
            ui.label("任务完成后再次扫描，才能确认文件已经保存。");
        } else if last == Action::Start {
            ui.label("已记录当前歌单，之后只同步新增。历史歌曲仍需单独核对。");
        }
        if s.pending > 0 {
            ui.label(format!("还有 {} 首等待后续批次。", s.pending));
        }
        if !c.running() && confirm.is_none() {
            ui.horizontal_wrapped(|ui| {
                if c.capable && c.online && primary(ui, "扫描飞牛，核对缺歌").clicked() {
                    choice = Some(Action::Scan);
                }
                let inspect = if c.usable {
                    "用最近清单核对"
                } else {
                    "查看上次任务"
                };
                if (c.usable || s.selective) && link(ui, inspect).clicked() {
                    choice = Some(Action::Inspect);
                }
            });
        }
    });
    if let Some(audit) = s.safe_audit() {
        summary(ui, audit);
        if confirm.is_none() {
            if s.selective && !audit.items.is_empty() {
                if selection.show(ui, audit, s.repair().is_some()) {
                    *confirm = Some(Action::RepairSelected);
                    return None;
                }
                if selection.len() > 0 {
                    return choice;
                }
            } else if !s.selective {
                ui.label("当前服务仅支持整单补齐，更新音乐服务后即可逐首查看原因和选曲。");
            } else if last == Action::Inspect {
                ui.label("没有收到逐首清单，请刷新后重新核对。");
            }
        }
    } else if let Some(audit) = s
        .audit
        .as_ref()
        .filter(|a| s.issue.is_empty() && s.selective && !a.items.is_empty())
    {
        ui.label("扫描清单不可用，以下仅显示上次任务情况。请重新扫描后再决定补入。");
        selection.show(ui, audit, false);
    } else if !c.running() {
        ui.label("整张歌单都会参与核对，和搜索框的筛选无关。扫描不会下载或删除文件。");
    }
    if let Some(action) = *confirm {
        card(ui).show(ui, |ui| {
            ui.set_min_width(ui.available_width());
            let label = if action == Action::RepairSelected {
                if !selection.review(ui, s) {
                    *confirm = None;
                    return;
                }
                "确认所选入库"
            } else if action == Action::Repair {
                let Some(audit) = s.repair() else { *confirm = None; return; };
                ui.strong(format!("将 {} 首交给飞牛下载", audit.fill()));
                ui.label("只提交有权保存的歌曲，保留已有文件。重复项、待核实项和已在队列的歌曲不会再次提交。");
                if s.state == "off" { ui.label("本次也会开启这张歌单的新增歌曲自动入库。"); }
                "确认补齐"
            } else {
                ui.strong("只同步以后新增的歌曲");
                ui.label("现在歌单里的歌曲只会被记录。飞牛缺少的历史歌曲不会自动补齐。");
                "确认开启"
            };
            ui.horizontal_wrapped(|ui| {
                if primary(ui, label).clicked() { choice = Some(action); }
                if link(ui, "取消").clicked() { *confirm = None; }
            });
        });
    } else if !c.running() {
        ui.horizontal_wrapped(|ui| {
            if let Some(a) = s.repair() {
                if !a.items.is_empty() {
                    if link(ui, "另行核对整单补齐").clicked() {
                        choice = Some(Action::InspectAll);
                    }
                } else if !s.selective || last == Action::InspectAll {
                    let suffix = if s.state == "off" {
                        "并同步新增"
                    } else {
                        "到飞牛"
                    };
                    if primary(ui, &format!("补齐 {} 首{suffix}", a.fill())).clicked() {
                        *confirm = Some(Action::Repair);
                    }
                }
            }
            if s.state == "active" && link(ui, "暂停自动同步").clicked() {
                choice = Some(Action::Pause);
            }
            if !s.queue_paused && c.online {
                if s.state == "paused" && primary(ui, "恢复自动同步").clicked() {
                    choice = Some(Action::Resume);
                }
                if s.state == "off" && link(ui, "仅同步新增歌曲").clicked() {
                    *confirm = Some(Action::Start);
                }
            }
        });
    }
    choice
}

fn summary(ui: &mut Ui, a: &Audit) {
    card(ui).show(ui, |ui| {
        ui.set_min_width(ui.available_width());
        ui.label(
            RichText::new(format!("歌单共 {} 首 · 飞牛已有 {} 首", a.total, a.found))
                .strong()
                .size(17.),
        );
        if a.found == a.total {
            ui.label("这次扫描找到了整张歌单的文件。");
            return;
        }
        ui.horizontal_wrapped(|ui| {
            for (label, n) in [
                ("缺少", a.missing),
                ("上次失败", a.failed),
                ("写入后缺失", a.removed),
                ("排队或下载中", a.queued),
                ("等待分批", a.deferred),
                ("需要手动处理", a.manual),
                ("待核实", a.verify),
            ] {
                if n > 0 {
                    let ink = accent(ui);
                    let text = ui.painter().layout_no_wrap(
                        format!("{label}  {n}"),
                        egui::FontId::proportional(14.),
                        ink,
                    );
                    let (rect, _) = ui.allocate_exact_size(
                        text.size() + egui::vec2(18., 14.),
                        egui::Sense::hover(),
                    );
                    ui.painter().rect_filled(rect, 9, soft(ui));
                    ui.painter()
                        .galley(rect.center() - text.size() * 0.5, text, ink);
                }
            }
        });
        for item in a.examples.iter().filter(|_| a.items.is_empty()) {
            let why = match item.reason.as_str() {
                "missing" => "缺少",
                "failed" => "失败",
                "removed" => "文件缺失",
                "manual" => "手动处理",
                _ => "待核实",
            };
            ui.label(format!("{why}    {}  ·  {}", item.name, item.artist));
        }
        if a.verify > 0 || a.manual > 0 {
            ui.label(
                "同名版本、指定音质或刚完成的任务需再核实。请稍后重扫或在手机入库任务中查看。",
            );
        }
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    pub(super) fn sample() -> Value {
        json!({
            "revision": "a".repeat(32), "state":"off","queuePaused":false,
            "catalog":{"capable":true,"online":true,"state":"idle","updated":now_ms()/1000,
                "skipped":0,"truncated":false,"received":0,"usable":true},
            "audit":{"total":7,"found":2,"queued":1,"deferred":0,"missing":1,
                "failed":1,"removed":1,"manual":1,"verify":0,"proof":"b".repeat(32),
                "examples":[{"name":"岸边","artist":"合成歌手","reason":"missing"}]}
        })
    }

    pub(super) fn get(data: &Value) -> Outcome<Status> {
        decode(&serde_json::to_vec(data).unwrap())
    }

    #[test]
    fn repair_is_limited_to_the_confirmed_complete_audit() {
        let mut data = sample();
        let status = get(&data).unwrap();
        assert_eq!(status.repair().unwrap().fill(), 3);
        let key = "1".repeat(24);
        let scope = "2".repeat(32);
        let body = command(
            Action::Repair,
            Some(&status),
            &scope,
            &key,
            &Selection::default(),
        )
        .unwrap();
        assert_eq!(
            body,
            json!({"op":"backup", "action":"repair", "key":key, "scope":scope,
            "revision":"a".repeat(32), "proof":"b".repeat(32)})
        );
        assert!(serde_json::to_vec(&body).unwrap().len() <= 512);
        let state = command(Action::State, None, &scope, &key, &Selection::default()).unwrap();
        assert!(state.get("revision").is_none() && state.get("proof").is_none());
        for field in ["queuePaused", "state", "issue"] {
            let mut changed = data.clone();
            changed[field] = match field {
                "queuePaused" => json!(true),
                "state" => json!("paused"),
                _ => json!("incomplete"),
            };
            assert!(get(&changed).unwrap().repair().is_none());
        }
        data["catalog"]["truncated"] = json!(true);
        assert!(get(&data).is_err());
        data["catalog"]["usable"] = json!(false);
        assert!(get(&data).unwrap().safe_audit().is_none());
        data["audit"]["total"] = json!(8);
        assert!(get(&data).is_err());
    }

    #[test]
    fn scanning_advances_only_to_inspection_and_error_discards_confirmation() {
        let mut p = Panel {
            after_scan: true,
            ..Default::default()
        };
        let mut waiting = sample();
        waiting["catalog"]["state"] = json!("pending");
        waiting["catalog"]["usable"] = json!(false);
        assert_eq!(p.accept(get(&waiting)), None);
        assert!(p.next.is_some());
        assert_eq!(p.accept(get(&sample())), Some(Action::Inspect));
        assert!(!p.after_scan);
        assert_eq!(p.accept(get(&sample())), None);
        p.confirm = Some(Action::Repair);
        assert_eq!(p.accept(Err(INVALID)), None);
        assert!(p.status.is_none() && p.confirm.is_none() && p.next.is_none());
        let mut music = Music::default();
        music.tab = Tab::Cloud;
        music.cloud.backup = Some(Panel::default());
        assert!(music.back());
        assert!(music.cloud.backup.is_none());
        music.cloud.backup = Some(Panel::default());
        music.cloud.leave();
        assert!(music.cloud.backup.is_none());
    }

    #[test]
    fn narrow_backup_panel_shows_destination_and_exact_fill_count() {
        for width in [350., 940.] {
            let ctx = egui::Context::default();
            let status = get(&sample()).unwrap();
            let input = egui::RawInput {
                screen_rect: Some(egui::Rect::from_min_size(
                    egui::Pos2::ZERO,
                    egui::vec2(width, 940.),
                )),
                ..Default::default()
            };
            let out = ctx.run(input, |ctx| {
                egui::CentralPanel::default().show(ctx, |ui| {
                    assert_eq!(
                        controls(
                            ui,
                            &status,
                            Action::Inspect,
                            &mut None,
                            &mut Selection::default()
                        ),
                        None
                    );
                    assert!(
                        ui.min_rect().right() <= width + 2.,
                        "overflow {:?} at {width}",
                        ui.min_rect()
                    );
                });
            });
            for expected in ["飞牛已有 2 首", "补齐 3 首并同步新增", "排队或下载中"]
            {
                assert!(out.shapes.iter().any(|s| matches!(&s.shape, egui::Shape::Text(t) if t.galley.text().contains(expected))), "{expected} at {width}");
            }
        }
    }
}
