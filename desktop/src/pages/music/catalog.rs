//! On-demand, in-memory search. A NAS submission needs a separate review of the selected row.
use super::{
    bridge::Song,
    netease_cloud::{hex, request},
    views::*,
    *,
};
use crate::pages::devices::DesktopRead;
use egui::{vec2, RichText, Ui};
use serde_json::json;
use std::sync::Arc;

const PROVIDERS: [(&str, &str); 10] = [
    ("mix", "综合"),
    ("netease", "网易云"),
    ("qq", "QQ 音乐"),
    ("kuwo", "酷我"),
    ("kugou", "酷狗"),
    ("migu", "咪咕"),
    ("bilibili", "B 站"),
    ("qishui", "汽水音乐"),
    ("apple", "Apple Music"),
    ("spotify", "Spotify"),
];
const INVALID: &str = "返回的歌曲或任务信息不完整，请重新搜索。";

pub(super) fn http_error(status: u16, media: bool, delivery: bool) -> &'static str {
    match status {
        400 | 404 => "请检查关键词，并确认音乐网关已支持多平台搜歌。",
        401 => "连接已失效，请在设备监控中核对电脑授权。",
        403 if delivery => "请在网关确认本机的搜歌和飞牛入库授权（desktop-nas-on）。",
        403 if media => "请确认本机的搜歌和在线播放权限。",
        403 => "请在网关为本机开启多平台搜歌（desktop-search-on）。",
        409 => "结果已过期、接收端有变化或队列已满，请重新核对。",
        413 => "文件或结果过大，请换一首或缩小搜索范围。",
        429 => "音乐服务忙，请稍后重试。",
        _ if media => "该来源暂时无法提供这首歌的音频或歌词。",
        _ if delivery => "未取得任务状态，请重新查看后再决定是否提交。",
        _ => "暂时没有取得结果，请换个平台或稍后重试。",
    }
}

#[derive(Deserialize)]
struct Row {
    key: String,
    source: String,
    name: String,
    artist: String,
    album: String,
    duration: u64,
}
#[derive(Deserialize)]
struct Results {
    scope: String,
    key: String,
    playable: bool,
    items: Vec<Row>,
}
impl Row {
    fn song(&self) -> Option<Song> {
        Song::station(
            self.name.clone(),
            self.artist.clone(),
            self.album.clone(),
            self.duration,
            self.source.clone(),
        )
    }
    fn platform(&self) -> &'static str {
        PROVIDERS[1..]
            .iter()
            .find(|p| p.0 == self.source)
            .map_or("", |p| p.1)
    }

    fn summary(&self, ui: &mut Ui, current: bool, playable: bool) -> bool {
        let width = ui.available_width();
        let (r, hit) = ui.allocate_exact_size(
            vec2(width, 54.),
            if playable {
                egui::Sense::click()
            } else {
                egui::Sense::hover()
            },
        );
        if playable {
            hit.widget_info(|| {
                egui::WidgetInfo::labeled(
                    egui::WidgetType::Button,
                    true,
                    format!("试听 {}，{}", self.name, self.artist),
                )
            });
        }
        let p = ui.painter_at(r);
        let hot = playable && (hit.hovered() || hit.has_focus());
        songbook::row_background(ui, &p, r, 0, hot, current, 60.);
        songbook::cover(
            &p,
            r.left_center() + vec2(27., 0.),
            None,
            if self.album.is_empty() {
                &self.name
            } else {
                &self.album
            },
        );
        let length = library::clock(self.duration * 1000);
        let ink = songbook::secondary(ui);
        let wide = width >= 476.;
        let text_width = width - if wide { 232. } else { 66. };
        let mut details = [&self.artist, &self.album]
            .into_iter()
            .filter(|v| !v.is_empty())
            .map(String::as_str)
            .collect::<Vec<_>>()
            .join(" · ");
        if wide {
            songbook::line(
                &p,
                r.right_center() - vec2(156., 0.),
                88.,
                13.,
                ink,
                self.platform(),
            );
            songbook::line(&p, r.right_center() - vec2(64., 0.), 62., 13., ink, &length);
        } else {
            details = format!("{} · {length}  {details}", self.platform());
        }
        songbook::line(
            &p,
            r.left_center() + vec2(60., -10.),
            text_width,
            16.,
            if current || hot {
                accent(ui)
            } else {
                ui.visuals().text_color()
            },
            &self.name,
        );
        songbook::line(
            &p,
            r.left_center() + vec2(60., 11.),
            text_width,
            13.,
            ink,
            &details,
        );
        let hit = hit.on_hover_text(format!(
            "{}\n{} · {}\n{} · {}",
            self.name,
            self.artist,
            self.album,
            self.platform(),
            length
        ));
        playable
            && hit
                .on_hover_cursor(egui::CursorIcon::PointingHand)
                .clicked()
    }
}
impl Results {
    fn decode(bytes: &[u8], scope: &str, provider: &str) -> Outcome<Self> {
        let reply: Self = serde_json::from_slice(bytes).map_err(|_| INVALID)?;
        let mut seen = BTreeSet::new();
        if reply.scope != scope
            || !hex(&reply.key, 24)
            || reply.items.len() > 100
            || reply.items.iter().any(|row| {
                let matches = if provider == "mix" {
                    matches!(row.source.as_str(), "netease" | "kuwo" | "qq")
                } else {
                    row.source == provider
                };
                !matches
                    || row.platform().is_empty()
                    || !hex(&row.key, 24)
                    || !seen.insert(&row.key)
                    || row.song().is_none()
            })
        {
            return Err(INVALID);
        }
        Ok(reply)
    }
    fn session(&self, auth: DesktopRead, i: usize) -> Option<online::Session> {
        if !self.playable {
            return None;
        }
        let item = self.items.get(i)?;
        online::Session::single(
            online::Access {
                auth: Arc::new(auth),
                connections: Default::default(),
                scope: self.scope.clone(),
                key: self.key.clone(),
                catalog: true,
            },
            item.key.clone(),
            item.song()?,
            i,
        )
    }
}

