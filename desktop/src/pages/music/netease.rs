//! The mobile app's account is independent. Accept Litz playlists from sync,
//! or import the track list embedded in a public page at the user's request.
//! Neither path obtains session data or an audio URL.
use super::{
    landing::{art_tile, ArtKind},
    netease_cloud::{CloudEntry, CloudFilter},
    tasks::Pick,
    views::*,
    *,
};
use egui::{Button, Label, RichText, ScrollArea, TextEdit, Ui};
use reqwest::{
    header::{ACCEPT, CONTENT_TYPE},
    redirect::Policy,
    Client,
};
use scraper::{Html, Selector};
use serde_json::{json, Value};
use url::Url;
use work::Stop;

const BAD_ID: &str = "请粘贴网易云完整歌单链接或数字编号。短链接请先在网易云打开";
const PRIVATE: &str = "没有读到公开曲目。私密歌单可先在手机保存为 Litz 歌单再同步";
const PARTIAL: &str = "公开页面只显示了部分明细，已保留原歌单。请在手机分组保存并同步";
const LARGE: &str = "公开歌单太大，请在手机分组保存并同步";
const NETWORK: &str = "暂时无法读取公开页面，请稍后重试";
const MAX_HTML: usize = 6 << 20;

#[derive(Default)]
pub(super) struct Share {
    paste: String,
    fetch: Option<Job<(String, Snapshot)>>,
    issue: Option<&'static str>,
}
impl Drop for Share {
    fn drop(&mut self) {
        self.paste.zeroize();
    }
}
impl Share {
    pub fn busy(&self) -> bool {
        self.fetch.is_some()
    }
    fn submit(&mut self) {
        let id = match playlist_id(&self.paste) {
            Some(id) => id,
            None => {
                self.issue = Some(BAD_ID);
                return;
            }
        };
        self.paste.zeroize();
        self.issue = None;
        self.fetch = Some(Job::run(move |stop| {
            let page = read_public(&id, &stop)?;
            stop.check()?;
            let snapshot = read_playlist(&page, &id)?;
            Ok((format!("public-{}", library::hash(id)), snapshot))
        }));
    }
}

fn valid_id(id: &str) -> bool {
    (1..=20).contains(&id.len()) && !id.starts_with('0') && id.bytes().all(|b| b.is_ascii_digit())
}
fn playlist_id(value: &str) -> Option<String> {
    let input = value.trim();
    if valid_id(input) {
        return Some(input.to_string());
    }
    if input.len() > 4096 {
        return None;
    }
    let lower = input.to_ascii_lowercase();
    let first = [lower.find("https://"), lower.find("http://")]
        .into_iter()
        .flatten()
        .min()?;
    let word = input[first..]
        .split(|c: char| c.is_whitespace() || "<>\"“”".contains(c))
        .next()?
        .trim_end_matches(['。', '，', '、', '）', ')', '】', ',', '.', ']']);
    if word.contains('\\') || word.contains('@') || word.contains("..") {
        return None;
    }
    let mut url = Url::parse(word).ok()?;
    if !matches!(
        url.host_str(),
        Some("music.163.com" | "m.music.163.com" | "y.music.163.com")
    ) || url.port().is_some()
        || !url.username().is_empty()
        || url.password().is_some()
    {
        return None;
    }
    if url.path() == "/" {
        let fragment = url.fragment()?.strip_prefix("/playlist?")?;
        if url.query().is_some() {
            return None;
        }
        url = Url::parse(&format!("https://music.163.com/playlist?{fragment}")).ok()?;
    }
    if !matches!(
        url.path().trim_end_matches('/'),
        "/playlist" | "/m/playlist"
    ) {
        return None;
    }
    let mut ids = url
        .query_pairs()
        .filter(|(k, _)| k == "id")
        .map(|(_, v)| v.into_owned());
    let first = ids.next()?;
    (ids.next().is_none() && valid_id(&first)).then_some(first)
}

fn page_url(id: &str) -> Outcome<Url> {
    if !valid_id(id) {
        return Err(BAD_ID);
    }
    Url::parse(&format!("https://music.163.com/playlist?id={id}")).map_err(|_| BAD_ID)
}

