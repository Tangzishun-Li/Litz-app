//! The mobile app's account is independent. Accept Litz playlists from sync,
//! or import the track list embedded in a public page at the user's request.
//! Neither path obtains session data or an audio URL.
use super::{tasks::Pick, views::*, *};
use egui::{Label, RichText, ScrollArea, TextEdit, Ui};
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
        ScrollArea::vertical().id_salt("music.cloud").auto_shrink([false,false]).show(ui,|ui|{
            self.bound_netease(ui, cx);
            section(ui,"网易云歌单");
            card(ui).show(ui,|ui|{
                ui.set_min_width(ui.available_width());
                ui.label(RichText::new("打开公开歌单").strong().size(16.));
                ui.horizontal_wrapped(|ui|{
                    ui.add_enabled_ui(!self.share.busy(),|ui|{
                        let mut out=TextEdit::singleline(&mut self.share.paste).char_limit(4096)
                            .hint_text("粘贴完整歌单链接或数字编号").desired_width((ui.available_width()-110.).clamp(120.,460.)).show(ui);
                        out.state.clear_undoer();out.state.store(ui.ctx(),out.response.id);
                        if primary(ui,"读取歌单").clicked()||out.response.lost_focus()&&ui.input(|i|i.key_pressed(egui::Key::Enter)){
                            self.share.submit();
                        }
                    });
                    if self.share.busy(){
                        ui.spinner();
                        if link(ui,"取消").clicked(){self.share=Share::default();}
                    }
                });
                if let Some(issue)=self.share.issue{ui.colored_label(ui.visuals().error_fg_color,issue);}
                ui.label("只读取公开歌曲明细，播放使用电脑或飞牛已有的音频。");
            });

            let items=self.cloud_items();
            let heart=self.heart(&items).map(|p|p.id.clone());
            let mut open=None;
            for item in items{
                ui.push_id(&item.id,|ui|{
                    card(ui).inner_margin(11).show(ui,|ui|{
                        ui.set_min_width(ui.available_width());
                        ui.horizontal_wrapped(|ui|{
                            if link(ui,&item.title).clicked(){open=Some(item.destination);}
                            muted(ui,format!("{} · {} 首",item.place,item.count));
                            if heart.as_ref()==Some(&item.id){
                                ui.label(RichText::new("首页红心").strong().color(accent(ui)));
                            }else if ui.button("设为首页红心").clicked(){
                                self.db.heart_entry=Some(item.id.clone());self.dirty=true;
                            }
                        });
                    });
                });
            }
            section(ui,"从手机接续私密歌单");
            card(ui).show(ui,|ui|{
                ui.set_min_width(ui.available_width());
                ui.label("在手机的网易云歌单里加载要同步的曲目，点书签图标「添加到 Litz 歌单」，新建「我喜欢的音乐」。");
                ui.label("两端在同步设置勾选「自建歌单」。列表过大时分批存为短歌单。");
                if link(ui,"打开同步设置").clicked(){cx.navigate=Some("sync".into());}
            });
            if ui.add(Label::new(RichText::new("已有歌单 JSON 明细文件？从本机选择").weak()).sense(egui::Sense::click())).clicked(){
                self.tasks.open(Pick::Playlist);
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
}