#[derive(Deserialize, PartialEq, Eq)]
#[serde(rename_all = "lowercase")]
enum Phase {
    New,
    Waiting,
    Working,
    Failed,
    Done,
}

#[derive(Deserialize)]
struct Delivery {
    key: String,
    scope: String,
    track: String,
    state: Phase,
    proof: String,
    online: bool,
    paused: bool,
}

impl Delivery {
    fn decode(bytes: &[u8], scope: &str, key: &str, track: &str) -> Outcome<Self> {
        let job: Self = serde_json::from_slice(bytes).map_err(|_| INVALID)?;
        let valid = match job.state {
            Phase::New => hex(&job.proof, 32),
            Phase::Failed => job.proof.is_empty() || hex(&job.proof, 32),
            _ => job.proof.is_empty(),
        };
        if !valid || job.scope != scope || job.key != key || job.track != track {
            return Err(INVALID);
        }
        Ok(job)
    }
    fn status(&self) -> &'static str {
        match self.state {
            Phase::New => "按可用音质自动选择，保存到已绑定的飞牛音乐目录。",
            Phase::Waiting => "已排队，等待飞牛接收。",
            Phase::Working => "飞牛正在处理，完成后可刷新查看回执。",
            Phase::Failed if self.proof.is_empty() => {
                "指定音质的任务未完成，请到手机端查看原因和重试。"
            }
            Phase::Failed => "上次任务未完成，可以重试这一首。",
            Phase::Done => "飞牛已返回完成回执。当前文件是否还在，请以飞牛曲库为准。",
        }
    }
}

enum Response {
    Search(Results),
    Job(usize, Delivery),
}
enum Action {
    Search,
    Play(usize),
    Review(usize),
    Submit(usize),
    Close,
}

pub(super) struct Panel {
    pub(super) from_home: bool,
    view: ViewSalt,
    query: Zeroizing<String>,
    provider: usize,
    pending: bool,
    focus: bool,
    job: Option<Job<Response>>,
    results: Option<Results>,
    selected: Option<(usize, Delivery)>,
    issue: Option<&'static str>,
}

