//! The desktop has its own Subsonic identity. It must not borrow a phone
//! key, send a login token to a cover URL, or treat a failed reply as media.
use super::{
    files,
    library::{fresh, hash, label, Source, Track, LIMIT, MAX_MS},
    lyrics::{self, Line},
    work::{Outcome, Stop},
};
use reqwest::{
    header::{HeaderValue, CACHE_CONTROL, CONTENT_TYPE},
    Client, Request,
};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::{net::Ipv4Addr, time::Duration};
use url::Url;
use zeroize::{Zeroize, Zeroizing};

pub(super) const SECRET: &str = "music.nas.v1";
pub(super) const MAX_AUDIO: usize = 192 << 20;
const MAX_CATALOG: usize = 12 << 20;
const CONFIG: &str = "请检查飞牛播放地址和音乐账号";
const SCOPE: &str = "曲目属于其他连接，请从当前飞牛曲库重新选择";
const UNAVAILABLE: &str = "飞牛连接未完成，请检查网络和证书";
const INVALID: &str = "飞牛返回了无法读取的内容";
const NOT_FOUND: &str = "没有找到音乐资源，请刷新目录或检查服务路径";
const OVERSIZE: &str = "内容超过单次读取上限，请尝试较小的文件或分批收录";

#[derive(Default, Clone, Serialize, Deserialize)]
pub(super) struct Profile {
    pub address: String,
    pub user: String,
    pub password: String,
    pub relay: bool,
    pub gate: String,
    pub lan: bool,
    pub account: String,
    #[serde(skip)]
    pub(super) connections: super::connections::Connections,
}
impl Drop for Profile {
    fn drop(&mut self) {
        self.address.zeroize();
        self.user.zeroize();
        self.password.zeroize();
        self.gate.zeroize();
    }
}
impl Profile {
    pub fn scope(&self) -> &str {
        &self.account
    }
    pub fn restore(raw: &str, account: Option<&str>) -> Option<Self> {
        let p: Self = serde_json::from_str(raw).ok()?;
        p.url().ok()?;
        (Some(p.scope()) == account && p.account.len() == 32).then_some(p)
    }
    pub fn prepare(&mut self, old: Option<&Self>) -> Outcome<()> {
        self.address = self.address.trim().trim_end_matches('/').to_owned();
        self.user = self.user.trim().to_string();
        let normalized = self.url()?.to_string();
        let same = old.filter(|p| {
            p.url().is_ok_and(|u| u.as_str() == normalized)
                && p.user == self.user
                && p.relay == self.relay
                && p.gate == self.gate
                && (!self.user.is_empty() || p.password == self.password)
        });
        self.account = same.map(|v| v.account.clone()).unwrap_or_else(fresh);
        self.connections = Default::default();
        Ok(())
    }
    fn url(&self) -> Outcome<Url> {
        let s = &self.address;
        if s.len() > 512
            || s.contains(['\\', '@', '?', '#', '%'])
            || s.contains("..")
            || s.chars().any(|c| c.is_control() || c.is_whitespace())
            || self.user.len() > 512
            || self.password.is_empty()
            || self.password.len() > 4096
            || self
                .user
                .chars()
                .chain(self.password.chars())
                .any(char::is_control)
        {
            return Err(CONFIG);
        }
        let url = Url::parse(s).map_err(|_| CONFIG)?;
        if url.host().is_none()
            || !url.username().is_empty()
            || url.password().is_some()
            || url.fragment().is_some()
            || url.query().is_some()
            || url.port() == Some(0)
        {
            return Err(CONFIG);
        }
        if url.scheme() != "https" {
            let host = url.host_str().ok_or(CONFIG)?;
            let home = host.parse::<Ipv4Addr>().is_ok_and(|ip| ip.is_private());
            let authority = s
                .strip_prefix("http://")
                .and_then(|x| x.split('/').next())
                .and_then(|x| x.split(':').next());
            if !self.lan || self.relay || self.user.is_empty() || !home || authority != Some(host) {
                return Err(
                    "HTTP 仅用于已确认的家庭内网 IPv4 及普通音乐账号，中转与 API 密钥须使用 HTTPS",
                );
            }
        }
        if self.relay {
            if !(32..=128).contains(&self.gate.len())
                || !self
                    .gate
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
            {
                return Err("请核对中转访问码");
            }
        } else if !self.gate.is_empty() {
            return Err("请清空中转访问码后直连");
        }
        Ok(url)
    }

