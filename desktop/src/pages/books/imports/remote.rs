//! A user-selected, read-only library. Server links never choose a new origin.
mod catalog;
mod ui;
use super::*;
use crate::shared::Store;
use serde::{Deserialize, Serialize};
use url::Url;
use zeroize::{Zeroize, Zeroizing};

const KEY: &str = "books.library.connections.v1";
const MAX: usize = 16;
const BAD: &str = "请填写完整的 HTTPS 书库地址，不含账号、密码、参数或片段";
#[derive(Default, Clone, PartialEq, Serialize, Deserialize)]
struct Profile {
    name: String,
    root: String,
    opds: bool,
    user: String,
    password: String,
    #[serde(default)]
    lan: bool,
}

impl Drop for Profile {
    fn drop(&mut self) {
        self.password.zeroize();
        self.user.zeroize();
        self.root.zeroize();
    }
}
impl Profile {
    fn home(&self) -> Result<Url, String> {
        if self.name.trim().is_empty()
            || self.name.chars().count() > 64
            || self.user.contains(':')
            || self.user.chars().count() > 160
            || self.password.chars().count() > 2048
            || [&self.name, &self.user, &self.password]
                .iter()
                .any(|s| s.chars().any(char::is_control))
        {
            return Err("请填写书库名称，检查账号和密码的长度与格式".into());
        }
        if self.user.is_empty() != self.password.is_empty() {
            return Err("请同时填写账号和应用专用密码，或都留空".into());
        }
        let raw = self.root.trim();
        if raw.is_empty()
            || raw.len() > 2048
            || raw.contains(['\\', '#', '?'])
            || raw.chars().any(char::is_control)
        {
            return Err(BAD.into());
        }
        let mut root = Url::parse(raw).map_err(|_| BAD)?;
        if !basic(&root) {
            return Err(BAD.into());
        }
        if !self.lan && address(root.as_str(), None).is_none() {
            return Err("请使用公开 HTTPS 书库，或显式允许所填的局域网书库".into());
        }
        if !self.opds && !root.path().ends_with('/') {
            root.path_segments_mut().map_err(|_| BAD)?.push("");
        }
        Ok(root)
    }
    fn link(&self, current: &Url, raw: &str) -> Option<Url> {
        let home = self.home().ok()?;
        if raw.is_empty()
            || raw.len() > 2048
            || raw.chars().any(char::is_control)
            || raw.contains(['\\', '#'])
        {
            return None;
        }
        let target = current.join(raw).ok()?;
        if !basic(&target) || target.origin() != home.origin() {
            return None;
        }
        if !self.opds && (!target.path().starts_with(home.path()) || target.query().is_some()) {
            return None;
        }
        Some(target)
    }
    fn fetch(&self, url: &Url, index: bool, stop: &Cancel) -> Result<Vec<u8>, String> {
        let root = self.home()?;
        if self.link(&root, url.as_str()).as_ref() != Some(url) {
            return Err("书库链接超出连接范围".into());
        }
        stop.check()?;
        // LAN access exists only for this explicitly entered library. Keep the general reader client unchanged.
        let client = if self.lan {
            reqwest::blocking::Client::builder()
                .https_only(true)
                .no_proxy()
                .redirect(reqwest::redirect::Policy::none())
                .connect_timeout(Duration::from_secs(6))
                .timeout(Duration::from_secs(if index { 15 } else { 120 }))
                .user_agent("LitzDesktopReader/1")
                .build()
                .map_err(|_| runtime::OFFLINE)?
        } else {
            runtime::client(url, stop)?
        };
        let mut request = if index && !self.opds {
            client.request(reqwest::Method::from_bytes(b"PROPFIND").map_err(|_|"无法打开 WebDAV")?,url.clone())
                .header("Depth","1").header("Content-Type","application/xml; charset=utf-8")
                .body(r#"<d:propfind xmlns:d="DAV:"><d:prop><d:displayname/><d:resourcetype/><d:getcontentlength/><d:getcontenttype/></d:prop></d:propfind>"#)
        } else {
            client
                .get(url.clone())
                .timeout(Duration::from_secs(if index { 15 } else { 120 }))
        };
        if !self.user.is_empty() {
            request = request.basic_auth(&self.user, Some(&self.password));
        }
        stop.check()?;
        let response = request
            .send()
            .map_err(|_| "无法读取书库，请检查网络、地址和 HTTPS 证书")?;
        if response.status().is_redirection() {
            return Err("书库要求跳转，请直接填写最终 HTTPS 地址".into());
        }
        runtime::read_reply(
            response,
            if index { 4 << 20 } else { content::FILE_LIMIT },
            stop,
        )
    }
}

fn basic(url: &Url) -> bool {
    let path = url.path().to_ascii_lowercase();
    url.scheme() == "https"
        && url.host_str().is_some()
        && url.port() != Some(0)
        && url.username().is_empty()
        && url.password().is_none()
        && url.fragment().is_none()
        && url.as_str().len() <= 2048
        && !["%2f", "%5c", "%00", "%25", "%2e"]
            .iter()
            .any(|e| path.contains(e))
}

#[derive(Clone)]
struct Item {
    url: Url,
    name: String,
    by: String,
    format: Option<String>,
    size: Option<u64>,
}
pub(in crate::pages::books) struct Opened(Profile, Listing);
struct Listing {
    stack: Vec<(String, Url)>,
    rows: Vec<Item>,
    skipped: usize,
}
#[derive(Default)]
pub(super) struct Browser {
    saved: Option<Vec<Profile>>,
    corrupt: bool,
    entry: Profile,
    current: Option<Listing>,
    pick: Option<Item>,
    remove: Option<usize>,
    filter: String,
    limit: usize,
    warn: String,
}
pub(super) enum Command {
    Connect(usize),
    List(Vec<(String, Url)>),
    Download,
    Save,
    Forget(usize),
}
impl Browser {
    pub(super) fn loaded(&mut self, Opened(profile, data): Opened) {
        self.entry = profile;
        self.current = Some(data);
        self.filter.clear();
        self.pick = None;
        self.limit = 0;
    }
    pub(super) fn restore(&mut self, store: &Store) {
        if self.saved.is_some() || store.is_preview() {
            return;
        }
        let data = store.secret(KEY).map(Zeroizing::new);
        match data
            .as_ref()
            .map(|s| serde_json::from_str::<Vec<Profile>>(s))
            .transpose()
        {
            Ok(v)
                if v.as_ref().is_none_or(|list| {
                    list.len() <= MAX && list.iter().all(|p| p.home().is_ok())
                }) =>
            {
                self.saved = Some(v.unwrap_or_default());
            }
            _ => {
                self.corrupt = true;
                self.saved = Some(vec![]);
            }
        }
    }
    fn save(&mut self, store: &mut Store, remove: Option<usize>) -> Result<String, String> {
        if self.corrupt || store.is_preview() {
            return Err("保存不可用，原连接已保留".into());
        }
        let mut list = self.saved.clone().ok_or("请先打开远程书库")?;
        if let Some(i) = remove {
            if self.remove != Some(i) || i >= list.len() {
                return Err("请重新确认要移除的连接".into());
            }
            list.remove(i);
        } else {
            let home = self.entry.home()?;
            if self
                .current
                .as_ref()
                .and_then(|l| l.stack.first())
                .is_none_or(|(_, u)| u != &home)
            {
                return Err("请先验证并打开书库".into());
            }
            if list.len() >= MAX {
                return Err("本机最多保存 16 个连接".into());
            }
            if list.iter().any(|s| s.name.trim() == self.entry.name.trim()) {
                return Err("已有同名连接，请换个名称或先移除原连接".into());
            }
            list.push(self.entry.clone());
        }
        let prev = store.secret(KEY).map(Zeroizing::new);
        let encoded = Zeroizing::new(serde_json::to_string(&list).map_err(|_| "无法保存连接")?);
        store.set_secret(KEY, (!list.is_empty()).then_some(encoded.as_str()))?;
        if let Err(e) = store.flush() {
            store.set_secret(KEY, prev.as_ref().map(|s| s.as_str()))?;
            return Err(e);
        }
        self.saved = Some(list);
        self.remove = None;
        if remove.is_some() {
            self.disconnect();
            Ok("已从本机移除书库连接，保留已导入的书籍".into())
        } else {
            Ok("已保存到本机加密存储".into())
        }
    }
    fn disconnect(&mut self) {
        self.entry = Default::default();
        self.current = None;
        self.pick = None;
        self.warn.clear();
        self.filter.clear();
        self.limit = 0;
        self.remove = None;
    }
    fn command(&mut self, cmd: Command, store: &mut Store) -> Result<Option<Work>, String> {
        if store.is_preview() {
            return Err("预览模式不访问远程书库".into());
        }
        self.warn.clear();
        let stack = match cmd {
            Command::Save => {
                self.warn = self.save(store, None)?;
                return Ok(None);
            }
            Command::Forget(i) => {
                self.warn = self.save(store, Some(i))?;
                return Ok(None);
            }
            Command::Connect(i) => {
                let profile = self
                    .saved
                    .as_ref()
                    .and_then(|s| s.get(i))
                    .cloned()
                    .ok_or("请重新选择书库")?;
                self.disconnect();
                let home = profile.home()?;
                // Keep a stored account out of the editor, including on cancellation and failed verification.
                let stack = vec![(profile.name.clone(), home)];
                return Ok(Some(Work::Page(profile, stack)));
            }
            Command::List(stack) => stack,
            Command::Download => {
                let row = self.pick.take().ok_or("请先选择书籍")?;
                if row.format.is_none() || self.current.is_none() {
                    return Err("请重新打开书库".into());
                }
                return Ok(Some(Work::Book(self.entry.clone(), row)));
            }
        };
        if stack.is_empty() || stack.len() > 40 {
            return Err("目录过深，请回到上一级".into());
        }
        Ok(Some(Work::Page(self.entry.clone(), stack)))
    }
}

enum Work {
    Page(Profile, Vec<(String, Url)>),
    Book(Profile, Item),
}
impl Books {
    pub(super) fn library_cmd(&mut self, ctx: &egui::Context, cx: &mut Context<'_>, cmd: Command) {
        let task = match self.imports.library.command(cmd, cx.store) {
            Ok(Some(t)) => t,
            Ok(None) => return,
            Err(e) => {
                self.message = e;
                return;
            }
        };
        match task {
            Work::Page(profile, stack) => self.start(ctx, "读取远程书库", move |stop| {
                let url = &stack.last().ok_or("缺少书库地址")?.1;
                let data = profile.fetch(url, true, &stop)?;
                stop.check()?;
                let (rows, skipped) = catalog::parse(&profile, url, &data)?;
                stop.check()?;
                Ok(Event::Review(Review::Directory(Opened(
                    profile,
                    Listing {
                        stack,
                        rows,
                        skipped,
                    },
                ))))
            }),
            Work::Book(profile, row) => {
                let Some(cache) = self.cache.clone() else {
                    self.message = "无法写入本机书库".into();
                    return;
                };
                self.start(ctx, "导入已选书籍", move |stop| {
                    let raw = profile.fetch(&row.url, false, &stop)?;
                    stop.check()?;
                    let ext = row.format.as_ref().ok_or("请选择可导入的书籍")?;
                    if row.size.is_some_and(|v| v != raw.len() as u64) || raw.is_empty() {
                        return Err("文件大小发生变化，请刷新目录后再试".into());
                    }
                    let filename = format!("{}.{}", row.name.replace(['/', '\\'], " "), ext);
                    let mut book = prepare(&cache, &filename, &raw, None, &stop)?;
                    if book.author.is_empty() {
                        book.author = row.by.chars().take(160).collect();
                    }
                    Ok(Event::LibraryBook(book))
                });
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    pub(super) fn library(opds: bool) -> Profile {
        let mut entry = Profile::default();
        entry.name = "海风书室".into();
        entry.root = "https://books.example.invalid/catalog/".into();
        entry.opds = opds;
        entry
    }
    pub(super) const ATOM: &str = r#"<feed xmlns="http://www.w3.org/2005/Atom">
        <entry><title>旅行与随笔</title><link href="essays" type="application/atom+xml"/></entry>
        <entry><title>湖岸的植物</title><author><name>许知</name></author><link href="plant" rel="http://opds-spec.org/acquisition" type="application/epub+zip" length="3400112"/></entry>
        <entry><title>灯塔和潮汐</title><author><name>白宁</name></author><link href="tower.cbz" rel="http://opds-spec.org/acquisition/open-access" length="8453266"/></entry>
        <entry><title>四月天文课</title><author><name>文朔</name></author><link href="spring.txt" rel="http://opds-spec.org/acquisition" length="246801"/></entry>
        <link rel="next" href="?page=2"/>
    </feed>"#;
    #[test]
    fn dav_respects_depth_status_size_escaped_names_and_scope() {
        let entry = library(false);
        let home = entry.home().unwrap();
        let xml = r#"<d:multistatus xmlns:d="DAV:">
        <d:response><d:href>/catalog/</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
        <d:response><d:href>/catalog/%E4%B9%A6%20A.epub</d:href><d:propstat><d:prop><d:getcontentlength>123</d:getcontentlength></d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>
        <d:response><d:href>Comics</d:href><d:propstat><d:prop><d:resourcetype><d:collection/></d:resourcetype></d:prop></d:propstat></d:response>
        <d:response><d:href>no.md</d:href><d:status>HTTP/1.1 403 Forbidden</d:status></d:response>
        <d:response><d:href>/other/path.txt</d:href></d:response>
        <d:response><d:href>big.zip</d:href><d:getcontentlength>900000000</d:getcontentlength></d:response>
        <d:response><d:href>bad.exe</d:href></d:response>
        </d:multistatus>"#;
        let (rows, skipped) = catalog::parse(&entry, &home, xml.as_bytes()).unwrap();
        assert_eq!((rows.len(), skipped), (2, 4));
        assert!(rows[0].url.path().ends_with("/Comics/"));
        assert_eq!(rows[1].name, "书 A");
        assert_eq!(rows[1].size, Some(123));
        assert!(catalog::parse(&entry, &home, b"<!DOCTYPE a><multistatus/>").is_err());
        assert!(catalog::parse(&entry, &home, b"<html/>").is_err());
    }
    #[test]
    fn atom_and_json_choose_supported_acquisitions_and_ignore_images_and_external_links() {
        let profile = library(true);
        let url = profile.home().unwrap();
        let (rows, skipped) = catalog::parse(&profile, &url, ATOM.as_bytes()).unwrap();
        assert_eq!((rows.len(), skipped), (5, 0));
        assert_eq!(rows[1].format.as_deref(), Some("epub"));
        assert_eq!(rows[1].by, "许知");
        assert_eq!(rows[4].name, "下一页");
        let text = r#"{"navigation":[{"title":"分类","href":"category"}],"publications":[{"metadata":{"title":"清风","author":[{"name":"白宁"}]},"links":[{"rel":"http://opds-spec.org/acquisition","href":"book.md"},{"rel":"http://opds-spec.org/acquisition","href":"https://other.example.invalid/a.txt"},{"rel":"image","href":"cover.jpg"}]}]}"#;
        let (rows, skipped) = catalog::parse(&profile, &url, text.as_bytes()).unwrap();
        assert_eq!((rows.len(), skipped), (2, 1));
        assert_eq!(rows[1].by, "白宁");
        assert_eq!(rows[1].format.as_deref(), Some("md"));
    }
    #[test]
    fn credentials_are_bound_to_one_entered_origin_and_lan_requires_explicit_choice() {
        let mut p = library(false);
        let home = p.home().unwrap();
        for raw in [
            "http://books.example.invalid/catalog/a.epub",
            "https://other.example.invalid/a.txt",
            "../a.txt",
            "%2fbook.txt",
            "https://books.example.invalid:8443/catalog/a.txt",
        ] {
            assert!(p.link(&home, raw).is_none());
        }
        p.root = "https://shelf.example.lan/shelf".into();
        assert!(p.home().is_err());
        p.lan = true;
        assert_eq!(p.home().unwrap().path(), "/shelf/");
        p.user = "test".into();
        assert!(p.home().is_err());
        let mut store = Store::memory();
        let mut browser = Browser::default();
        assert!(browser.command(Command::List(vec![]), &mut store).is_err());
        assert!(browser.save(&mut store, None).is_err());
        assert!(store.secret(KEY).is_none());
    }
}