impl Panel {
    pub(super) fn new(from_home: bool) -> Self {
        Self {
            from_home,
            view: Default::default(),
            query: Default::default(),
            provider: 0,
            pending: false,
            focus: true,
            job: None,
            results: None,
            selected: None,
            issue: None,
        }
    }
    fn poll(&mut self, ui: &Ui) {
        if let Some(reply) = Job::poll(&mut self.job) {
            match reply {
                Ok(Response::Search(data)) => self.results = Some(data),
                Ok(Response::Job(i, data)) => self.selected = Some((i, data)),
                Err(msg) => self.issue = Some(msg),
            }
        }
        if self.job.is_some() {
            ui.ctx().request_repaint_after(Duration::from_millis(80));
        }
    }
    fn search(&mut self, auth: DesktopRead, scope: String) {
        self.pending = false;
        let q = self.query.trim();
        if q.is_empty()
            || q.chars().count() > 72
            || q.contains("://")
            || q.to_lowercase().starts_with("http")
        {
            self.issue = Some("请输入 1–72 个字的歌名、歌手或专辑。");
            return;
        }
        self.issue = None;
        self.results = None;
        self.selected = None;
        let provider = PROVIDERS[self.provider].0;
        let body = json!({"op":"lookup","action":"search","q":q,"source":provider,"scope":scope});
        self.job = Some(Job::run(move |stop| {
            Results::decode(&request(&auth, body, &stop)?, &scope, provider).map(Response::Search)
        }));
    }

    fn delivery(&mut self, auth: DesktopRead, i: usize, submit: bool) {
        let Some(data) = self.results.as_ref() else {
            return;
        };
        let Some(row) = data.items.get(i) else {
            return;
        };
        let (scope, key, track) = (data.scope.clone(), data.key.clone(), row.key.clone());
        let mut body =
            json!({"op":"lookup","action":"status","key":key,"scope":scope,"track":track});
        if submit {
            let Some((index, job)) = &self.selected else {
                return;
            };
            if *index != i || job.track != track || !hex(&job.proof, 32) {
                return;
            }
            body["action"] = json!("queue");
            body["proof"] = json!(job.proof);
        }
        self.issue = None;
        self.selected = None;
        self.job = Some(Job::run(move |stop| {
            Delivery::decode(&request(&auth, body, &stop)?, &scope, &key, &track)
                .map(|d| Response::Job(i, d))
        }));
    }