    fn request(&self, client: &Client, op: &str, params: &[(&str, &str)]) -> Outcome<Request> {
        if !matches!(
            op,
            "ping"
                | "getAlbumList2"
                | "getAlbum"
                | "getPlaylist"
                | "getPlaylists"
                | "search3"
                | "getStarred2"
                | "getLyricsBySongId"
                | "getLyrics"
                | "getCoverArt"
                | "stream"
        ) {
            return Err(INVALID);
        }
        let mut url = self.url()?;
        url.path_segments_mut()
            .map_err(|_| CONFIG)?
            .pop_if_empty()
            .push("rest")
            .push(&format!("{op}.view"));
        let mut fields = vec![("v", "1.16.1"), ("c", "Litz"), ("f", "json")];
        let salt = fresh();
        let token;
        if self.user.is_empty() {
            fields.push(("apiKey", self.password.as_str()));
        } else {
            // Subsonic 1.16.1 requires a per-request salted token. This is not a password store.
            let mut md = md5::Context::new();
            md.consume(self.password.as_bytes());
            md.consume(salt.as_bytes());
            token = format!("{:x}", md.finalize());
            fields.extend([("u", self.user.as_str()), ("s", &salt), ("t", &token)]);
        }
        for &(k, v) in params {
            if !matches!(
                k,
                "query"
                    | "songCount"
                    | "songOffset"
                    | "albumCount"
                    | "artistCount"
                    | "size"
                    | "offset"
                    | "type"
                    | "id"
                    | "format"
                    | "title"
                    | "artist"
            ) || v.len() > 1024
                || v.chars().any(char::is_control)
            {
                return Err(INVALID);
            }
            fields.push((k, v));
        }
        let mut builder = client
            .post(url)
            .header(CACHE_CONTROL, "no-store")
            .form(&fields);
        if self.relay {
            let mut gate = HeaderValue::from_str(&self.gate).map_err(|_| CONFIG)?;
            gate.set_sensitive(true);
            builder = builder.header("X-Litz-Gate", gate);
        }
        builder.build().map_err(|_| CONFIG)
    }

    fn read(
        &self,
        op: &str,
        params: &[(&str, &str)],
        cap: usize,
        stop: &Stop,
        mut chunk: impl FnMut(&[u8], Option<u64>) -> Outcome<()>,
        received: impl FnOnce(Option<String>),
    ) -> Outcome<()> {
        stop.check()?;
        let media = op == "stream";
        let (runtime, client) = self
            .connections
            .get(media, |builder| {
                builder
                    .connect_timeout(Duration::from_secs(7))
                    .read_timeout(Duration::from_secs(if media { 30 } else { 12 }))
                    .timeout(Duration::from_secs(if media { 240 } else { 21 }))
            })
            .map_err(|_| UNAVAILABLE)?;
        runtime.block_on(async{
            let request=self.request(client,op,params)?;
            let transfer=async{
                let mut res=client.execute(request).await.map_err(|_|UNAVAILABLE)?;
                match res.status().as_u16(){
                    200=>(),
                    401|403=>return Err("飞牛认证失败，请核对音乐凭据或中转访问码"),
                    301..=308=>return Err("音乐服务返回跳转，请使用最终连接地址"),
                    404=>return Err(NOT_FOUND),
                    _=>return Err(UNAVAILABLE)
                }
                let mime=res.headers().get(CONTENT_TYPE).and_then(|v|v.to_str().ok()).unwrap_or_default()
                    .split(';').next().unwrap_or_default().trim().to_ascii_lowercase();
                if media && !(mime.starts_with("audio/")||matches!(mime.as_str(),"application/octet-stream"|"application/ogg"|"video/mp4")){
                    return Err("没有取到音频，请检查曲目和账号权限");
                }
                let length=res.content_length();
                if length.is_some_and(|v|v>cap as u64){return Err(OVERSIZE);}
                let mut size=0;
                let mut first=Some(received);
                while let Some(bytes)=res.chunk().await.map_err(|_|UNAVAILABLE)?{
                    stop.check()?;
                    size+=bytes.len();
                    if size>cap{return Err(OVERSIZE);}
                    chunk(&bytes,length)?;
                    if !bytes.is_empty() {
                        if let Some(received)=first.take() {
                            let route=if self.relay && (media || op=="getCoverArt") {
                                super::delivery::header(res.headers(),!media)
                            } else { None };
                            received(route);
                        }
                    }
                }
                if size==0||length.is_some_and(|n|n!=size as u64){return Err(INVALID);}
                stop.check()
            };
            tokio::select!{
                result=transfer=>result,
                result=async {loop{tokio::time::sleep(Duration::from_millis(70)).await;if let Err(e)=stop.check(){break Err(e);}}}=>result
            }
        })
    }