fn read_public(id: &str, stop: &Stop) -> Outcome<Vec<u8>> {
    let address = page_url(id)?;
    stop.check()?;
    let runtime = tokio::runtime::Builder::new_current_thread()
        .enable_all()
        .build()
        .map_err(|_| NETWORK)?;
    runtime.block_on(async {
        let client = Client::builder()
            .redirect(Policy::none())
            .no_proxy()
            .connect_timeout(Duration::from_secs(6))
            .timeout(Duration::from_secs(18))
            .build()
            .map_err(|_| NETWORK)?;
        let download = async {
            let mut response = client
                .get(address)
                .header(ACCEPT, "text/html")
                .send()
                .await
                .map_err(|_| NETWORK)?;
            if response.status().as_u16() != 200 {
                return Err(PRIVATE);
            }
            let media = response
                .headers()
                .get(CONTENT_TYPE)
                .and_then(|v| v.to_str().ok())
                .unwrap_or_default();
            if !media
                .split(';')
                .next()
                .is_some_and(|t| t.trim().eq_ignore_ascii_case("text/html"))
            {
                return Err(PRIVATE);
            }
            if response
                .content_length()
                .is_some_and(|n| n > MAX_HTML as u64)
            {
                return Err(LARGE);
            }
            let mut data = Vec::new();
            while let Some(chunk) = response.chunk().await.map_err(|_| NETWORK)? {
                stop.check()?;
                if data.len() + chunk.len() > MAX_HTML {
                    return Err(LARGE);
                }
                data.extend_from_slice(&chunk);
            }
            Ok(data)
        };
        let cancel = async {
            loop {
                tokio::time::sleep(Duration::from_millis(75)).await;
                if let Err(e) = stop.check() {
                    break Err(e);
                }
            }
        };
        tokio::select! {answer=download=>answer,answer=cancel=>answer}
    })
}

fn read_playlist(bytes: &[u8], id: &str) -> Outcome<Snapshot> {
    if bytes.len() > MAX_HTML {
        return Err(LARGE);
    }
    let html = Html::parse_document(std::str::from_utf8(bytes).map_err(|_| PRIVATE)?);
    let select = |css| Selector::parse(css).map_err(|_| PRIVATE);
    for tag in html.select(&select("link[rel='canonical'], meta[property='og:url']")?) {
        let href = tag
            .attr("href")
            .or_else(|| tag.attr("content"))
            .ok_or(PRIVATE)?;
        if playlist_id(href).as_deref() != Some(id) {
            return Err(PRIVATE);
        }
    }
    let title = html
        .select(&select("h2.f-ff2, h2.f-brk")?)
        .next()
        .map(|h| h.text().collect::<String>())
        .or_else(|| {
            html.select(&select("meta[property='og:title']").ok()?)
                .next()?
                .attr("content")
                .map(str::to_owned)
        })
        .map(|t| library::label(&t))
        .filter(|t| !t.is_empty())
        .ok_or(PRIVATE)?;
    let container = select("textarea#song-list-pre-data")?;
    let mut areas = html.select(&container);
    let data = areas.next().ok_or(PRIVATE)?.text().collect::<String>();
    if areas.next().is_some() {
        return Err(PRIVATE);
    }
    let mut rows: Value = serde_json::from_str(&data).map_err(|_| PRIVATE)?;
    let tracks = rows
        .as_array_mut()
        .filter(|v| !v.is_empty())
        .ok_or(PRIVATE)?;
    // Do not present an excerpt or a sign-in prompt as a complete import.
    let count = html
        .select(&select("#playlist-track-count")?)
        .next()
        .and_then(|v| v.text().collect::<String>().trim().parse::<usize>().ok())
        .or_else(|| {
            html.select(&select("[data-track-count]").ok()?)
                .next()?
                .attr("data-track-count")?
                .parse()
                .ok()
        })
        .ok_or(PARTIAL)?;
    if count != tracks.len() {
        return Err(PARTIAL);
    }
    let clean = serde_json::to_vec(&json!({"name":title,"tracks":tracks})).map_err(|_| PRIVATE)?;
    Snapshot::netease(&clean, now_ms()).map_err(|_| PRIVATE)
}