    fn draw(
        &mut self,
        ui: &mut Ui,
        route: online::Route,
        active: Option<usize>,
        ready: bool,
    ) -> Option<Action> {
        self.poll(ui);
        let mut action = None;
        let busy = self.job.is_some();
        ui.horizontal_wrapped(|ui| {
            if link(ui, "‹ 返回").clicked() {
                action = Some(Action::Close);
            }
            ui.label(RichText::new("找歌下载").size(22.).strong());
            if busy {
                ui.spinner();
            }
        });
        card(ui).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.add_enabled_ui(!busy, |ui| {
                let old_provider = self.provider;
                let narrow = ui.available_width() < 490.;
                let select = |ui: &mut Ui, choice: &mut usize| {
                    egui::ComboBox::from_id_salt("desktop.music.provider")
                        .width(136.)
                        .selected_text(PROVIDERS[*choice].1)
                        .show_ui(ui, |ui| {
                            for (i, (_, label)) in PROVIDERS.iter().enumerate() {
                                ui.selectable_value(choice, i, *label);
                            }
                        });
                };
                if narrow {
                    select(ui, &mut self.provider);
                }
                ui.horizontal(|ui| {
                    if !narrow {
                        select(ui, &mut self.provider);
                    }
                    let width = (ui.available_width() - 88.).clamp(96., 860.);
                    let edit = search_box(
                        ui,
                        ("music.lookup", self.view.value()),
                        &mut self.query,
                        "歌名、歌手或专辑",
                        width,
                        72,
                    );
                    if self.focus {
                        edit.field.request_focus();
                        self.focus = false;
                    }
                    if old_provider != self.provider || edit.field.changed() {
                        self.selected = None;
                        self.results = None;
                        self.issue = None;
                        self.pending = false;
                    }
                    let submitted = ui
                        .add_enabled_ui(ready, |ui| primary(ui, "搜索").clicked())
                        .inner;
                    if ready && (submitted || edit.submitted || self.pending) {
                        action = Some(Action::Search);
                    }
                });
            });
            if self.provider == 0 && self.results.is_none() {
                ui.weak("综合搜索网易云、酷我和 QQ 音乐。选择单个平台可以搜索更多来源。");
            }
        });
        if let Some(issue) = self.issue {
            ui.colored_label(ui.visuals().error_fg_color, issue);
        }
        let Some(data) = &self.results else {
            return action;
        };
        let playable = data.playable && route != online::Route::Library;
        ui.horizontal_wrapped(|ui| {
            ui.strong(format!("{} 首歌曲", data.items.len()));
            if !data.playable {
                ui.weak("这台电脑尚未开启在线播放。");
            } else if route == online::Route::Library {
                ui.weak("当前为仅曲库模式。可在播放设置中切换为自动。");
            } else {
                ui.weak("只播放点选的单曲，原队列会保留。");
            }
        });
        if data.items.is_empty() {
            ui.label("没有找到匹配歌曲，试试切换平台或缩短关键词。");
            return action;
        }
        if let Some((index, job)) = &self.selected {
            let row = &data.items[*index];
            let mut close = false;
            card(ui).show(ui, |ui| {
                ui.set_width(ui.available_width());
                ui.horizontal_wrapped(|ui| {
                    ui.colored_label(accent(ui), "飞牛入库");
                    ui.strong(&row.name);
                    ui.label(format!("{} · {}", row.artist, row.platform()));
                });
                ui.label(job.status());
                if job.paused {
                    ui.weak("入库队列已暂停。恢复后才会继续处理。");
                }
                if !job.online {
                    ui.weak("飞牛最近没有回应，离线时任务会等待。");
                }
                ui.horizontal_wrapped(|ui| {
                    if !job.proof.is_empty()
                        && primary(
                            ui,
                            if job.state == Phase::New {
                                "确认交给飞牛"
                            } else {
                                "重试这一首"
                            },
                        )
                        .clicked()
                    {
                        action = Some(Action::Submit(*index));
                    }
                    if link(ui, "刷新状态").clicked() {
                        action = Some(Action::Review(*index));
                    }
                    close = link(ui, "收起").clicked();
                });
            });
            if close {
                self.selected = None;
            }
        }
        card(ui).show(ui, |ui| {
            ui.set_width(ui.available_width());
            ui.spacing_mut().item_spacing.y = 4.;
            for (i, row) in data.items.iter().enumerate() {
                ui.push_id(i, |ui| {
                    let narrow = ui.available_width() < 468.;
                    let mut selected = false;
                    let mut controls = |ui: &mut Ui| {
                        if ui
                            .add_enabled(
                                playable && !busy,
                                filter_button(ui, "播放", active == Some(i)),
                            )
                            .clicked()
                        {
                            action = Some(Action::Play(i));
                        }
                        if ui
                            .add_enabled(!busy, filter_button(ui, "交给飞牛", false))
                            .clicked()
                        {
                            action = Some(Action::Review(i));
                        }
                    };
                    if narrow {
                        selected = row.summary(ui, active == Some(i), playable && !busy);
                        ui.horizontal(controls);
                    } else {
                        ui.horizontal(|ui| {
                            let w = ui.available_width() - 172.;
                            ui.allocate_ui_with_layout(
                                vec2(w, 54.),
                                egui::Layout::top_down(egui::Align::Min),
                                |ui| {
                                    ui.set_width(w);
                                    selected =
                                        row.summary(ui, active == Some(i), playable && !busy);
                                },
                            );
                            controls(ui);
                        });
                    }
                    if selected {
                        action = Some(Action::Play(i));
                    }
                });
                if i + 1 < data.items.len() {
                    ui.separator();
                }
            }
        });
        action
    }
}