    fn bytes(
        &self,
        op: &str,
        params: &[(&str, &str)],
        cap: usize,
        stop: &Stop,
    ) -> Outcome<(Vec<u8>, Option<String>)> {
        let mut bytes = Vec::new();
        let mut route = None;
        self.read(
            op,
            params,
            cap,
            stop,
            |part, _| {
                bytes.extend_from_slice(part);
                Ok(())
            },
            |id| route = id,
        )?;
        Ok((bytes, route))
    }
    fn query(&self, op: &str, params: &[(&str, &str)], stop: &Stop) -> Outcome<Value> {
        let raw = Zeroizing::new(self.bytes(op, params, MAX_CATALOG, stop)?.0);
        let mut body: Value = serde_json::from_slice(raw.as_slice()).map_err(|_| INVALID)?;
        let root = body.get_mut("subsonic-response").ok_or(INVALID)?.take();
        if root["status"] != "ok" {
            return Err(match root["error"]["code"].as_i64() {
                Some(40 | 41 | 44) => "飞牛账号未通过验证，请重新连接",
                Some(50) => "飞牛账号没有相应权限",
                Some(70) => "找不到这张封面或曲目",
                _ => INVALID,
            });
        }
        Ok(root)
    }
    pub fn ping(&self, stop: &Stop) -> Outcome<()> {
        self.query("ping", &[], stop).map(|_| ())
    }
    fn song_id<'a>(&self, t: &'a Track) -> Outcome<&'a str> {
        match &t.source {
            Source::Nas { account, song, .. }
                if self.scope() == account && t.id == key(account, song) && id_ok(song) =>
            {
                Ok(song.as_str())
            }
            _ => Err(SCOPE),
        }
    }
    pub(super) fn can_relay(&self, track: &Track) -> bool {
        self.relay && self.url().is_ok() && self.song_id(track).is_ok()
    }
    pub fn stream(
        &self,
        t: &Track,
        stop: &Stop,
        chunk: impl FnMut(&[u8], Option<u64>) -> Outcome<()>,
        received: impl FnOnce(Option<String>),
    ) -> Outcome<()> {
        self.read(
            "stream",
            &[("id", self.song_id(t)?), ("format", "raw")],
            MAX_AUDIO,
            stop,
            chunk,
            received,
        )
    }
    pub fn image(&self, cover: &str, edge: u32, stop: &Stop) -> Outcome<egui::ColorImage> {
        self.picture(cover, edge, stop).map(|(image, _)| image)
    }
    fn picture(
        &self,
        cover: &str,
        edge: u32,
        stop: &Stop,
    ) -> Outcome<(egui::ColorImage, Option<String>)> {
        if !id_ok(cover) {
            return Err(INVALID);
        }
        let (data, route) = self.bytes(
            "getCoverArt",
            &[
                ("id", cover),
                ("size", if edge <= 164 { "164" } else { "560" }),
            ],
            2 << 20,
            stop,
        )?;
        Ok((files::decode_picture(data, edge).ok_or(INVALID)?, route))
    }
    pub fn art(
        &self,
        track: &Track,
        edge: u32,
        stop: &Stop,
    ) -> Outcome<(egui::ColorImage, Option<String>)> {
        self.song_id(track)?;
        let Source::Nas {
            cover, album_art, ..
        } = &track.source
        else {
            return Err(SCOPE);
        };
        match self.picture(cover, edge, stop) {
            Ok(img) => Ok(img),
            Err(INVALID | NOT_FOUND | OVERSIZE) if cover != album_art => {
                self.picture(album_art, edge, stop)
            }
            Err(e) => Err(e),
        }
    }
    pub fn lyrics(&self, track: &Track, stop: &Stop) -> Outcome<Vec<Line>> {
        let response = self.query("getLyricsBySongId", &[("id", self.song_id(track)?)], stop);
        if let Ok(reply) = response {
            let lyrics = structured_words(&reply);
            if !lyrics.is_empty() {
                return Ok(lyrics);
            }
        }
        stop.check()?;
        let legacy = self.query(
            "getLyrics",
            &[("artist", &track.artist), ("title", &track.title)],
            stop,
        )?;
        Ok(lyrics::parse(
            legacy["lyrics"]["value"].as_str().unwrap_or_default(),
        ))
    }
    pub fn browse(&self, q: &Query, stop: &Stop) -> Outcome<Page> {
        let page = &q.index.to_string();
        if page.len() > 4 {
            return Err(INVALID);
        }
        let args;
        let offset;
        let op = match &q.section {
            Section::Albums => {
                offset = (q.index * 40).to_string();
                args = vec![
                    ("type", "newest"),
                    ("size", "41"),
                    ("offset", offset.as_str()),
                ];
                "getAlbumList2"
            }
            Section::Playlists => {
                args = vec![];
                "getPlaylists"
            }
            Section::Likes => {
                args = vec![];
                "getStarred2"
            }
            Section::Songs | Section::Search(_) => {
                offset = (q.index * 120).to_string();
                let search = if let Section::Search(ref text) = q.section {
                    text.as_str()
                } else {
                    "\"\""
                };
                args = vec![
                    ("query", search),
                    ("songCount", "121"),
                    ("songOffset", offset.as_str()),
                    ("albumCount", "0"),
                    ("artistCount", "0"),
                ];
                "search3"
            }
            Section::Group(group) => {
                if !id_ok(&group.id) {
                    return Err(INVALID);
                }
                args = vec![("id", group.id.as_str())];
                if group.album {
                    "getAlbum"
                } else {
                    "getPlaylist"
                }
            }
        };
        let root = self.query(op, &args, stop)?;
        parse(&root, q, self.scope())
    }
}