#[derive(Clone)]
pub(super) struct CloudItem {
    pub id: String,
    pub title: String,
    pub place: &'static str,
    pub count: usize,
    pub destination: Tab,
}

#[derive(Clone)]
enum HeartTarget {
    Local(CloudItem),
    Bound(CloudEntry),
}

#[derive(Clone)]
struct WallCard {
    key: String,
    title: String,
    count: u64,
    place: String,
    bound: bool,
    heart: bool,
    destination: Option<Tab>,
    track: Option<String>,
}

enum WallAction {
    Open(String),
    Go(Tab),
    Heart(String),
}

fn cloud_search_match(title: &str, query: &str) -> bool {
    let query = query.trim().to_lowercase();
    query.is_empty() || title.to_lowercase().contains(&query)
}

fn cloud_filter_allows(filter: CloudFilter, bound: bool) -> bool {
    match filter {
        CloudFilter::All => true,
        CloudFilter::Bound => bound,
        CloudFilter::Local => !bound,
    }
}

fn wall_feature(
    ui: &mut Ui,
    id: &str,
    title: &str,
    subtitle: &str,
    kind: ArtKind,
    badge: &str,
    action: Option<&str>,
) -> bool {
    let mut clicked = false;
    card(ui).show(ui, |ui| {
        ui.set_min_width(ui.available_width());
        ui.horizontal(|ui| {
            clicked |= art_tile(ui, id, None, 64., kind).clicked();
            ui.vertical(|ui| {
                ui.set_max_width((ui.available_width() - 4.).max(60.));
                ui.horizontal_wrapped(|ui| {
                    clicked |= ui
                        .add(
                            Label::new(RichText::new(title).strong().size(16.))
                                .sense(egui::Sense::click()),
                        )
                        .clicked();
                    if !badge.is_empty() {
                        ui.label(RichText::new(badge).size(12.).strong().color(accent(ui)));
                    }
                });
                clicked |= ui
                    .add(
                        Label::new(RichText::new(subtitle).weak().size(12.5))
                            .wrap()
                            .sense(egui::Sense::click()),
                    )
                    .clicked();
                if let Some(label) = action {
                    clicked |= ui
                        .add(
                            Button::new(RichText::new(label).strong().size(12.5).color(accent(ui)))
                                .frame(false),
                        )
                        .clicked();
                }
            });
        });
    });
    clicked
}
fn is_heart_name(name: &str) -> bool {
    let s = name.split_whitespace().collect::<String>();
    s.ends_with("喜欢的音乐")
        || s.ends_with("喜歡的音樂")
        || matches!(
            s.as_str(),
            "我喜欢"
                | "喜欢的歌曲"
                | "我喜欢的歌曲"
                | "我的红心歌曲"
                | "红心音乐"
                | "红心歌曲"
                | "紅心音樂"
                | "紅心歌曲"
                | "我喜歡的歌曲"
                | "LikedSongs"
        )
}
impl Music {
    pub(super) fn cloud_items(&self) -> Vec<CloudItem> {
        let mut items = Vec::new();
        for (key, p) in &self.db.playlists {
            if p.netease && !self.incoming.pending.contains_key(key) {
                items.push(CloudItem {
                    id: key.clone(),
                    title: p.title.clone(),
                    place: "手机歌单",
                    count: p.songs.len(),
                    destination: Tab::List(key.clone()),
                });
            }
        }
        for (key, p) in &self.incoming.pending {
            if key.starts_with("playlist-") && p.is_netease() {
                items.push(CloudItem {
                    id: key.clone(),
                    title: p.title.clone(),
                    place: "手机歌单 · 待匹配",
                    count: p.songs.len(),
                    destination: Tab::Match(key.clone()),
                });
            }
        }
        for (key, p) in &self.imports {
            let place = if key.starts_with("public-") {
                "公开歌单"
            } else {
                "文件导入"
            };
            items.push(CloudItem {
                id: key.clone(),
                title: p.title.clone(),
                place,
                count: p.songs.len(),
                destination: Tab::Match(key.clone()),
            });
        }
        items.sort_by_key(|i| (!is_heart_name(&i.title), i.title.clone()));
        items
    }
    pub(super) fn heart<'a>(&self, items: &'a [CloudItem]) -> Option<&'a CloudItem> {
        if let Some(key) = &self.db.heart_entry {
            if let Some(choice) = items.iter().find(|x| &x.id == key) {
                return Some(choice);
            }
        }
        let mut candidates = items.iter().filter(|x| is_heart_name(&x.title));
        let only = candidates.next()?;
        candidates.next().is_none().then_some(only)
    }

    fn heart_target(&self, items: &[CloudItem]) -> Option<HeartTarget> {
        if let Some(key) = self.db.heart_entry.as_deref() {
            if let Some(item) = items.iter().find(|item| item.id == key) {
                return Some(HeartTarget::Local(item.clone()));
            }
            if let Some(entry) = self.cloud.entries.iter().find(|entry| entry.key == key) {
                return Some(HeartTarget::Bound(entry.clone()));
            }
        }
        let mut local = items.iter().filter(|item| is_heart_name(&item.title));
        let local_first = local.next();
        if let Some(item) = local_first {
            if local.next().is_none() {
                return Some(HeartTarget::Local(item.clone()));
            }
            return None;
        }
        let mut bound = self
            .cloud
            .entries
            .iter()
            .filter(|entry| is_heart_name(&entry.name));
        let only = bound.next()?;
        bound
            .next()
            .is_none()
            .then(|| HeartTarget::Bound(only.clone()))
    }

    fn cloud_track_cover(&mut self, track_id: &str) -> Option<egui::TextureHandle> {
        let track = self.db.tracks.get(track_id)?.clone();
        let stats = self.db.stats.get(track_id).cloned();
        let profile = if self.db.nas_art {
            self.remote.profile.as_ref()
        } else {
            None
        };
        self.art.track(&track, stats.as_ref(), profile, false)
    }

    fn cloud_cover_for(&mut self, card: &WallCard) -> Option<egui::TextureHandle> {
        let track = card.track.as_deref()?;
        self.cloud_track_cover(track)
    }

    fn cloud_wall_card(
        &mut self,
        ui: &mut Ui,
        card: &WallCard,
        side: f32,
        height: f32,
        busy: bool,
    ) -> Option<WallAction> {
        let texture = self.cloud_cover_for(card);
        let loading = card.bound && self.cloud.loading_open(&card.key);
        let dark = ui.visuals().dark_mode;
        let mut action = None;
        ui.allocate_ui_with_layout(
            egui::vec2(side, height),
            egui::Layout::top_down(egui::Align::Min),
            |ui| {
                ui.set_width(side);
                let cover_side = (side - 16.).max(40.);
                egui::Frame::new()
                    .fill(if dark {
                        egui::Color32::from_rgb(39, 47, 57)
                    } else {
                        egui::Color32::WHITE
                    })
                    .corner_radius(14)
                    .inner_margin(8)
                    .show(ui, |ui| {
                        ui.set_width(cover_side);
                        ui.spacing_mut().item_spacing.y = 4.;
                        let kind = if card.heart {
                            ArtKind::Heart
                        } else if card.bound {
                            ArtKind::Bound
                        } else {
                            ArtKind::Playlist
                        };
                        let hit = art_tile(ui, &card.key, texture, cover_side, kind);
                        let title = ui
                            .add(
                                Label::new(RichText::new(&card.title).strong().size(15.))
                                    .truncate()
                                    .sense(egui::Sense::click()),
                            )
                            .on_hover_text(&card.title);
                        let meta = if card.bound {
                            if card.count == 0 {
                                format!("{} · 曲目数未知", card.place)
                            } else {
                                format!("{} · 约 {} 首", card.place, card.count)
                            }
                        } else {
                            format!("{} · {} 首", card.place, card.count)
                        };
                        muted(ui, meta);
                        if card.heart {
                            ui.label(
                                RichText::new("首页红心")
                                    .strong()
                                    .size(11.5)
                                    .color(accent(ui)),
                            );
                        } else if !card.bound
                            && ui
                                .add(
                                    Button::new(
                                        RichText::new("设为首页红心")
                                            .strong()
                                            .size(11.5)
                                            .color(accent(ui)),
                                    )
                                    .frame(false),
                                )
                                .clicked()
                        {
                            action = Some(WallAction::Heart(card.key.clone()));
                        }
                        if loading {
                            ui.horizontal(|ui| {
                                ui.spinner();
                                muted(ui, "正在打开…");
                            });
                        }
                        if !busy && (hit.clicked() || title.clicked()) {
                            action = Some(if card.bound {
                                WallAction::Open(card.key.clone())
                            } else if let Some(destination) = &card.destination {
                                WallAction::Go(destination.clone())
                            } else {
                                WallAction::Open(card.key.clone())
                            });
                        }
                    });
            },
        );
        action
    }
    pub(super) fn poll_share(&mut self) {
        let Some(answer) = Job::poll(&mut self.share.fetch) else {
            return;
        };
        match answer {
            Ok((id, record)) => {
                let other_count: usize = self
                    .imports
                    .iter()
                    .filter(|(key, _)| *key != &id)
                    .map(|(_, s)| s.songs.len())
                    .sum();
                if (self.imports.len() >= 64 && !self.imports.contains_key(&id))
                    || other_count + record.songs.len() > library::LIMIT
                {
                    self.share.issue = Some("请先整理已导入的歌单，原歌单已保留");
                    return;
                }
                self.imports.insert(id.clone(), record);
                self.dirty = true;
                self.go(Tab::Match(id));
            }
            Err(e) => self.share.issue = Some(e),
        }
    }

    pub(super) fn cloud_page(&mut self, ui: &mut Ui, cx: &mut Context<'_>) {
        ScrollArea::vertical()
            .id_salt("music.cloud")
            .auto_shrink([false, false])
            .show(ui, |ui| {
                self.cloud.enter(cx.store);
                let busy = self.cloud.busy();
                let width = ui.available_width();
                let mut refresh = false;
                let mut pending_open: Option<String> = None;
                let mut go: Option<Tab> = None;
                let mut set_heart: Option<String> = None;
                let mut navigate_devices = false;

                ui.horizontal_wrapped(|ui| {
                    ui.label(RichText::new("网易云歌单").size(22.).strong());
                    ui.label(
                        RichText::new(if self.cloud.has_identity() {
                            "已绑定账号优先 · 服务器只读"
                        } else {
                            "本机歌单与导入"
                        })
                        .weak()
                        .size(13.),
                    );
                    if self.cloud.loading_lists() {
                        ui.spinner();
                    }
                    if ui
                        .add_enabled(
                            !busy && self.cloud.has_identity(),
                            Button::new(RichText::new("刷新").size(13.)),
                        )
                        .clicked()
                    {
                        refresh = true;
                    }
                });
                if let Some(message) = self.cloud.message {
                    ui.colored_label(ui.visuals().error_fg_color, message);
                }

                let items = self.cloud_items();
                let heart_local_id = match self.db.heart_entry.as_deref() {
                    Some(key) => items.iter().find(|item| item.id == key).map(|item| item.id.clone()),
                    None => {
                        let mut candidates = items.iter().filter(|item| is_heart_name(&item.title));
                        let first = candidates.next();
                        first
                            .filter(|_| candidates.next().is_none())
                            .map(|item| item.id.clone())
                    }
                };
                let heart = self.heart_target(&items);
                let bound = self.cloud.has_identity();
                let loading_lists = self.cloud.loading_lists();
                let bound_count = self.cloud.entries.len();
                let service_sub = if !bound {
                    "未授权 · 在设备监控连接服务器".to_string()
                } else if loading_lists {
                    "正在读取已绑定歌单…".to_string()
                } else if let Some(message) = self.cloud.message {
                    message.to_string()
                } else {
                    format!("服务器只读 · 已读取 {bound_count} 张歌单")
                };
                let service_action = if !bound {
                    Some("去设备监控")
                } else if !busy {
                    Some("刷新歌单")
                } else {
                    None
                };
                let (heart_sub, heart_action) = match &heart {
                    Some(HeartTarget::Local(item)) => (
                        format!("{} · {} 首", item.place, item.count),
                        Some("打开红心"),
                    ),
                    Some(HeartTarget::Bound(entry)) => (
                        format!("已绑定 · 约 {} 首", entry.count),
                        Some("打开歌单"),
                    ),
                    None => (
                        "在手机歌单或已绑定歌单里设置首页红心".to_string(),
                        None,
                    ),
                };
                let mut heart_clicked = false;
                let mut service_clicked = false;
                if width >= 560. {
                    ui.columns(2, |cols| {
                        heart_clicked = wall_feature(
                            &mut cols[0],
                            "cloud-heart",
                            "我喜欢的音乐",
                            &heart_sub,
                            ArtKind::Heart,
                            "红心",
                            heart_action,
                        );
                        service_clicked = wall_feature(
                            &mut cols[1],
                            "cloud-service",
                            "已授权服务",
                            &service_sub,
                            ArtKind::Bound,
                            if bound { "已绑定" } else { "未授权" },
                            service_action,
                        );
                    });
                } else {
                    heart_clicked = wall_feature(
                        ui,
                        "cloud-heart",
                        "我喜欢的音乐",
                        &heart_sub,
                        ArtKind::Heart,
                        "红心",
                        heart_action,
                    );
                    service_clicked = wall_feature(
                        ui,
                        "cloud-service",
                        "已授权服务",
                        &service_sub,
                        ArtKind::Bound,
                        if bound { "已绑定" } else { "未授权" },
                        service_action,
                    );
                }
                if heart_clicked {
                    match &heart {
                        Some(HeartTarget::Local(item)) => go = Some(item.destination.clone()),
                        Some(HeartTarget::Bound(entry)) => pending_open = Some(entry.key.clone()),
                        None => {}
                    }
                }
                if service_clicked {
                    if bound {
                        if !busy {
                            refresh = true;
                        }
                    } else {
                        navigate_devices = true;
                    }
                }

                self.cloud_open_ui(ui);

                ui.horizontal_wrapped(|ui| {
                    let desired = if width < 520. {
                        (width - 12.).clamp(120., 300.)
                    } else {
                        240.
                    };
                    let _field = ui.add(
                        TextEdit::singleline(&mut self.cloud.query)
                            .char_limit(80)
                            .hint_text("搜索歌单名称")
                            .desired_width(desired),
                    );
                    if !self.cloud.query.is_empty() && ui.button("清除").clicked() {
                        self.cloud.query.clear();
                    }
                    for filter in [CloudFilter::All, CloudFilter::Bound, CloudFilter::Local] {
                        if ui
                            .selectable_label(self.cloud.filter == filter, filter.label())
                            .clicked()
                        {
                            self.cloud.filter = filter;
                        }
                    }
                });

                let query = self.cloud.query.clone();
                let filter = self.cloud.filter;
                let mut cards = Vec::new();
                if cloud_filter_allows(filter, true) {
                    for entry in &self.cloud.entries {
                        if cloud_search_match(&entry.name, &query) {
                            let opened_track = if self
                                .cloud
                                .open
                                .as_ref()
                                .is_some_and(|open| open.key == entry.key)
                            {
                                self.matched
                                    .as_ref()
                                    .and_then(|matched| matched.playable.first().cloned())
                            } else {
                                None
                            };
                            cards.push(WallCard {
                                key: entry.key.clone(),
                                title: entry.name.clone(),
                                count: entry.count,
                                place: "已绑定".into(),
                                bound: true,
                                heart: self.db.heart_entry.as_deref() == Some(entry.key.as_str())
                                    || is_heart_name(&entry.name),
                                destination: None,
                                track: opened_track,
                            });
                        }
                    }
                }
                if cloud_filter_allows(filter, false) {
                    for item in &items {
                        if !cloud_search_match(&item.title, &query) {
                            continue;
                        }
                        let track = match &item.destination {
                            Tab::List(key) => self
                                .db
                                .playlists
                                .get(key)
                                .and_then(|list| list.songs.first())
                                .cloned(),
                            _ => None,
                        };
                        cards.push(WallCard {
                            key: item.id.clone(),
                            title: item.title.clone(),
                            count: item.count as u64,
                            place: item.place.to_string(),
                            bound: false,
                            heart: heart_local_id.as_deref() == Some(item.id.as_str()),
                            destination: Some(item.destination.clone()),
                            track,
                        });
                    }
                }
                let gap = 14.;
                let grid_width = (width - 16.).max(200.);
                let (max_cols, _) = packed_grid(grid_width, 140., 220., 5, gap);
                let cols = max_cols.max(1);
                let cell = ((grid_width - gap * (cols.saturating_sub(1)) as f32) / cols as f32)
                    .clamp(1., 220.);
                let row_height = cell + 96.;
                if self.cloud.loading_lists() && self.cloud.entries.is_empty() {
                    ui.horizontal(|ui| {
                        ui.spinner();
                        muted(ui, "正在读取已绑定歌单…");
                    });
                }
                if cards.is_empty() {
                    let message = if !query.trim().is_empty() {
                        "没有匹配的歌单"
                    } else {
                        match filter {
                            CloudFilter::Bound => {
                                if self.cloud.has_identity() {
                                    "已绑定账号暂未返回歌单"
                                } else {
                                    "尚未授权网易云服务，可在设备监控中连接"
                                }
                            }
                            CloudFilter::Local => "还没有手机同步或导入的歌单",
                            CloudFilter::All => "还没有可用歌单，可从下方导入与工具开始",
                        }
                    };
                    muted(ui, message);
                } else {
                    let mut wall_action = None;
                    for (row, chunk) in cards.chunks(cols).enumerate() {
                        ui.push_id(("cloud.wall.row", row), |ui| {
                            ui.horizontal(|ui| {
                                ui.spacing_mut().item_spacing.x = gap;
                                for card in chunk {
                                    if let Some(next) = self.cloud_wall_card(
                                        ui,
                                        card,
                                        cell,
                                        row_height,
                                        busy,
                                    ) {
                                        wall_action = Some(next);
                                    }
                                }
                            });
                        });
                    }
                    if let Some(action) = wall_action {
                        match action {
                            WallAction::Open(key) => pending_open = Some(key),
                            WallAction::Go(destination) => go = Some(destination),
                            WallAction::Heart(key) => set_heart = Some(key),
                        }
                    }
                }

                ui.add_space(6.);
                let tools_title = if self.share.busy() {
                    "导入与工具 · 正在读取公开歌单…"
                } else {
                    "导入与工具"
                };
                egui::CollapsingHeader::new(RichText::new(tools_title).strong())
                    .default_open(false)
                    .show(ui, |ui| {
                        ui.label(RichText::new("打开公开歌单").strong().size(15.));
                        ui.horizontal_wrapped(|ui| {
                            ui.add_enabled_ui(!self.share.busy(), |ui| {
                                let field_width = (ui.available_width() - 110.)
                                    .clamp(120., 460.);
                                let mut out = TextEdit::singleline(&mut self.share.paste)
                                    .char_limit(4096)
                                    .hint_text("粘贴完整歌单链接或数字编号")
                                    .desired_width(field_width)
                                    .show(ui);
                                out.state.clear_undoer();
                                out.state.store(ui.ctx(), out.response.id);
                                if primary(ui, "读取歌单").clicked()
                                    || out.response.lost_focus()
                                        && ui.input(|i| i.key_pressed(egui::Key::Enter))
                                {
                                    self.share.submit();
                                }
                            });
                            if self.share.busy() {
                                ui.spinner();
                                if link(ui, "取消").clicked() {
                                    self.share = Share::default();
                                }
                            }
                        });
                        if let Some(issue) = self.share.issue {
                            ui.colored_label(ui.visuals().error_fg_color, issue);
                        }
                        ui.label("只读取公开歌曲明细，播放使用电脑或飞牛已有的音频。");
                        ui.separator();
                        ui.label(RichText::new("从手机接续私密歌单").strong().size(15.));
                        ui.label(
                            "在手机网易云歌单加载所需曲目，点书签「添加到 Litz 歌单」新建「我喜欢的音乐」，两端开启「自建歌单」后同步到这里；过大时分批保存。",
                        );
                        if link(ui, "打开同步设置").clicked() {
                            cx.navigate = Some("sync".into());
                        }
                        ui.separator();
                        if ui
                            .add(
                                Label::new(
                                    RichText::new("已有歌单 JSON 明细文件？从本机选择").weak(),
                                )
                                .sense(egui::Sense::click()),
                            )
                            .clicked()
                        {
                            self.tasks.open(Pick::Playlist);
                        }
                    });

                if let Some(key) = set_heart {
                    self.db.heart_entry = Some(key);
                    self.dirty = true;
                }
                if refresh {
                    self.cloud.refresh(cx.store);
                } else if let Some(key) = pending_open {
                    self.matched = None;
                    self.cloud.open(cx.store, &key);
                }
                if let Some(destination) = go {
                    self.go(destination);
                }
                if navigate_devices {
                    cx.navigate = Some("devices".into());
                }
            });
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn paste_discards_user_ids_tracking_and_fragments() {
        for sample in [
            "1234",
            "https://music.163.com/#/playlist?id=1234",
            "分享 https://y.music.163.com/m/playlist?id=1234&userid=89。",
            "http://m.music.163.com/playlist/?id=1234",
        ] {
            let key = playlist_id(sample).unwrap();
            assert_eq!(
                page_url(&key).unwrap().as_str(),
                "https://music.163.com/playlist?id=1234"
            );
        }
        for sample in [
            "01234",
            "0",
            "https://music.163.com.example.invalid/playlist?id=12",
            "https://a@music.163.com/playlist?id=12",
            "https://music.163.com/song?id=12",
            "https://music.163.com/playlist?id=1&id=2",
            "https://music.163.com:444/playlist?id=1",
            "https://example.invalid/123",
            "https://music.163.com/#/playlist?id=1/2",
        ] {
            assert!(playlist_id(sample).is_none());
        }
    }
    #[test]
    fn imported_html_requires_the_requested_playlist_and_a_complete_list() {
        let html = r#"<html><head><link rel="canonical" href="https://music.163.com/playlist?id=345"></head>
            <body><h2 class="f-ff2">我喜欢的音乐</h2>
            <span id="playlist-track-count">1</span>
            <textarea id="song-list-pre-data">[{"name":"海风","artists":[{"name":"乐手"}],"album":{"name":"有声"},"duration":191000,"cover":"unused"}]</textarea>
            <script src="https://assets.example.invalid"></script></body></html>"#;
        let snap = read_playlist(html.as_bytes(), "345").unwrap();
        assert_eq!(snap.songs.len(), 1);
        assert_eq!(snap.title, "我喜欢的音乐");
        assert!(!serde_json::to_string(&snap).unwrap().contains("unused"));
        assert!(read_playlist(html.as_bytes(), "123").is_err());
        assert_eq!(
            read_playlist(html.replace(">1</span>", ">9</span>").as_bytes(), "345").err(),
            Some(PARTIAL)
        );
        assert!(read_playlist(b"<html>Login</html>", "345").is_err());
    }

    #[test]
    fn cloud_wall_search_filter_and_heart_resolution_are_local() {
        assert!(cloud_search_match("合成公路歌单", "公路"));
        assert!(cloud_search_match("合成公路歌单", "  歌单 "));
        assert!(!cloud_search_match("合成公路歌单", "不存在"));
        assert!(cloud_filter_allows(CloudFilter::All, true));
        assert!(cloud_filter_allows(CloudFilter::All, false));
        assert!(cloud_filter_allows(CloudFilter::Bound, true));
        assert!(!cloud_filter_allows(CloudFilter::Bound, false));
        assert!(cloud_filter_allows(CloudFilter::Local, false));
        assert!(!cloud_filter_allows(CloudFilter::Local, true));
        assert_eq!(CloudFilter::Bound.label(), "已绑定");

        let mut app = Music::default();
        app.cloud.entries = vec![CloudEntry {
            key: "a".repeat(24),
            name: "我喜欢的音乐".into(),
            count: 3,
        }];
        assert!(matches!(app.heart_target(&[]), Some(HeartTarget::Bound(_))));
        let local = CloudItem {
            id: "local-list".into(),
            title: "手机保存歌单".into(),
            place: "手机歌单",
            count: 2,
            destination: Tab::List("local-list".into()),
        };
        app.db.heart_entry = Some(local.id.clone());
        assert!(matches!(
            app.heart_target(&[local.clone()]),
            Some(HeartTarget::Local(_))
        ));
        app.cloud.entries.clear();
        app.db.heart_entry = None;
        assert!(app.heart_target(&[]).is_none());
    }
}
