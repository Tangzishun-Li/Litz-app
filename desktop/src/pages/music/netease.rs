//! The mobile app's account is independent. Accept Litz playlists from sync,
//! or import the track list embedded in a public page at the user's request.
//! Neither path obtains session data or an audio URL.
use super::{
    landing::ArtKind,
    netease_cloud::{CloudEntry, CloudFilter},
    tasks::Pick,
    views::*,
    *,
};
use egui::{Button, Label, RichText, TextEdit, Ui};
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
    place: &'static str,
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

pub(super) fn is_heart_name(name: &str) -> bool {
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

    fn cloud_wall_card(
        &mut self,
        ui: &mut Ui,
        card: &WallCard,
        side: f32,
        busy: bool,
    ) -> Option<WallAction> {
        let mut mark = false;
        let tile = playlist_ui::Tile {
            key: &card.key,
            title: &card.title,
            source: if card.heart && !card.bound {
                "首页红心"
            } else {
                card.place
            },
            kind: if card.heart {
                ArtKind::Heart
            } else if card.bound {
                ArtKind::Bound
            } else {
                ArtKind::Playlist
            },
            count: match (card.bound, card.count) {
                (true, 0) => String::new(),
                (true, count) => format!("约 {count} 首"),
                (false, count) => format!("{count} 首"),
            },
            busy: busy && card.bound,
            loading: card.bound && self.cloud.loading_open(&card.key),
        };
        let opened = tile.show(
            ui,
            side,
            || {
                let id = card.track.as_deref()?;
                self.art.track(
                    self.db.tracks.get(id)?,
                    self.db.stats.get(id),
                    self.remote.profile.as_ref().filter(|_| self.db.nas_art),
                    false,
                )
            },
            (!card.bound && !card.heart).then_some(|ui: &mut Ui| {
                mark = ui
                    .add(
                        Button::new(RichText::new("设红心").size(12.5).color(accent(ui)))
                            .frame(false),
                    )
                    .on_hover_text("设为首页红心")
                    .clicked();
            }),
        );
        if mark {
            Some(WallAction::Heart(card.key.clone()))
        } else if opened {
            Some(match &card.destination {
                Some(destination) => WallAction::Go(destination.clone()),
                None => WallAction::Open(card.key.clone()),
            })
        } else {
            None
        }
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
        self.cloud.enter(cx.store);
        if self.catalog_page(ui, cx.store) {
            return;
        }
        if self.cloud.backup_page(ui, cx.store) {
            return;
        }
        if self.cloud.open.is_some() {
            let checking = self.cloud.busy();
            if checking {
                ui.horizontal(|ui| {
                    ui.spinner();
                    muted(ui, "正在核对歌单与播放权限");
                });
            }
            ui.add_enabled_ui(!checking, |ui| self.cloud_open_ui(ui, cx.store));
            return;
        }
        crate::scroll::vertical()
            .id_salt(("music.cloud", self.cloud.view.value()))
            .auto_shrink([false, false])
            .show(ui, |ui| {
                let busy = self.cloud.busy();
                let width = ui.available_width();
                let mut refresh = false;
                let mut pending_open: Option<String> = None;
                let mut go: Option<Tab> = None;
                let mut set_heart: Option<String> = None;
                let mut navigate_devices = false;

                let items = self.cloud_items();
                let heart = self.heart_target(&items);
                let heart_local_id = match &heart {
                    Some(HeartTarget::Local(item)) => Some(item.id.as_str()),
                    _ => None,
                };
                let loading_lists = self.cloud.loading_lists();
                let bound = self.cloud.has_identity();
                ui.horizontal_wrapped(|ui| {
                    ui.label(RichText::new("网易云歌单").size(22.).strong());
                    if let Some(target) = &heart {
                        if ui
                            .add_enabled(
                                !busy || matches!(target, HeartTarget::Local(_)),
                                filter_button(ui, "我喜欢的音乐", true),
                            )
                            .clicked()
                        {
                            match target {
                                HeartTarget::Local(item) => go = Some(item.destination.clone()),
                                HeartTarget::Bound(entry) => pending_open = Some(entry.key.clone()),
                            }
                        }
                    }
                    if ui
                        .add_enabled(!busy, filter_button(ui, "找歌下载", false))
                        .clicked()
                    {
                        self.cloud.catalog = Some(catalog::Panel::new(false));
                    }
                    if bound {
                        refresh = ui
                            .add_enabled(!busy, filter_button(ui, "刷新", false))
                            .on_hover_text("重新读取已绑定歌单")
                            .clicked();
                    } else {
                        navigate_devices = ui
                            .add(filter_button(ui, "连接设备", false))
                            .on_hover_text(netease_cloud::NO_AUTH)
                            .clicked();
                    }
                    if loading_lists {
                        ui.spinner().on_hover_text("正在读取已绑定歌单");
                    }
                });
                if let Some(message) = self.cloud.message.filter(|&m| m != netease_cloud::NO_AUTH) {
                    ui.colored_label(ui.visuals().error_fg_color, message);
                }

                ui.add_space(4.);
                ui.horizontal_wrapped(|ui| {
                    search_box(
                        ui,
                        ("music.cloud.query", self.cloud.view.value()),
                        &mut self.cloud.query,
                        "搜索歌单名称",
                        if width < 550. {
                            width
                        } else {
                            (width - 256.).min(380.)
                        },
                        80,
                    );
                    for filter in [CloudFilter::All, CloudFilter::Bound, CloudFilter::Local] {
                        if ui
                            .add(filter_button(
                                ui,
                                filter.label(),
                                self.cloud.filter == filter,
                            ))
                            .clicked()
                        {
                            self.cloud.filter = filter;
                        }
                    }
                });

                let tools_title = if self.share.busy() {
                    "导入与工具 · 正在读取公开歌单…"
                } else {
                    "导入与工具"
                };
                egui::CollapsingHeader::new(RichText::new(tools_title).strong())
                    .id_salt(("music.cloud.tools", self.cloud.view.value()))
                    .default_open(false)
                    .show(ui, |ui| {
                        if ui
                            .add_enabled(!busy, filter_button(ui, "清除缓存", false))
                            .on_hover_text(self.session_cache_summary())
                            .clicked()
                        {
                            self.clear_session_cache();
                        }
                        ui.separator();
                        ui.label(RichText::new("打开公开歌单").strong().size(15.));
                        ui.horizontal_wrapped(|ui| {
                            ui.add_enabled_ui(!self.share.busy(), |ui| {
                                let field_width = (ui.available_width() - 110.).clamp(120., 460.);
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
                        ui.label("公开歌单只读，使用本机或飞牛音频。");
                        ui.separator();
                        ui.label(RichText::new("从手机接续私密歌单").strong().size(15.));
                        ui.label("手机端将曲目存入 Litz 歌单，两端开启「自建歌单」同步。");
                        if link(ui, "打开同步设置").clicked() {
                            cx.navigate = Some("sync".into());
                        }
                        ui.separator();
                        if ui
                            .add(
                                Label::new(RichText::new("从本机导入歌单 JSON").weak())
                                    .sense(egui::Sense::click()),
                            )
                            .clicked()
                        {
                            self.tasks.open(Pick::Playlist);
                        }
                    });

                ui.add_space(4.);
                let query = self.cloud.query.clone();
                let filter = self.cloud.filter;
                let mut cards = Vec::new();
                if cloud_filter_allows(filter, true) {
                    for entry in &self.cloud.entries {
                        if cloud_search_match(&entry.name, &query) {
                            cards.push(WallCard {
                                key: entry.key.clone(),
                                title: entry.name.clone(),
                                count: entry.count,
                                place: if items.is_empty() || filter == CloudFilter::Bound {
                                    ""
                                } else {
                                    "已绑定"
                                },
                                bound: true,
                                heart: self.db.heart_entry.as_deref() == Some(entry.key.as_str())
                                    || is_heart_name(&entry.name),
                                destination: None,
                                track: None,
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
                            place: item.place,
                            bound: false,
                            heart: heart_local_id == Some(item.id.as_str()),
                            destination: Some(item.destination.clone()),
                            track,
                        });
                    }
                }
                let (cols, cell) = cloud_wall_grid(width, cards.len());
                if cards.is_empty() && loading_lists && filter != CloudFilter::Local {
                    muted(ui, "正在读取已绑定歌单…");
                } else if cards.is_empty() {
                    let message = if !query.trim().is_empty() {
                        "没有匹配的歌单"
                    } else {
                        match filter {
                            CloudFilter::Bound if bound => "没有可用的绑定歌单",
                            CloudFilter::Bound => "尚未连接设备",
                            CloudFilter::Local => "还没有手机同步或导入的歌单",
                            CloudFilter::All => "还没有可用歌单",
                        }
                    };
                    ui.horizontal_wrapped(|ui| {
                        muted(ui, message);
                        if (!query.trim().is_empty() || filter != CloudFilter::All)
                            && link(ui, "清除筛选").clicked()
                        {
                            self.cloud.query.clear();
                            self.cloud.filter = CloudFilter::All;
                        }
                    });
                } else {
                    let mut wall_action = None;
                    for chunk in cards.chunks(cols) {
                        ui.horizontal(|ui| {
                            ui.spacing_mut().item_spacing.x = CLOUD_WALL_GAP;
                            for card in chunk {
                                ui.push_id(("cloud.wall", &card.key), |ui| {
                                    if let Some(next) = self.cloud_wall_card(ui, card, cell, busy) {
                                        wall_action = Some(next);
                                    }
                                });
                            }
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