fn key(account: &str, song: &str) -> String {
    hash(format!("nas|{account}|{song}"))
}
fn id_ok(s: &str) -> bool {
    !s.is_empty()
        && s.len() <= 240
        && !s.chars().any(char::is_control)
        && !s.contains("://")
        && !s.starts_with('/')
        && !s.starts_with("data:")
        && !s.eq_ignore_ascii_case("null")
}
fn art_id(s: &Value) -> String {
    s.as_str()
        .filter(|v| id_ok(v))
        .unwrap_or_default()
        .to_owned()
}
fn field(row: &Value, name: &str) -> String {
    label(row[name].as_str().unwrap_or_default())
}
fn rows(value: &Value) -> &[Value] {
    value.as_array().map(Vec::as_slice).unwrap_or_default()
}

#[derive(Clone, Default)]
pub(super) struct Page {
    pub groups: Vec<Group>,
    pub tracks: Vec<Track>,
    pub more: bool,
}
#[derive(Clone, PartialEq, Eq)]
pub(super) struct Group {
    pub id: String,
    pub title: String,
    pub by: String,
    pub count: u64,
    pub album: bool,
    pub art: String,
}
#[derive(Clone, Default, PartialEq, Eq)]
pub(super) enum Section {
    #[default]
    Albums,
    Playlists,
    Likes,
    Songs,
    Search(String),
    Group(Group),
}
impl Section {
    pub fn label(&self) -> &str {
        match self {
            Self::Albums => "最近入库",
            Self::Playlists => "歌单",
            Self::Likes => "喜欢",
            Self::Songs => "歌曲",
            Self::Search(_) => "搜索结果",
            Self::Group(g) => &g.title,
        }
    }
}
#[derive(Clone, Default, PartialEq, Eq)]
pub(super) struct Query {
    pub section: Section,
    pub index: usize,
}