impl Music {
    pub(super) fn catalog_shortcut(&mut self, ui: &mut Ui) {
        ui.horizontal_wrapped(|ui| {
            let width = (ui.available_width() - 116.).clamp(114., 760.);
            let edit = search_box(
                ui,
                ("music.home.lookup", self.view.value()),
                &mut self.home_lookup,
                if width >= 288. {
                    "搜索各平台的歌曲、歌手或专辑"
                } else {
                    "歌名、歌手或专辑"
                },
                width,
                72,
            );
            if primary(ui, "找歌下载").clicked() || edit.submitted {
                let mut panel = Panel::new(true);
                panel.query = std::mem::take(&mut self.home_lookup);
                panel.pending = !panel.query.trim().is_empty();
                panel.focus = !panel.pending;
                self.go(Tab::Cloud);
                self.cloud.catalog = Some(panel);
            }
        });
    }

    pub(super) fn catalog_page(&mut self, ui: &mut Ui, store: &Store) -> bool {
        let Some(mut panel) = self.cloud.catalog.take() else {
            return false;
        };
        let ready = self.cloud.catalog_auth(store);
        if let (Some((_, scope)), Some(data)) = (&ready, &panel.results) {
            if data.scope != *scope {
                return false;
            }
        }
        let active = panel
            .results
            .as_ref()
            .and_then(|r| self.online.as_ref()?.active_row(&r.key));
        let mut reload = false;
        let awaiting_reply = panel.job.is_some();
        let result = crate::scroll::vertical()
            .id_salt(("music.catalog", self.cloud.view.value()))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                ui.spacing_mut().item_spacing.y = 10.;
                let action = panel.draw(ui, self.db.music_route, active, ready.is_some());
                if ready.is_none() {
                    if self.cloud.busy() {
                        ui.horizontal(|ui| {
                            ui.spinner();
                            ui.label("正在核对账号…");
                        });
                    } else {
                        ui.label(self.cloud.message.unwrap_or(
                            "请先在设备监控连接网关，并为电脑开启账号歌单与多平台搜歌。",
                        ));
                        reload = link(ui, "重新连接").clicked();
                    }
                }
                action
            });
        if reload {
            self.cloud.refresh(store);
        }
        if matches!(result.inner, Some(Action::Close)) {
            if panel.from_home {
                self.go(Tab::Home);
            }
            return true;
        }
        if let (Some((auth, scope)), Some(action)) = (ready, result.inner) {
            match action {
                Action::Search => panel.search(auth, scope),
                Action::Play(i) => {
                    if let Some(session) = panel.results.as_ref().and_then(|r| r.session(auth, i)) {
                        self.online = Some(session);
                        self.start_online(true);
                    }
                }
                Action::Review(i) => panel.delivery(auth, i, false),
                Action::Submit(i) => panel.delivery(auth, i, true),
                Action::Close => {}
            }
            ui.ctx().request_repaint();
        }
        if awaiting_reply && panel.job.is_none() && result.state.offset.y > 0. {
            // A confirmation for a row near the end must be visible immediately.
            let mut state = result.state;
            state.offset.y = 0.;
            state.store(ui.ctx(), result.id);
            ui.ctx().request_repaint();
        }
        self.cloud.catalog = Some(panel);
        true
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    fn sample() -> serde_json::Value {
        let mut rows = vec![];
        for (i, (album, artist, source)) in [
            ("旅途小记", "北岛乐团", "netease"),
            ("短篇集", "纯白公路", "qq"),
            ("旅途小记 · 现场", "北岛乐团", "kuwo"),
        ]
        .iter()
        .enumerate()
        {
            rows.push(json!({"name":"回程的雨","artist":artist,"album":album,"source":source,"duration":191+i*16,"key":format!("{i:024x}")}));
        }
        json!({"key":"a".repeat(24),"scope":"b".repeat(32),"playable":true,"items":rows})
    }
    fn results(v: &serde_json::Value) -> Outcome<Results> {
        Results::decode(&serde_json::to_vec(v).unwrap(), &"b".repeat(32), "mix")
    }
    pub(super) fn demo() -> Panel {
        let mut p = Panel::new(false);
        p.focus = false;
        p.query = Zeroizing::new("回程的雨".to_owned());
        p.results = Some(results(&sample()).unwrap());
        let d = json!({"scope":"b".repeat(32),"key":"a".repeat(24),"track":"0".repeat(24),"state":"new","proof":"d".repeat(32),"online":true,"paused":false});
        let review = Delivery::decode(
            &serde_json::to_vec(&d).unwrap(),
            &"b".repeat(32),
            &"a".repeat(24),
            &"0".repeat(24),
        )
        .unwrap();
        p.selected = Some((0, review));
        p
    }

    #[test]
    fn strict_source_selection_confirmation_scope_and_dismissal() {
        for (field, wrong) in [("source", "other"), ("key", "invalid"), ("name", "")] {
            let mut invalid = sample();
            invalid["items"][0][field] = json!(wrong);
            assert!(results(&invalid).is_err());
        }
        let mut swapped = sample();
        swapped["scope"] = json!("e".repeat(32));
        assert!(results(&swapped).is_err());
        let mut duplicate = sample();
        duplicate["items"][1]["key"] = duplicate["items"][0]["key"].clone();
        assert!(results(&duplicate).is_err());
        let mut music = Music::default();
        music.go(Tab::Cloud);
        music.cloud.catalog = Some(demo());
        assert!(music.back());
        assert!(music.cloud.catalog.is_none());
        assert_eq!(music.tab, Tab::Cloud);
        music.cloud.catalog = Some(demo());
        music.cloud.forget_page_state();
        assert!(music.cloud.catalog.is_none());
        music.cloud.catalog = Some(Panel::new(true));
        assert!(music.back());
        assert_eq!(music.tab, Tab::Home);
        let msg = json!({"scope":"b".repeat(32),"key":"a".repeat(24),"track":"0".repeat(24),"state":"waiting","proof":"d".repeat(32),"online":true,"paused":false});
        assert!(Delivery::decode(
            &serde_json::to_vec(&msg).unwrap(),
            &"b".repeat(32),
            &"a".repeat(24),
            &"0".repeat(24)
        )
        .is_err());
    }

    #[test]
    fn search_playback_targets_only_one_result_and_leaves_the_saved_queue_alone() {
        let mut app = Music::default();
        let item = library::fixture("Local");
        app.index_tracks(vec![item.clone()]);
        app.db.queue.replace(vec![item.id.clone()], 0, 6900, &[]);
        let auth = || DesktopRead {
            origin: "https://example.invalid".into(),
            token: Zeroizing::new("fixture".into()),
            identity: "fixture".into(),
        };
        let mut data = results(&sample()).unwrap();
        assert!(data.session(auth(), 3).is_none());
        let session = data.session(auth(), 1).unwrap();
        assert_eq!(session.track.album, "短篇集");
        assert_eq!(session.queue.slots.len(), 1);
        assert_eq!(session.active_row(&data.key), Some(1));
        app.online = Some(session);
        assert_eq!(app.db.queue.ms, 6900);
        data.playable = false;
        assert!(data.session(auth(), 1).is_none());
    }

    #[test]
    fn catalog_review_fits_narrow_and_wide_panels() {
        for width in [340., 940., 2120.] {
            let ctx = egui::Context::default();
            let mut p = demo();
            p.results.as_mut().unwrap().items[2].name = "预览较长的曲名".repeat(12);
            let out = ctx.run(
                egui::RawInput {
                    screen_rect: Some(egui::Rect::from_min_size(
                        egui::Pos2::ZERO,
                        vec2(width, 1120.),
                    )),
                    ..Default::default()
                },
                |ctx| {
                    egui::CentralPanel::default().show(ctx, |ui| {
                        assert!(p.draw(ui, online::Route::Auto, None, true).is_none());
                        assert!(
                            ui.min_rect().right() <= width + 2.,
                            "overflow {:?} at {width}",
                            ui.min_rect()
                        );
                    });
                },
            );
            for text in ["确认交给飞牛", "回程的雨", "搜索"] {
                assert!(out.shapes.iter().any(|s| matches!(&s.shape, egui::Shape::Text(t) if t.galley.text().contains(text))),"missing {text}");
            }
        }
    }
}