fn parse(root: &Value, q: &Query, account: &str) -> Outcome<Page> {
    let mut page = Page::default();
    let mut album_art = String::new();
    let candidates = match &q.section {
        Section::Albums | Section::Playlists => {
            let albums = matches!(q.section, Section::Albums);
            let values = if albums {
                rows(&root["albumList2"]["album"])
            } else {
                rows(&root["playlists"]["playlist"])
            };
            if values.len() > LIMIT {
                return Err(OVERSIZE);
            }
            page.more = albums && values.len() > 40;
            for row in values.iter().take(if albums { 40 } else { LIMIT }) {
                let id = art_id(&row["id"]);
                if id.is_empty() {
                    continue;
                }
                let mut art = art_id(&row["coverArt"]);
                if art.is_empty() && albums {
                    art = id.clone();
                }
                page.groups.push(Group {
                    id,
                    title: field(row, "name"),
                    by: field(row, if albums { "artist" } else { "owner" }),
                    count: row["songCount"].as_u64().unwrap_or_default(),
                    album: albums,
                    art,
                });
            }
            return Ok(page);
        }
        Section::Songs | Section::Search(_) => {
            let v = rows(&root["searchResult3"]["song"]);
            if v.len() > 121 {
                return Err(INVALID);
            }
            page.more = v.len() > 120;
            &v[..v.len().min(120)]
        }
        Section::Likes => rows(&root["starred2"]["song"]),
        Section::Group(g) if g.album => {
            album_art = art_id(&root["album"]["coverArt"]);
            if album_art.is_empty() {
                album_art = g.art.clone();
            }
            rows(&root["album"]["song"])
        }
        Section::Group(_) => rows(&root["playlist"]["entry"]),
    };
    if candidates.len() > LIMIT {
        return Err(OVERSIZE);
    }
    for row in candidates {
        if row["isVideo"] == true || row["isDir"] == true {
            continue;
        }
        let song = art_id(&row["id"]);
        if song.is_empty() {
            continue;
        }
        let album = if album_art.is_empty() {
            art_id(&row["albumId"])
        } else {
            album_art.clone()
        };
        let mut cover = art_id(&row["coverArt"]);
        if cover.is_empty() {
            cover = album.clone();
        }
        let title = field(row, "title");
        page.tracks.push(Track {
            id: key(account, &song),
            title: if title.is_empty() {
                "无标题".into()
            } else {
                title
            },
            artist: field(row, "artist"),
            album: field(row, "album"),
            duration: row["duration"]
                .as_u64()
                .unwrap_or_default()
                .saturating_mul(1000)
                .min(MAX_MS),
            source: Source::Nas {
                account: account.to_owned(),
                song,
                cover,
                album_art: album,
            },
        });
    }
    Ok(page)
}

fn structured_words(reply: &Value) -> Vec<Line> {
    for item in rows(&reply["lyricsList"]["structuredLyrics"])
        .iter()
        .take(12)
    {
        let offset = item["offset"].as_i64().unwrap_or_default();
        let mut text = String::new();
        for row in rows(&item["line"]).iter().take(4000) {
            let words = field(row, "value");
            if words.is_empty() {
                continue;
            }
            if let (true, Some(t)) = (item["synced"] == true, row["start"].as_i64()) {
                let t = t.saturating_sub(offset).clamp(0, 59_999_999);
                text.push_str(&format!(
                    "[{:02}:{:02}.{:03}]",
                    t / 60000,
                    t / 1000 % 60,
                    t % 1000
                ));
            }
            text.push_str(&words);
            text.push('\n');
            if text.len() > lyrics::MAX_TEXT {
                break;
            }
        }
        let lines = lyrics::parse(&text);
        if !lines.is_empty() {
            return lines;
        }
    }
    Vec::new()
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;
    fn example() -> Profile {
        let mut p = Profile::default();
        p.address = "https://music.example.invalid/listen/".into();
        p.user = "sample".into();
        p.password = "synthetic".into();
        p.prepare(None).unwrap();
        p
    }
    #[test]
    fn requests_do_not_put_secrets_in_urls() {
        let p = example();
        assert!(serde_json::to_value(&p)
            .unwrap()
            .get("connections")
            .is_none());
        let c = Client::new();
        let r = p.request(&c, "stream", &[("id", "example")]).unwrap();
        assert_eq!(r.method(), "POST");
        assert!(r.url().query().is_none());
        assert_eq!(r.url().path(), "/listen/rest/stream.view");
        let body = String::from_utf8_lossy(r.body().unwrap().as_bytes().unwrap());
        assert!(
            body.contains("u=sample")
                && body.contains("s=")
                && body.contains("t=")
                && !body.contains("synthetic")
        );
        assert!(p.request(&c, "stream", &[("apiKey", "x")]).is_err());
        assert!(p.request(&c, "updatePlaylist", &[]).is_err());
        let r2 = p.request(&c, "stream", &[("id", "example")]).unwrap();
        assert_ne!(r.body().unwrap().as_bytes(), r2.body().unwrap().as_bytes());
    }
    #[test]
    fn strict_connection_rules_and_scopes() {
        let mut p = example();
        let old = p.clone();
        p.password = "changed".into();
        p.prepare(Some(&old)).unwrap();
        assert_eq!(p.scope(), old.scope());
        p.user = "other".into();
        p.prepare(Some(&old)).unwrap();
        assert_ne!(p.scope(), old.scope());
        for url in [
            "http://127.0.0.1",
            "http://10.0.0.1",
            "https://demo.example.invalid/w?token=x",
            "https://test@example.invalid",
            "https://demo.invalid/../else",
            "https://demo.invalid/#test",
        ] {
            p.address = url.into();
            assert!(p.url().is_err());
        }
        p.address = "http://192.168.1.1".into();
        p.lan = true;
        assert!(p.url().is_ok());
        p.relay = true;
        p.gate = "g".repeat(32);
        assert!(p.url().is_err());
        p.address = "https://relay.example.invalid".into();
        assert!(p.url().is_ok());
        p.relay = false;
        p.gate.clear();
        p.user.clear();
        p.address = "http://192.168.1.1".into();
        assert!(p.url().is_err());
    }
    #[test]
    fn duplicate_song_order_and_cover_sources_are_preserved() {
        let s = json!({"id":"12","title":"曲目","albumId":"album","duration":60});
        let data = json!({"playlist":{"entry":[s.clone(),s]}});
        let group = Group {
            id: "g".into(),
            title: "歌单".into(),
            by: String::new(),
            count: 2,
            album: false,
            art: "song-list-cover".into(),
        };
        let p = parse(
            &data,
            &Query {
                section: Section::Group(group),
                index: 0,
            },
            "a",
        )
        .unwrap();
        assert_eq!(p.tracks.len(), 2);
        assert_eq!(p.tracks[0].id, p.tracks[1].id);
        let Source::Nas { cover, .. } = &p.tracks[0].source else {
            panic!()
        };
        assert_eq!(cover, "album");
        let mut a = example();
        a.account = "other".into();
        assert!(a.song_id(&p.tracks[0]).is_err());
        assert!(!id_ok("https://wrong.example.invalid/cover"));
    }
    #[test]
    fn synchronized_lyrics_use_server_offset() {
        let data = json!({"lyricsList":{"structuredLyrics":[{"synced":true,"offset":100,"line":[{"value":"歌词","start":1110}]}]}});
        let words = structured_words(&data);
        assert_eq!(words.len(), 1);
        assert_eq!(words[0].ms, Some(1010));
    }
}
